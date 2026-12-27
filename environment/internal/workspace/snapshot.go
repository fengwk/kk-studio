package workspace

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

var excludedDirNames = map[string]bool{
	"node_modules": true,
	".cache":       true,
	"__pycache__":  true,
	".next":        true,
	".gradle":      true,
}

func excludedRelativeDir(rel string) bool {
	return rel == ".workspace" || strings.HasPrefix(rel, ".workspace/") ||
		rel == ".kk-studio/temp" || strings.HasPrefix(rel, ".kk-studio/temp/") ||
		excludedDirNames[filepath.Base(rel)]
}

func sensitiveRelativePath(rel string) bool {
	parts := strings.Split(filepath.ToSlash(rel), "/")
	for _, part := range parts[:len(parts)-1] {
		switch strings.ToLower(part) {
		case ".ssh", ".aws", ".gnupg":
			return true
		}
	}
	base := strings.ToLower(parts[len(parts)-1])
	if base == ".env" || strings.HasPrefix(base, ".env.") {
		return true
	}
	switch base {
	case ".netrc", ".npmrc", ".pypirc", "credentials", "credentials.json",
		"id_rsa", "id_dsa", "id_ecdsa", "id_ed25519":
		return true
	}
	for _, ext := range []string{".pem", ".key", ".p12", ".pfx"} {
		if strings.HasSuffix(base, ext) {
			return true
		}
	}
	return false
}

func pathInside(root, target string) bool {
	rel, err := filepath.Rel(root, target)
	if err != nil || filepath.IsAbs(rel) {
		return false
	}
	return rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
}

func symlinkTargetInside(rootResolved, linkPath string) (bool, error) {
	resolved, err := filepath.EvalSymlinks(linkPath)
	if err == nil {
		return pathInside(rootResolved, resolved), nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return false, err
	}
	raw, err := os.Readlink(linkPath)
	if err != nil {
		return false, err
	}
	target := raw
	if !filepath.IsAbs(target) {
		target = filepath.Join(filepath.Dir(linkPath), target)
	}
	// Walk to the nearest existing ancestor so parent symlinks are resolved too.
	current := filepath.Clean(target)
	var missing []string
	for {
		_, statErr := os.Lstat(current)
		if statErr == nil {
			break
		}
		if !errors.Is(statErr, os.ErrNotExist) {
			return false, statErr
		}
		parent := filepath.Dir(current)
		if parent == current {
			return false, nil
		}
		missing = append([]string{filepath.Base(current)}, missing...)
		current = parent
	}
	base, err := filepath.EvalSymlinks(current)
	if err != nil {
		return false, err
	}
	for _, part := range missing {
		base = filepath.Join(base, part)
	}
	return pathInside(rootResolved, base), nil
}

