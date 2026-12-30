package workspace

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

var allowedLocalConfigKeys = map[string]bool{
	"core.repositoryformatversion": true,
	"core.filemode":                true,
	"core.bare":                    true,
	"core.logallrefupdates":        true,
	"core.longpaths":               true,
	"core.ignorecase":              true,
	"core.precomposeunicode":       true,
	"core.symlinks":                true,
}

func isExitCode(err error, code int) bool {
	var exitErr *exec.ExitError
	return errors.As(err, &exitErr) && exitErr.ExitCode() == code
}

func isPermissionError(err error) bool {
	return errors.Is(err, os.ErrPermission) ||
		strings.Contains(strings.ToLower(err.Error()), "permission denied") ||
		strings.Contains(strings.ToLower(err.Error()), "operation not permitted")
}

func (m *Manager) ensureSessionStorage(sessionID int64) error {
	for _, dir := range []string{m.root, m.sessionDir(sessionID)} {
		if err := ensureRealDir(dir, 0o700); err != nil {
			return err
		}
	}
	return ensureRealDir(filepath.Join(m.sessionDir(sessionID), "threads"), 0o700)
}

func (m *Manager) checkSessionStorage(sessionID int64) error {
	for _, dir := range []string{
		m.root,
		m.sessionDir(sessionID),
		filepath.Join(m.sessionDir(sessionID), "threads"),
	} {
		info, err := os.Lstat(dir)
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return fmt.Errorf("%w: unsafe session storage directory", ErrUnsafeContent)
		}
	}
	resolvedRoot, err1 := filepath.EvalSymlinks(m.root)
	resolvedSession, err2 := filepath.EvalSymlinks(m.sessionDir(sessionID))
	if err1 != nil || err2 != nil || !pathInside(resolvedRoot, resolvedSession) {
		return fmt.Errorf("%w: Session storage escapes persistent root", ErrUnsafeContent)
	}
	return nil
}

func (m *Manager) checkConfigFile(ctx context.Context, sessionID int64, path string) error {
	if _, err := readRegularFile(path, 4<<20); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("%w: missing Git config: %w", ErrRepositoryCorrupt, err)
		}
		return err
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "config", "--file="+path, "--no-includes", "--name-only", "--list", "-z")...)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if errors.Is(err, ErrGitUnavailable) || isPermissionError(err) {
			return err
		}
		return fmt.Errorf("read Git config failed: %w", err)
	}
	for _, raw := range bytes.Split(out, []byte{0}) {
		if len(raw) == 0 {
			continue
		}
		key := strings.ToLower(string(raw))
		if !allowedLocalConfigKeys[key] {
			return fmt.Errorf("%w: config key %q is not allowed", ErrUnsafeGitConfig, key)
		}
	}
	return nil
}

func (m *Manager) checkRepoSubdir(repo, name string, required bool) error {
	dir := filepath.Join(repo, name)
	info, err := os.Lstat(dir)
	if errors.Is(err, os.ErrNotExist) {
		if required {
			return fmt.Errorf("%w: missing %s directory", ErrRepositoryCorrupt, name)
		}
		return nil
	}
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("%w: %s metadata path is not a real directory", ErrUnsafeContent, name)
	}
	resolvedRepo, err1 := filepath.EvalSymlinks(repo)
	resolvedDir, err2 := filepath.EvalSymlinks(dir)
	if err1 != nil || err2 != nil || !pathInside(resolvedRepo, resolvedDir) {
		return fmt.Errorf("%w: %s metadata path escapes repository", ErrUnsafeContent, name)
	}
	return nil
}

func (m *Manager) rejectMetadataSymlinks(root string) error {
	return filepath.WalkDir(root, func(path string, entry os.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		info, err := os.Lstat(path)
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 || (!info.IsDir() && !info.Mode().IsRegular()) {
			return fmt.Errorf("%w: unsafe metadata entry at %s", ErrUnsafeContent, path)
		}
		return nil
	})
}

