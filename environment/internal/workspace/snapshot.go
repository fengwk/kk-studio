package workspace

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path"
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
	"dist":         true,
	"build":        true,
	"target":       true,
}

func slashPath(rel string) string {
	return path.Clean(strings.ReplaceAll(rel, "\\", "/"))
}

func excludedRelativeDir(rel string) bool {
	rel = slashPath(rel)
	if rel == ".workspace" || strings.HasPrefix(rel, ".workspace/") ||
		rel == ".kk-studio/temp" || strings.HasPrefix(rel, ".kk-studio/temp/") {
		return true
	}
	for _, part := range strings.Split(rel, "/") {
		if excludedDirNames[part] {
			return true
		}
	}
	return false
}

func sensitiveRelativePath(rel string) bool {
	clean := slashPath(rel)
	parts := strings.Split(clean, "/")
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

func safeRelativeLink(raw string) bool {
	trimmed := strings.TrimSpace(raw)
	if raw == "" || trimmed != raw || filepath.IsAbs(raw) || strings.HasPrefix(raw, "/") || strings.HasPrefix(raw, "\\") {
		return false
	}
	// Reject Windows drive-qualified links even when scanning on another OS.
	return !(len(raw) >= 2 && ((raw[0] >= 'a' && raw[0] <= 'z') || (raw[0] >= 'A' && raw[0] <= 'Z')) && raw[1] == ':')
}

func symlinkTargetInside(rootResolved, linkPath string, rawTarget string) (bool, error) {
	portableTarget := filepath.FromSlash(strings.ReplaceAll(rawTarget, "\\", "/"))
	targetPath := portableTarget
	if !filepath.IsAbs(portableTarget) {
		targetPath = filepath.Join(filepath.Dir(linkPath), portableTarget)
	}
	resolved, err := filepath.EvalSymlinks(linkPath)
	if err == nil {
		return pathInside(rootResolved, resolved), nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return false, err
	}
	// Walk to the nearest existing ancestor so parent symlinks and dangling links are checked safely.
	current := filepath.Clean(targetPath)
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

// scanWorktree returns slash-separated regular file and symlink paths. Nested repositories and
// excluded directories are skipped whole, never causing a partial directory walk or hard failure.
func (m *Manager) scanWorktree(wt string) ([]string, error) {
	rootResolved, err := filepath.EvalSymlinks(wt)
	if err != nil {
		return nil, fmt.Errorf("resolve worktree root: %w", err)
	}
	var files []string
	var total int64
	var walk func(string) error
	walk = func(relDir string) error {
		fullDir := wt
		if relDir != "" {
			fullDir = filepath.Join(wt, filepath.FromSlash(relDir))
		}
		entries, err := os.ReadDir(fullDir)
		if err != nil {
			return err
		}
		for _, entry := range entries {
			name := entry.Name()
			relSlash := name
			if relDir != "" {
				relSlash = path.Join(relDir, name)
			}
			if name == ".git" {
				// Root .git is managed metadata; nested parents are skipped as repositories below.
				continue
			}
			fullPath := filepath.Join(fullDir, name)
			info, err := os.Lstat(fullPath)
			if err != nil {
				return err
			}
			if info.IsDir() {
				if excludedRelativeDir(relSlash) {
					continue
				}
				if _, err := os.Lstat(filepath.Join(fullPath, ".git")); err == nil {
					continue // Known nested repository: exclude the directory, keep siblings.
				} else if !errors.Is(err, os.ErrNotExist) {
					return err
				}
				if sensitiveRelativePath(relSlash + "/x") {
					return fmt.Errorf("%w: %s", ErrSensitivePath, relSlash)
				}
				if err := walk(relSlash); err != nil {
					return err
				}
				continue
			}
			if excludedRelativeDir(relSlash) {
				continue
			}
			if sensitiveRelativePath(relSlash) {
				return fmt.Errorf("%w: %s", ErrSensitivePath, relSlash)
			}
			mode := info.Mode()
			if mode&os.ModeSymlink != 0 {
				rawTarget, err := os.Readlink(fullPath)
				if err != nil {
					return err
				}
				if !safeRelativeLink(rawTarget) {
					return fmt.Errorf("%w: symlink %s must be a safe relative link", ErrUnsafeContent, relSlash)
				}
				safe, err := symlinkTargetInside(rootResolved, fullPath, rawTarget)
				if err != nil || !safe {
					return fmt.Errorf("%w: symlink %s escapes worktree or cannot be resolved safely", ErrUnsafeContent, relSlash)
				}
				files = append(files, relSlash)
				continue
			}
			if !mode.IsRegular() {
				return fmt.Errorf("%w: non-regular file %s", ErrUnsafeContent, relSlash)
			}
			if info.Size() > m.maxFileBytes {
				return fmt.Errorf("%w: file %s exceeds per-file limit", ErrUnsafeContent, relSlash)
			}
			total += info.Size()
			if total > m.maxTotalBytes {
				return fmt.Errorf("%w: worktree exceeds total snapshot limit", ErrUnsafeContent)
			}
			files = append(files, relSlash)
		}
		return nil
	}
	if err := walk(""); err != nil {
		return nil, err
	}
	sort.Strings(files)
	return files, nil
}

func (m *Manager) tempIndexEnv(sessionID string) (string, func(), error) {
	file, err := os.CreateTemp(m.sessionDir(sessionID), ".snapshot-index-")
	if err != nil {
		return "", nil, err
	}
	path := file.Name()
	if err := file.Close(); err != nil {
		_ = os.Remove(path)
		return "", nil, err
	}
	if err := os.Remove(path); err != nil {
		return "", nil, err
	}
	return "GIT_INDEX_FILE=" + path, func() { _ = os.Remove(path) }, nil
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

func (m *Manager) stageAndWriteTree(ctx context.Context, sessionID, wt, baseCommit string, files []string) (string, error) {
	indexEnv, cleanup, err := m.tempIndexEnv(sessionID)
	if err != nil {
		return "", err
	}
	defer cleanup()
	env := []string{indexEnv}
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

func (m *Manager) createTreeCommit(ctx context.Context, sessionID, wt string, files []string, parent, message string) (string, error) {
	tree, err := m.stageAndWriteTree(ctx, sessionID, wt, parent, files)
	if err != nil {
		return "", err
	}
	return m.commitTree(ctx, sessionID, tree, parent, message)
}

func snapshotRef(threadID, operationKey string) string {
	sum := sha256.Sum256([]byte(threadID + "\x00" + operationKey))
	return "refs/kk-studio/snapshots/" + hex.EncodeToString(sum[:])
}

// writeSnapshotRefs atomically updates/verifies the Thread branch and creates the operation ref.
func (m *Manager) writeSnapshotRefs(ctx context.Context, sessionID, branchRefName, commit, oldHead, opRef string, verifyOnly bool) error {
	var input strings.Builder
	if verifyOnly {
		input.WriteString("verify " + branchRefName + " " + oldHead + "\n")
	} else {
		input.WriteString("update " + branchRefName + " " + commit + " " + oldHead + "\n")
	}
	input.WriteString("create " + opRef + " " + commit + "\n")
	if _, err := m.runGit(ctx, m.root, nil, strings.NewReader(input.String()), 4096,
		m.bareArgs(sessionID, "update-ref", "--stdin")...); err != nil {
		return fmt.Errorf("atomic snapshot ref transaction: %w", err)
	}
	return nil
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
	_, reason := m.verifyWorktree(ctx, sessionID, threadID)
	if reason != "" {
		return SnapshotResult{}, fmt.Errorf("%w: %s", ErrWorkspaceUnhealthy, reason)
	}
	adminDir, err := m.managedAdminDir(sessionID, m.threadDir(sessionID, threadID), false)
	if err != nil {
		return SnapshotResult{}, err
	}
	head, ok, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil || !ok {
		return SnapshotResult{}, fmt.Errorf("%w: Thread branch is missing", ErrWorkspaceUnhealthy)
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

	wt := m.threadDir(sessionID, threadID)
	files, err := m.scanWorktree(wt)
	if err != nil {
		return SnapshotResult{}, err
	}
	tree, err := m.stageAndWriteTree(ctx, sessionID, wt, head, files)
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
	}
	if reusedTree {
		if err := m.writeSnapshotRefs(ctx, sessionID, branchRef(threadID), commit, head, opRef, true); err != nil {
			return m.handleSnapshotRefError(ctx, sessionID, opRef, err)
		}
		return SnapshotResult{Commit: commit, ReusedTree: true}, nil
	}

	indexGuard, err := acquireIndexLock(filepath.Join(adminDir, "index"))
	if err != nil {
		return SnapshotResult{}, err
	}
	defer indexGuard.release()
	workCopy, changed, err := m.prepareSyncedIndex(ctx, sessionID, adminDir, wt, head, commit)
	if err != nil {
		return SnapshotResult{}, err
	}
	defer func() {
		if workCopy != "" {
			_ = os.Remove(workCopy)
			_ = os.Remove(workCopy + ".lock")
		}
	}()
	if err := m.writeSnapshotRefs(ctx, sessionID, branchRef(threadID), commit, head, opRef, false); err != nil {
		return m.handleSnapshotRefError(ctx, sessionID, opRef, err)
	}
	if changed {
		if err := indexGuard.replaceWith(workCopy); err != nil {
			return SnapshotResult{Commit: commit}, fmt.Errorf("snapshot refs committed (%s), index sync needs attention: %w", commit, err)
		}
	}
	return SnapshotResult{Commit: commit}, nil
}

func (m *Manager) handleSnapshotRefError(ctx context.Context, sessionID, opRef string, txErr error) (SnapshotResult, error) {
	if ctx.Err() != nil {
		return SnapshotResult{}, ctx.Err()
	}
	// A concurrent creator of opRef is authoritative; never move refs or index again.
	if existing, found, lookupErr := m.optionalRef(ctx, sessionID, opRef); lookupErr == nil && found {
		if resolved, resolveErr := m.resolveCommit(ctx, sessionID, existing); resolveErr == nil {
			return SnapshotResult{Commit: resolved, ReusedOperation: true}, nil
		}
	}
	return SnapshotResult{}, txErr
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

func (m *Manager) MergeBase(ctx context.Context, sessionID, sourceCommit, targetCommit string) (string, error) {
	if !uuid.Canonical(sessionID) {
		return "", fmt.Errorf("%w: session ID must be canonical UUID", ErrInvalidArgument)
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	if err := m.checkBare(ctx, sessionID); err != nil {
		return "", err
	}
	source, err := m.resolveCommit(ctx, sessionID, sourceCommit)
	if err != nil {
		return "", err
	}
	target, err := m.resolveCommit(ctx, sessionID, targetCommit)
	if err != nil {
		return "", err
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "merge-base", source, target)...)
	if err != nil {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		if isExitCode(err, 1) {
			return "", nil
		}
		return "", fmt.Errorf("git merge-base failed: %w", err)
	}
	fields := strings.Fields(string(out))
	if len(fields) != 1 || !isHexObjectID(fields[0]) {
		return "", fmt.Errorf("unexpected git merge-base output: %q", string(out))
	}
	return m.resolveCommit(ctx, sessionID, fields[0])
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
	if path == "" || strings.ContainsRune(path, 0) || strings.Contains(path, "\\") || strings.HasPrefix(path, "/") {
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
	if maxBytes < 0 {
		return nil, fmt.Errorf("%w: negative material limit", ErrInvalidArgument)
	}
	limit := m.maxMaterialBytes
	if maxBytes > 0 && maxBytes < limit {
		limit = maxBytes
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
	if size > limit {
		return nil, fmt.Errorf("%w: %s is %d bytes (limit %d)", ErrMaterialTooLarge, clean, size, limit)
	}
	data, err := m.runGit(ctx, m.root, nil, nil, limit, m.bareArgs(sessionID, "cat-file", "blob", spec)...)
	if err != nil {
		return nil, err
	}
	return data, nil
}