func (m *Manager) scanWorktree(sessionID, wt string) ([]string, error) {
	rootResolved, err := filepath.EvalSymlinks(wt)
	if err != nil {
		return nil, fmt.Errorf("resolve worktree root: %w", err)
	}
	var files []string
	var total int64
	err = filepath.WalkDir(wt, func(path string, entry os.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		rel, err := filepath.Rel(wt, path)
		if err != nil || rel == "." {
			return err
		}
		if rel == ".git" {
			if entry.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		if entry.Name() == ".git" {
			return fmt.Errorf("%w: %s (%w)", ErrUnsafeContent, rel, ErrNestedRepository)
		}
		if entry.IsDir() {
			if excludedRelativeDir(rel) {
				return filepath.SkipDir
			}
			if sensitiveRelativePath(rel + "/x") {
				return fmt.Errorf("%w: %s", ErrSensitivePath, rel)
			}
			return nil
		}
		if excludedRelativeDir(rel) {
			return nil
		}
		if sensitiveRelativePath(rel) {
			return fmt.Errorf("%w: %s", ErrSensitivePath, rel)
		}
		info, err := entry.Info()
		if err != nil {
			return err
		}
		mode := info.Mode()
		if mode&os.ModeSymlink != 0 {
			safe, err := symlinkTargetInside(rootResolved, path)
			if err != nil || !safe {
				return fmt.Errorf("%w: symlink %s escapes worktree or cannot be resolved safely", ErrUnsafeContent, rel)
			}
			files = append(files, filepath.ToSlash(rel))
			return nil
		}
		if !mode.IsRegular() {
			return fmt.Errorf("%w: non-regular file %s", ErrUnsafeContent, rel)
		}
		if info.Size() > m.maxFileBytes {
			return fmt.Errorf("%w: file %s exceeds per-file limit", ErrUnsafeContent, rel)
		}
		total += info.Size()
		if total > m.maxTotalBytes {
			return fmt.Errorf("%w: worktree exceeds total snapshot limit", ErrUnsafeContent)
		}
		files = append(files, filepath.ToSlash(rel))
		return nil
	})
	if err != nil {
		return nil, err
	}
	sort.Strings(files)
	return files, nil
}

func (m *Manager) tempIndexEnv(sessionID string) (string, string, func(), error) {
	file, err := os.CreateTemp(m.sessionDir(sessionID), ".snapshot-index-")
	if err != nil {
		return "", "", nil, err
	}
	path := file.Name()
	if err := file.Close(); err != nil {
		_ = os.Remove(path)
		return "", "", nil, err
	}
	if err := os.Remove(path); err != nil {
		return "", "", nil, err
	}
	return path, "GIT_INDEX_FILE=" + path, func() { _ = os.Remove(path) }, nil
}

func filterIgnoredPaths(run func(stdin string) ([]byte, error), files []string) ([]string, error) {
	ignored := make(map[string]bool)
	for start := 0; start < len(files); start += 128 {
		end := start + 128
		if end > len(files) {
			end = len(files)
		}
		chunk := files[start:end]
		out, err := run(strings.Join(chunk, "\x00") + "\x00")
		if err != nil {
			if isExitCode(err, 1) {
				continue
			}
			return nil, fmt.Errorf("check workspace ignore rules: %w", err)
		}
		for _, raw := range bytes.Split(out, []byte{0}) {
			if len(raw) > 0 {
				ignored[string(raw)] = true
			}
		}
	}
	kept := make([]string, 0, len(files))
	for _, file := range files {
		if !ignored[file] {
			kept = append(kept, file)
		}
	}
	return kept, nil
}

// stageAndWriteTree builds an index beside the worktree so failed or unsafe scans never
// leave a half-staged real index behind.
func (m *Manager) stageAndWriteTree(ctx context.Context, sessionID, threadID, baseCommit string, files []string) (string, error) {
	_, indexEnv, cleanup, err := m.tempIndexEnv(sessionID)
	if err != nil {
		return "", err
	}
	defer cleanup()
	env := []string{indexEnv}
	wt := m.threadDir(sessionID, threadID)
	indexArgs := func(args ...string) []string {
		return append([]string{"--git-dir=" + m.repoDir(sessionID), "--work-tree=" + wt}, args...)
	}
	baseTree := baseCommit
	if baseCommit != "" {
		out, err := m.runGit(ctx, wt, env, nil, 4096, indexArgs("rev-parse", "--verify", baseCommit+"^{tree}")...)
		if err != nil {
			return "", err
		}
		baseTree = strings.TrimSpace(string(out))
	} else {
		var err error
		baseTree, err = m.emptyTree(ctx, sessionID)
		if err != nil {
			return "", err
		}
	}
	if _, err := m.runGit(ctx, wt, env, nil, 1<<20, indexArgs("read-tree", baseTree)...); err != nil {
		return "", err
	}
	files, err = filterIgnoredPaths(func(input string) ([]byte, error) {
		ignoreEnv := append(append([]string{}, env...), "GIT_LITERAL_PATHSPECS=0")
		return m.runGit(ctx, wt, ignoreEnv, strings.NewReader(input), 16<<20,
			indexArgs("check-ignore", "--no-index", "-z", "--stdin")...)
	}, files)
	if err != nil {
		return "", err
	}
	trackedOut, err := m.runGit(ctx, wt, env, nil, 16<<20, indexArgs("ls-files", "-z")...)
	if err != nil {
		return "", err
	}
	present := make(map[string]bool, len(files))
	for _, file := range files {
		present[file] = true
	}
	var removed []string
	for _, raw := range bytes.Split(trackedOut, []byte{0}) {
		if len(raw) > 0 && !present[string(raw)] {
			removed = append(removed, string(raw))
		}
	}
	for start := 0; start < len(files); start += 128 {
		end := start + 128
		if end > len(files) {
			end = len(files)
		}
		args := append([]string{"add", "--"}, files[start:end]...)
		if _, err := m.runGit(ctx, wt, env, nil, 1<<20, indexArgs(args...)...); err != nil {
			return "", fmt.Errorf("stage explicit workspace files: %w", err)
		}
	}
	if len(removed) > 0 {
		input := strings.NewReader(strings.Join(removed, "\x00") + "\x00")
		if _, err := m.runGit(ctx, wt, env, input, 1<<20,
			indexArgs("update-index", "--force-remove", "-z", "--stdin")...); err != nil {
			return "", fmt.Errorf("stage workspace deletions: %w", err)
		}
	}
	out, err := m.runGit(ctx, wt, env, nil, 4096, indexArgs("write-tree")...)
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(string(out)), nil
}

func (m *Manager) createTreeCommit(ctx context.Context, sessionID, threadID string, files []string, parent, message string) (string, error) {
	tree, err := m.stageAndWriteTree(ctx, sessionID, threadID, parent, files)
	if err != nil {
		return "", err
	}
	return m.commitTree(ctx, sessionID, tree, parent, message)
}

func snapshotRef(threadID, operationKey string) string {
	sum := sha256.Sum256([]byte(threadID + "\x00" + operationKey))
	return "refs/kk-studio/snapshots/" + hex.EncodeToString(sum[:])
}

func (m *Manager) Snapshot(ctx context.Context, sessionID, threadID, operationKey string) (SnapshotResult, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return SnapshotResult{}, err
	}
	if strings.TrimSpace(operationKey) == "" || len(operationKey) > 512 || strings.ContainsRune(operationKey, 0) {
		return SnapshotResult{}, fmt.Errorf("%w: operation key must be 1..512 non-blank characters", ErrInvalidArgument)
	}
	unlock := m.lockSession(sessionID)
	defer unlock()

	if err := m.checkBare(ctx, sessionID); err != nil {
		return SnapshotResult{}, fmt.Errorf("%w: repository check failed: %w", ErrWorkspaceUnhealthy, err)
	}
	head, reason := m.verifyWorktree(ctx, sessionID, threadID)
	if reason != "" {
		return SnapshotResult{}, fmt.Errorf("%w: %s", ErrWorkspaceUnhealthy, reason)
	}
	opRef := snapshotRef(threadID, operationKey)
	if mapped, ok, err := m.optionalRef(ctx, sessionID, opRef); err != nil {
		return SnapshotResult{}, err
	} else if ok {
		commit, err := m.resolveCommit(ctx, sessionID, mapped)
		if err != nil {
			return SnapshotResult{}, err
		}
		return SnapshotResult{Commit: commit, ReusedOperation: true}, nil
	}

	files, err := m.scanWorktree(sessionID, m.threadDir(sessionID, threadID))
	if err != nil {
		return SnapshotResult{}, err
	}
	tree, err := m.stageAndWriteTree(ctx, sessionID, threadID, head, files)
	if err != nil {
		return SnapshotResult{}, err
	}
	headTreeOut, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, "rev-parse", head+"^{tree}")...)
	if err != nil {
		return SnapshotResult{}, err
	}
	commit := head
	reusedTree := tree == strings.TrimSpace(string(headTreeOut))
	if !reusedTree {
		commit, err = m.commitTree(ctx, sessionID, tree, head, "Workspace checkpoint")
		if err != nil {
			return SnapshotResult{}, err
		}
		if err := m.updateRefCAS(ctx, sessionID, branchRef(threadID), commit, head); err != nil {
			return SnapshotResult{}, err
		}
		if _, err := m.runGit(ctx, m.threadDir(sessionID, threadID), nil, nil, 4096, "read-tree", commit); err != nil {
			return SnapshotResult{}, fmt.Errorf("synchronize worktree index: %w", err)
		}
	}
	if err := m.updateRefCAS(ctx, sessionID, opRef, commit, ""); err != nil {
		if existing, ok, lookupErr := m.optionalRef(ctx, sessionID, opRef); lookupErr == nil && ok {
			return SnapshotResult{Commit: existing, ReusedOperation: true}, nil
		}
		return SnapshotResult{}, err
	}
	return SnapshotResult{Commit: commit, ReusedTree: reusedTree}, nil
}