func looksLikeCorruptGitError(err error) bool {
	if !isExitCode(err, 128) {
		return false
	}
	text := strings.ToLower(err.Error())
	for _, phrase := range []string{"not a git repository", "corrupt", "bad object", "object file", "unable to read", "bad tree"} {
		if strings.Contains(text, phrase) {
			return true
		}
	}
	return false
}

func (m *Manager) checkBare(ctx context.Context, sessionID int64) error {
	if err := m.checkSessionStorage(sessionID); err != nil {
		return err
	}
	repo := m.repoDir(sessionID)
	info, err := os.Lstat(repo)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("%w: repository path is not a real directory", ErrUnsafeContent)
	}
	if err := m.requireSessionOwner(sessionID); err != nil {
		return err
	}
	if err := m.requireRepoOwner(sessionID); err != nil {
		return err
	}
	if err := m.checkRepoSubdir(repo, "objects", true); err != nil {
		return err
	}
	if err := m.checkRepoSubdir(repo, "objects/info", false); err != nil {
		return err
	}
	if err := m.checkRepoSubdir(repo, "objects/pack", false); err != nil {
		return err
	}
	if err := m.checkRepoSubdir(repo, "refs", true); err != nil {
		return err
	}
	if err := m.checkRepoSubdir(repo, "worktrees", false); err != nil {
		return err
	}
	for _, name := range []string{"alternates", "http-alternates"} {
		alternates := filepath.Join(repo, "objects", "info", name)
		if _, err := os.Lstat(alternates); err == nil {
			return fmt.Errorf("%w: object alternates are not permitted", ErrUnsafeGitConfig)
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	for _, item := range []struct {
		path     string
		required bool
	}{
		{filepath.Join(repo, "objects", "pack"), false},
		{filepath.Join(repo, "objects", "info"), false},
		{filepath.Join(repo, "refs"), true},
		{filepath.Join(repo, "worktrees"), false},
		{filepath.Join(repo, "logs"), false},
	} {
		if _, err := os.Lstat(item.path); err == nil {
			if err := m.rejectMetadataSymlinks(item.path); err != nil {
				return err
			}
		} else if errors.Is(err, os.ErrNotExist) {
			if item.required {
				return fmt.Errorf("%w: missing repository metadata directory", ErrRepositoryCorrupt)
			}
		} else {
			return err
		}
	}
	objectsEntries, err := os.ReadDir(filepath.Join(repo, "objects"))
	if err != nil {
		return err
	}
	for _, entry := range objectsEntries {
		info, err := os.Lstat(filepath.Join(repo, "objects", entry.Name()))
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return fmt.Errorf("%w: unsafe objects directory entry", ErrUnsafeContent)
		}
	}
	if info, err := os.Lstat(filepath.Join(repo, "packed-refs")); err == nil {
		if !info.Mode().IsRegular() {
			return fmt.Errorf("%w: packed-refs is not a regular file", ErrUnsafeContent)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if err := m.checkConfigFile(ctx, sessionID, filepath.Join(repo, "config")); err != nil {
		return err
	}
	if _, err := readRegularFile(filepath.Join(repo, "HEAD"), 4096); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("%w: missing bare HEAD: %w", ErrRepositoryCorrupt, err)
		}
		return err
	}
	adminRoot := filepath.Join(repo, "worktrees")
	if entries, err := os.ReadDir(adminRoot); err == nil {
		for _, entry := range entries {
			if entry.Type()&os.ModeSymlink != 0 || !entry.IsDir() {
				return fmt.Errorf("%w: unsafe worktree admin entry", ErrUnsafeContent)
			}
			configPath := filepath.Join(adminRoot, entry.Name(), "config.worktree")
			if _, err := os.Lstat(configPath); err == nil {
				if err := m.checkConfigFile(ctx, sessionID, configPath); err != nil {
					return err
				}
			} else if !errors.Is(err, os.ErrNotExist) {
				return err
			}
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, "rev-parse", "--is-bare-repository")...)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if errors.Is(err, ErrGitUnavailable) || isPermissionError(err) {
			return err
		}
		if looksLikeCorruptGitError(err) {
			return fmt.Errorf("%w: bare repository inspection failed: %w", ErrRepositoryCorrupt, err)
		}
		return fmt.Errorf("inspect bare repository failed: %w", err)
	}
	if strings.TrimSpace(string(out)) != "true" {
		return fmt.Errorf("%w: repository is not bare", ErrRepositoryCorrupt)
	}
	return nil
}

