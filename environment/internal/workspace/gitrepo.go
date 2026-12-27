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
	"core.ignorecase":              true,
	"core.precomposeunicode":       true,
}

func isExitCode(err error, code int) bool {
	var exitErr *exec.ExitError
	return errors.As(err, &exitErr) && exitErr.ExitCode() == code
}

func (m *Manager) ensureSessionStorage(sessionID string) error {
	sessions := filepath.Join(m.root, "sessions")
	for _, dir := range []string{sessions, m.sessionDir(sessionID)} {
		if err := ensureRealDir(dir, 0o700); err != nil {
			return err
		}
	}
	threads := filepath.Join(m.sessionDir(sessionID), "threads")
	return ensureRealDir(threads, 0o700)
}

func (m *Manager) checkSessionStorage(sessionID string) error {
	for _, dir := range []string{filepath.Join(m.root, "sessions"), m.sessionDir(sessionID), filepath.Join(m.sessionDir(sessionID), "threads")} {
		info, err := os.Lstat(dir)
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return fmt.Errorf("%w: unsafe session storage directory", ErrUnsafeContent)
		}
	}
	return nil
}

func (m *Manager) checkConfigFile(ctx context.Context, sessionID, path string) error {
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() {
		return ErrUnsafeGitConfig
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "config", "--file="+path, "--no-includes", "--name-only", "--list", "-z")...)
	if err != nil {
		return fmt.Errorf("%w: unreadable config", ErrUnsafeGitConfig)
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

func (m *Manager) checkBare(ctx context.Context, sessionID string) error {
	if err := m.checkSessionStorage(sessionID); err != nil {
		return err
	}
	repo := m.repoDir(sessionID)
	info, err := os.Lstat(repo)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("%w: repository path is not a real directory", ErrUnsafeGitConfig)
	}
	if err := m.checkConfigFile(ctx, sessionID, filepath.Join(repo, "config")); err != nil {
		return err
	}
	adminRoot := filepath.Join(repo, "worktrees")
	if entries, err := os.ReadDir(adminRoot); err == nil {
		for _, entry := range entries {
			if !entry.IsDir() {
				continue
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
	if err != nil || strings.TrimSpace(string(out)) != "true" {
		return fmt.Errorf("%w: repository is not usable as a bare repository", ErrWorkspaceUnhealthy)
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

func (m *Manager) resolveCommit(ctx context.Context, sessionID, commit string) (string, error) {
	if !isHexObjectID(commit) {
		return "", fmt.Errorf("%w: commit must be a full hexadecimal object ID", ErrInvalidArgument)
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "rev-parse", "--verify", shortCommitRev(commit))...)
	if err != nil {
		return "", fmt.Errorf("%w: %s", ErrCommitUnavailable, commit)
	}
	resolved := strings.TrimSpace(string(out))
	if !isHexObjectID(resolved) {
		return "", fmt.Errorf("%w: %s", ErrCommitUnavailable, commit)
	}
	return resolved, nil
}

func (m *Manager) optionalRef(ctx context.Context, sessionID, ref string) (string, bool, error) {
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

func (m *Manager) verifyWorktree(ctx context.Context, sessionID, threadID string) (string, string) {
	wt := m.threadDir(sessionID, threadID)
	info, err := os.Lstat(wt)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return "", "WORKTREE_DIRECTORY_MISSING_OR_UNSAFE"
	}
	gitInfo, err := os.Lstat(filepath.Join(wt, ".git"))
	if err != nil || !gitInfo.Mode().IsRegular() {
		return "", "WORKTREE_GIT_LINK_INVALID"
	}
	out, err := m.runGit(ctx, wt, nil, nil, 4096, "rev-parse", "--git-common-dir")
	if err != nil {
		return "", "WORKTREE_GIT_LINK_BROKEN"
	}
	common := strings.TrimSpace(string(out))
	if !filepath.IsAbs(common) {
		common = filepath.Join(wt, common)
	}
	resolvedCommon, err1 := filepath.EvalSymlinks(common)
	resolvedRepo, err2 := filepath.EvalSymlinks(m.repoDir(sessionID))
	if err1 != nil || err2 != nil || resolvedCommon != resolvedRepo {
		return "", "WORKTREE_REPOSITORY_MISMATCH"
	}
	headRef, err := m.runGit(ctx, wt, nil, nil, 4096, "symbolic-ref", "-q", "HEAD")
	if err != nil || strings.TrimSpace(string(headRef)) != branchRef(threadID) {
		return "", "THREAD_BRANCH_MISMATCH"
	}
	head, ok, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil || !ok {
		return "", "THREAD_BRANCH_MISSING"
	}
	return head, ""
}

func (m *Manager) emptyTree(ctx context.Context, sessionID string) (string, error) {
	out, err := m.runGit(ctx, m.root, nil, strings.NewReader(""), 4096, m.bareArgs(sessionID, "mktree")...)
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(string(out)), nil
}

func (m *Manager) commitTree(ctx context.Context, sessionID, tree, parent, message string) (string, error) {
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

func (m *Manager) initBare(ctx context.Context, sessionID, threadID string) (string, error) {
	if err := m.ensureSessionStorage(sessionID); err != nil {
		return "", err
	}
	repo := m.repoDir(sessionID)
	if _, err := os.Lstat(repo); err == nil {
		return "", fmt.Errorf("%w: repository already exists", ErrDirectoryConflict)
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096,
		"init", "--bare", "--quiet", "--initial-branch="+branchName(threadID), repo); err != nil {
		return "", fmt.Errorf("init bare workspace repository: %w", err)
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