func (m *Manager) diffResolved(ctx context.Context, sessionID, fromCommit, toCommit string) ([]FileChange, error) {
	out, err := m.runGit(ctx, m.root, nil, nil, 32<<20,
		m.bareArgs(sessionID, "diff", "--name-status", "-z", "--no-renames", "--no-ext-diff", "--no-textconv", fromCommit, toCommit, "--")...)
	if err != nil {
		return nil, fmt.Errorf("diff workspace commits: %w", err)
	}
	parts := bytes.Split(out, []byte{0})
	var changes []FileChange
	for index := 0; index < len(parts); index++ {
		if len(parts[index]) == 0 && index == len(parts)-1 {
			continue
		}
		if index+1 >= len(parts) {
			return nil, fmt.Errorf("unexpected git diff name-status output")
		}
		status := string(parts[index])
		path := string(parts[index+1])
		index++
		var kind ChangeKind
		switch status {
		case "A":
			kind = ChangeAdded
		case "M":
			kind = ChangeModified
		case "D":
			kind = ChangeDeleted
		case "T":
			kind = ChangeTypeChanged
		default:
			return nil, fmt.Errorf("unexpected git change status %q", status)
		}
		changes = append(changes, FileChange{Path: path, Kind: kind})
	}
	return changes, nil
}