func (m *Manager) probeGit(ctx context.Context) error {
	exe, err := m.executable()
	if err != nil {
		return ErrGitUnavailable
	}
	cmd := exec.CommandContext(ctx, exe, "--version")
	if info, statErr := os.Stat(m.root); statErr == nil && info.IsDir() {
		cmd.Dir = m.root
	}
	cmd.Env = cleanGitEnv(nil)
	if err := cmd.Run(); err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return fmt.Errorf("%w: %v", ErrGitUnavailable, err)
	}
	return nil
}

func isHexObjectID(value string) bool {
	if len(value) != 40 && len(value) != 64 {
		return false
	}
	for _, ch := range value {
		if !(ch >= '0' && ch <= '9' || ch >= 'a' && ch <= 'f') {
			return false
		}
	}
	return true
}

func (m *Manager) resolveCommit(ctx context.Context, sessionID int64, commit string) (string, error) {
	if !isHexObjectID(commit) {
		return "", fmt.Errorf("%w: commit must be a full hexadecimal object ID", ErrInvalidArgument)
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "rev-parse", "--verify", shortCommitRev(commit))...)
	if err != nil {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		return "", fmt.Errorf("%w: %s", ErrCommitUnavailable, commit)
	}
	resolved := strings.TrimSpace(string(out))
	if !isHexObjectID(resolved) {
		return "", fmt.Errorf("%w: %s", ErrCommitUnavailable, commit)
	}
	return resolved, nil
}

func (m *Manager) optionalRef(ctx context.Context, sessionID int64, ref string) (string, bool, error) {
	out, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "rev-parse", "--verify", "--quiet", ref)...)
	if err != nil {
		if isExitCode(err, 1) {
			return "", false, nil
		}
		return "", false, err
	}
	value := strings.TrimSpace(string(out))
	if !isHexObjectID(value) {
		return "", false, fmt.Errorf("%w: invalid object at %s", ErrWorkspaceUnhealthy, ref)
	}
	return value, true, nil
}

