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
	resolved, err = resolveExistingAncestor(filepath.Clean(targetPath))
	if err != nil {
		return false, err
	}
	return pathInside(rootResolved, resolved), nil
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

func (m *Manager) tempIndexEnv(sessionID int64) (string, func(), error) {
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

func (m *Manager) stageAndWriteTree(ctx context.Context, sessionID int64, wt, baseCommit string, files []string) (string, error) {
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
	if len(files) > 0 {
		// A NUL-delimited stdin list preserves literal paths without argv limits or repeated index rewrites.
		input := strings.NewReader(strings.Join(files, "\x00") + "\x00")
		if _, err := m.runGit(ctx, wt, env, input, 1<<20,
			indexArgs("add", "--pathspec-from-file=-", "--pathspec-file-nul")...); err != nil {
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

func (m *Manager) createTreeCommit(ctx context.Context, sessionID int64, wt string, files []string, parent, message string) (string, error) {
	tree, err := m.stageAndWriteTree(ctx, sessionID, wt, parent, files)
	if err != nil {
		return "", err
	}
	return m.commitTree(ctx, sessionID, tree, parent, message)
}

func snapshotRef(threadID int64, operationKey string) string {
	sum := sha256.Sum256([]byte(strconv.FormatInt(threadID, 10) + "\x00" + operationKey))
	return "refs/kk-studio/snapshots/" + hex.EncodeToString(sum[:])
}

func pendingIndexRef(threadID int64) string {
	return "refs/kk-studio/index-pending/" + strconv.FormatInt(threadID, 10)
}

func (m *Manager) requireIndexComplete(ctx context.Context, sessionID, threadID int64) error {
	commit, pending, err := m.optionalRef(ctx, sessionID, pendingIndexRef(threadID))
	if err != nil {
		return err
	}
	if pending {
		return fmt.Errorf("%w: snapshot index recovery required for %s", ErrWorkspaceUnhealthy, commit)
	}
	return nil
}

// Publish the operation and any outstanding index work in the same transaction.
func (m *Manager) writeSnapshotRefs(ctx context.Context, sessionID, threadID int64, commit, oldHead, opRef string, syncIndex bool) error {
	var input strings.Builder
	branchRefName := branchRef(threadID)
	if commit == oldHead {
		input.WriteString("verify " + branchRefName + " " + oldHead + "\n")
	} else {
		input.WriteString("update " + branchRefName + " " + commit + " " + oldHead + "\n")
	}
	input.WriteString("create " + opRef + " " + commit + "\n")
	if syncIndex {
		input.WriteString("create " + pendingIndexRef(threadID) + " " + commit + "\n")
	} else {
		input.WriteString("verify " + pendingIndexRef(threadID) + "\n")
	}
	if _, err := m.runGit(ctx, m.root, nil, strings.NewReader(input.String()), 4096,
		m.bareArgs(sessionID, "update-ref", "--stdin")...); err != nil {
		return fmt.Errorf("atomic snapshot ref transaction: %w", err)
	}
	return nil
}

func (m *Manager) Snapshot(ctx context.Context, sessionID, threadID int64, operationKey string) (SnapshotResult, error) {
	return m.snapshot(ctx, sessionID, threadID, operationKey, false)
}

// CaptureReadOnly pins the live tree only in a managed operation ref. The branch,
// worktree and user index remain untouched, even when the index has staged edits.
func (m *Manager) CaptureReadOnly(ctx context.Context, sessionID, threadID int64, operationKey string) (SnapshotResult, error) {
	return m.snapshot(ctx, sessionID, threadID, operationKey, true)
}

func (m *Manager) snapshot(ctx context.Context, sessionID, threadID int64, operationKey string, readOnly bool) (SnapshotResult, error) {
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
	adminDir, err := m.managedAdminDir(sessionID, m.threadDir(sessionID, threadID))
	if err != nil {
		return SnapshotResult{}, err
	}
	head, ok, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil || !ok {
		return SnapshotResult{}, fmt.Errorf("%w: Thread branch is missing", ErrWorkspaceUnhealthy)
	}
	opRef := snapshotRef(threadID, operationKey)
	if readOnly {
		opRef = "refs/kk-studio/captures/" + filepath.Base(opRef)
	}
	if result, err := m.snapshotReplay(ctx, sessionID, threadID, opRef); err != nil || result.ReusedOperation {
		return result, err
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
	if readOnly {
		input := "verify " + branchRef(threadID) + " " + head + "\nverify " + pendingIndexRef(threadID) + "\ncreate " + opRef + " " + commit + "\n"
		if _, err := m.runGit(ctx, m.root, nil, strings.NewReader(input), 4096, m.bareArgs(sessionID, "update-ref", "--no-deref", "--stdin")...); err != nil {
			return m.handleSnapshotRefError(ctx, sessionID, threadID, opRef, err)
		}
		return SnapshotResult{Commit: commit, ReusedTree: reusedTree}, nil
	}
	if reusedTree {
		if err := m.writeSnapshotRefs(ctx, sessionID, threadID, commit, head, opRef, false); err != nil {
			return m.handleSnapshotRefError(ctx, sessionID, threadID, opRef, err)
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
	if err := m.writeSnapshotRefs(ctx, sessionID, threadID, commit, head, opRef, changed); err != nil {
		return m.handleSnapshotRefError(ctx, sessionID, threadID, opRef, err)
	}
	if changed {
		if err := indexGuard.replaceWith(workCopy); err != nil {
			return SnapshotResult{}, errors.Join(fmt.Errorf("snapshot index sync failed: %w", err), m.rollbackRefs(ctx, sessionID, threadID, commit, head, opRef))
		}
		input := fmt.Sprintf("verify %s %s\nverify %s %s\ndelete %s %s\n", branchRef(threadID), commit, opRef, commit, pendingIndexRef(threadID), commit)
		if _, err := m.runGit(ctx, m.root, nil, strings.NewReader(input), 4096, m.bareArgs(sessionID, "update-ref", "--no-deref", "--stdin")...); err != nil {
			return SnapshotResult{}, fmt.Errorf("%w: snapshot index completion unconfirmed for %s; recovery required: %w", ErrWorkspaceUnhealthy, commit, err)
		}
	}
	return SnapshotResult{Commit: commit}, nil
}

// Read the operation first: an observed mapping alone does not prove index publication.
func (m *Manager) snapshotReplay(ctx context.Context, sessionID, threadID int64, opRef string) (SnapshotResult, error) {
	mapped, found, err := m.optionalRef(ctx, sessionID, opRef)
	if err != nil {
		return SnapshotResult{}, err
	}
	if err := m.requireIndexComplete(ctx, sessionID, threadID); err != nil || !found {
		return SnapshotResult{}, err
	}
	// A rollback removes both refs. Recheck the mapping without taking Git write locks.
	current, _, err := m.optionalRef(ctx, sessionID, opRef)
	if err != nil {
		return SnapshotResult{}, err
	}
	if current != mapped {
		return SnapshotResult{}, fmt.Errorf("%w: snapshot mapping changed during replay", ErrWorkspaceUnhealthy)
	}
	commit, err := m.resolveCommit(ctx, sessionID, mapped)
	if err != nil {
		return SnapshotResult{}, err
	}
	return SnapshotResult{Commit: commit, ReusedOperation: true}, nil
}

func (m *Manager) handleSnapshotRefError(ctx context.Context, sessionID, threadID int64, opRef string, txErr error) (SnapshotResult, error) {
	if ctx.Err() != nil {
		return SnapshotResult{}, ctx.Err()
	}
	result, err := m.snapshotReplay(ctx, sessionID, threadID, opRef)
	if result.ReusedOperation {
		return result, nil
	}
	return SnapshotResult{}, errors.Join(txErr, err)
}

func (m *Manager) diffResolved(ctx context.Context, sessionID int64, fromCommit, toCommit string) ([]FileChange, error) {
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

func (m *Manager) Diff(ctx context.Context, sessionID int64, fromCommit, toCommit string) ([]FileChange, error) {
	if sessionID <= 0 {
		return nil, fmt.Errorf("%w: session ID must be positive", ErrInvalidArgument)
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

func (m *Manager) MergeBase(ctx context.Context, sessionID int64, sourceCommit, targetCommit string) (string, error) {
	if sessionID <= 0 {
		return "", fmt.Errorf("%w: session ID must be positive", ErrInvalidArgument)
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

func (m *Manager) ReadMaterial(ctx context.Context, sessionID int64, commit, relativePath string, maxBytes int64) ([]byte, error) {
	if sessionID <= 0 {
		return nil, fmt.Errorf("%w: session ID must be positive", ErrInvalidArgument)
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