func (m *Manager) Diff(ctx context.Context, sessionID, fromCommit, toCommit string) ([]FileChange, error) {
	if !uuid.Canonical(sessionID) {
		return nil, fmt.Errorf("%w: session ID must be canonical UUID", ErrInvalidArgument)
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	if err := m.checkBare(ctx, sessionID); err != nil {
		return nil, err
	}
	from, err := m.resolveCommit(ctx, sessionID, fromCommit)
	if err != nil {
		return nil, err
	}
	to, err := m.resolveCommit(ctx, sessionID, toCommit)
	if err != nil {
		return nil, err
	}
	return m.diffResolved(ctx, sessionID, from, to)
}

func (m *Manager) MergeMaterial(ctx context.Context, sessionID, baseCommit, sourceCommit, targetCommit string) (Material, error) {
	if !uuid.Canonical(sessionID) {
		return Material{}, fmt.Errorf("%w: session ID must be canonical UUID", ErrInvalidArgument)
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	if err := m.checkBare(ctx, sessionID); err != nil {
		return Material{}, err
	}
	base, err := m.resolveCommit(ctx, sessionID, baseCommit)
	if err != nil {
		return Material{}, err
	}
	source, err := m.resolveCommit(ctx, sessionID, sourceCommit)
	if err != nil {
		return Material{}, err
	}
	target, err := m.resolveCommit(ctx, sessionID, targetCommit)
	if err != nil {
		return Material{}, err
	}
	sourceChanges, err := m.diffResolved(ctx, sessionID, base, source)
	if err != nil {
		return Material{}, err
	}
	targetChanges, err := m.diffResolved(ctx, sessionID, base, target)
	if err != nil {
		return Material{}, err
	}
	return Material{
		BaseCommit:    base,
		SourceCommit:  source,
		TargetCommit:  target,
		SourceChanges: sourceChanges,
		TargetChanges: targetChanges,
	}, nil
}

func cleanMaterialPath(path string) (string, error) {
	if path == "" || strings.ContainsRune(path, 0) || strings.HasPrefix(path, "/") {
		return "", fmt.Errorf("%w: invalid material path", ErrInvalidArgument)
	}
	clean := filepath.ToSlash(filepath.Clean(filepath.FromSlash(path)))
	if clean != path || clean == "." || clean == ".." || strings.HasPrefix(clean, "../") {
		return "", fmt.Errorf("%w: material path must be canonical and relative", ErrInvalidArgument)
	}
	if path == ".git" || strings.HasPrefix(path, ".git/") {
		return "", fmt.Errorf("%w: Git metadata is not material", ErrInvalidArgument)
	}
	if sensitiveRelativePath(clean) {
		return "", fmt.Errorf("%w: %s", ErrSensitivePath, path)
	}
	return clean, nil
}

func (m *Manager) ReadMaterial(ctx context.Context, sessionID, commit, relativePath string, maxBytes int64) ([]byte, error) {
	if !uuid.Canonical(sessionID) {
		return nil, fmt.Errorf("%w: session ID must be canonical UUID", ErrInvalidArgument)
	}
	clean, err := cleanMaterialPath(relativePath)
	if err != nil {
		return nil, err
	}
	if maxBytes == 0 {
		maxBytes = m.maxMaterialBytes
	}
	if maxBytes < 0 {
		return nil, fmt.Errorf("%w: negative material limit", ErrInvalidArgument)
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	if err := m.checkBare(ctx, sessionID); err != nil {
		return nil, err
	}
	resolved, err := m.resolveCommit(ctx, sessionID, commit)
	if err != nil {
		return nil, err
	}
	spec := resolved + ":" + clean
	typeOut, err := m.runGit(ctx, m.root, nil, nil, 64, m.bareArgs(sessionID, "cat-file", "-t", spec)...)
	if err != nil || strings.TrimSpace(string(typeOut)) != "blob" {
		return nil, fmt.Errorf("%w: material is not a regular Git blob", ErrInvalidArgument)
	}
	sizeOut, err := m.runGit(ctx, m.root, nil, nil, 64, m.bareArgs(sessionID, "cat-file", "-s", spec)...)
	if err != nil {
		return nil, err
	}
	size, err := strconv.ParseInt(strings.TrimSpace(string(sizeOut)), 10, 64)
	if err != nil {
		return nil, err
	}
	if size > maxBytes {
		return nil, fmt.Errorf("%w: %s is %d bytes (limit %d)", ErrMaterialTooLarge, clean, size, maxBytes)
	}
	data, err := m.runGit(ctx, m.root, nil, nil, int(maxBytes), m.bareArgs(sessionID, "cat-file", "blob", spec)...)
	if err != nil {
		return nil, err
	}
	return data, nil
}