// managedAdminDir validates the gitfile and its back-pointers before Git reads them.
func (m *Manager) managedAdminDir(sessionID int64, wt string) (string, error) {
	info, err := os.Lstat(wt)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return "", fmt.Errorf("%w: worktree directory is missing or unsafe", ErrWorkspaceUnhealthy)
	}
	gitPath := filepath.Join(wt, ".git")
	gitInfo, err := os.Lstat(gitPath)
	if err != nil {
		return "", err
	}
	if !gitInfo.Mode().IsRegular() {
		return "", fmt.Errorf("%w: .git is not a managed gitfile", ErrUnsafeContent)
	}
	raw, err := readRegularFile(gitPath, 4096)
	if err != nil {
		return "", err
	}
	text := strings.TrimSpace(string(raw))
	if !strings.HasPrefix(text, "gitdir: ") || strings.Contains(text, "\n") {
		return "", fmt.Errorf("%w: malformed gitfile", ErrUnsafeContent)
	}
	rawTarget := strings.TrimSpace(strings.TrimPrefix(text, "gitdir: "))
	target := filepath.Clean(filepath.FromSlash(rawTarget))
	worktreesDir := filepath.Join(m.repoDir(sessionID), "worktrees")
	if !filepath.IsAbs(target) || filepath.Dir(target) != worktreesDir || rawTarget != target && filepath.ToSlash(target) != rawTarget {
		return "", fmt.Errorf("%w: gitfile target is outside Session worktrees", ErrUnsafeContent)
	}
	repo := m.repoDir(sessionID)
	if repoInfo, err := os.Lstat(repo); err == nil {
		if repoInfo.Mode()&os.ModeSymlink != 0 || !repoInfo.IsDir() {
			return "", fmt.Errorf("%w: unsafe repository metadata path", ErrUnsafeContent)
		}
		if wtInfo, err := os.Lstat(worktreesDir); err == nil {
			if wtInfo.Mode()&os.ModeSymlink != 0 || !wtInfo.IsDir() {
				return "", fmt.Errorf("%w: unsafe worktrees metadata directory", ErrUnsafeContent)
			}
		} else if !errors.Is(err, os.ErrNotExist) {
			return "", err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}

	adminInfo, err := os.Lstat(target)
	if err != nil {
		return "", err
	}
	if adminInfo.Mode()&os.ModeSymlink != 0 || !adminInfo.IsDir() {
		return "", fmt.Errorf("%w: admin path is not a real directory", ErrUnsafeContent)
	}
	if err := validateAdminBacklink(repo, target, gitPath); err != nil {
		return "", err
	}
	return target, nil
}

func validateAdminBacklink(repo, target, gitPath string) error {
	resolvedAdmin, err1 := filepath.EvalSymlinks(target)
	resolvedRepo, err2 := filepath.EvalSymlinks(repo)
	if err1 != nil || err2 != nil || !pathInside(resolvedRepo, resolvedAdmin) {
		return fmt.Errorf("%w: admin path escapes bare repository", ErrUnsafeContent)
	}
	commondirRaw, err := readRegularFile(filepath.Join(target, "commondir"), 4096)
	if err != nil {
		return classifyAdminReadError("commondir", err)
	}
	common := strings.TrimSpace(string(commondirRaw))
	common = filepath.FromSlash(common)
	if !filepath.IsAbs(common) {
		common = filepath.Join(target, common)
	}
	resolvedCommon, err1 := filepath.EvalSymlinks(common)
	if err1 != nil || resolvedCommon != resolvedRepo {
		return fmt.Errorf("%w: commondir does not point to Session bare repository", ErrUnsafeContent)
	}
	backRaw, err := readRegularFile(filepath.Join(target, "gitdir"), 4096)
	if err != nil {
		return classifyAdminReadError("gitdir", err)
	}
	back := filepath.Clean(filepath.FromSlash(strings.TrimSpace(string(backRaw))))
	if back != filepath.Clean(gitPath) {
		return fmt.Errorf("%w: admin back-pointer belongs to another directory", ErrUnsafeContent)
	}
	if _, err := readRegularFile(filepath.Join(target, "HEAD"), 4096); err != nil {
		return classifyAdminReadError("HEAD", err)
	}
	return nil
}

// Missing components inside a present admin directory do not prove that the
// registration is absent. Preserve operational errors and refuse incomplete links.
func classifyAdminReadError(component string, err error) error {
	if errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("%w: missing worktree admin %s", ErrUnsafeContent, component)
	}
	return err
}

func (m *Manager) verifyWorktree(ctx context.Context, sessionID, threadID int64) (string, string) {
	if _, err := m.readThreadOwner(sessionID, threadID); err != nil {
		return "", "WORKTREE_OWNERSHIP_UNVERIFIED"
	}
	wt := m.threadDir(sessionID, threadID)
	adminDir, err := m.managedAdminDir(sessionID, wt)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return "", "WORKTREE_GIT_FILE_MISSING"
		}
		if isPermissionError(err) || (!errors.Is(err, ErrUnsafeContent) && !errors.Is(err, ErrWorkspaceUnhealthy)) {
			return "", "REPOSITORY_UNAVAILABLE"
		}
		return "", "WORKTREE_GIT_METADATA_UNSAFE"
	}
	headRef, err := m.runGit(ctx, wt, nil, nil, 4096, "--git-dir="+adminDir, "--work-tree="+wt, "symbolic-ref", "-q", "HEAD")
	if err != nil && (ctx.Err() != nil || !isExitCode(err, 1)) {
		return "", "REPOSITORY_UNAVAILABLE"
	}
	if strings.TrimSpace(string(headRef)) != branchRef(threadID) {
		return "", "THREAD_BRANCH_MISMATCH"
	}
	head, ok, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil {
		return "", "REPOSITORY_UNAVAILABLE"
	}
	if !ok {
		return "", "THREAD_BRANCH_MISSING"
	}
	return head, ""
}

func (m *Manager) emptyTree(ctx context.Context, sessionID int64) (string, error) {
	out, err := m.runGit(ctx, m.root, nil, strings.NewReader(""), 4096, m.bareArgs(sessionID, "mktree")...)
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(string(out)), nil
}

func (m *Manager) commitTree(ctx context.Context, sessionID int64, tree, parent, message string) (string, error) {
	identity := []string{
		"GIT_AUTHOR_NAME=KK Studio",
		"GIT_AUTHOR_EMAIL=workspace@localhost",
		"GIT_COMMITTER_NAME=KK Studio",
		"GIT_COMMITTER_EMAIL=workspace@localhost",
	}
	args := []string{"commit-tree", tree}
	if parent != "" {
		args = append(args, "-p", parent)
	}
	args = append(args, "-m", message)
	out, err := m.runGit(ctx, m.root, identity, nil, 4096, m.bareArgs(sessionID, args...)...)
	if err != nil {
		return "", err
	}
	commit := strings.TrimSpace(string(out))
	if !isHexObjectID(commit) {
		return "", fmt.Errorf("unexpected commit-tree output")
	}
	return commit, nil
}

func (m *Manager) initBareRepository(ctx context.Context, sessionID, threadID int64) error {
	if err := m.ensureSessionStorage(sessionID); err != nil {
		return err
	}
	if err := m.ensureSessionOwner(sessionID); err != nil {
		return err
	}
	repo := m.repoDir(sessionID)
	// Do not publish an unowned, partially initialized repo on failure. Other
	// Threads may need to retry against this same location after quarantine.
	staged, err := os.MkdirTemp(m.sessionDir(sessionID), ".repo-init-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(staged)
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096,
		"init", "--bare", "--template=", "--quiet", "--initial-branch="+branchName(threadID), staged); err != nil {
		return fmt.Errorf("init bare workspace repository: %w", err)
	}
	// Persisted for Git commands that Agents and users run inside the worktrees.
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096,
		"config", "--file="+filepath.Join(staged, "config"), "core.longpaths", "true"); err != nil {
		return fmt.Errorf("enable long paths in workspace repository: %w", err)
	}
	if err := writeNewJSON(filepath.Join(staged, filepath.Base(m.repoOwnerPath(sessionID))), repoOwnerMarker(sessionID)); err != nil {
		return err
	}
	if _, err := os.Lstat(repo); err == nil {
		return fmt.Errorf("%w: repository already exists", ErrDirectoryConflict)
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return os.Rename(staged, repo)
}

func (m *Manager) initBare(ctx context.Context, sessionID, threadID int64) (string, error) {
	if err := m.initBareRepository(ctx, sessionID, threadID); err != nil {
		return "", err
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		return "", err
	}
	tree, err := m.emptyTree(ctx, sessionID)
	if err != nil {
		return "", err
	}
	commit, err := m.commitTree(ctx, sessionID, tree, "", "Initial managed workspace baseline")
	if err != nil {
		return "", err
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "update-ref", branchRef(threadID), commit)...); err != nil {
		return "", err
	}
	return commit, nil
}
