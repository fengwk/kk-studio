package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func (m *Manager) Inspect(ctx context.Context, sessionID, threadID string) (Status, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return Status{}, err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	return m.inspectUnlocked(ctx, sessionID, threadID), nil
}

func (m *Manager) inspectUnlocked(ctx context.Context, sessionID, threadID string) Status {
	status := Status{
		SessionID: sessionID,
		ThreadID:  threadID,
		Directory: m.threadDir(sessionID, threadID),
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			status.Reason = "NOT_PREPARED"
		} else if errors.Is(err, ErrUnsafeGitConfig) {
			status.Reason = "UNSAFE_GIT_CONFIG"
		} else {
			status.Reason = "REPOSITORY_UNAVAILABLE"
		}
		return status
	}
	head, reason := m.verifyWorktree(ctx, sessionID, threadID)
	status.Commit = head
	status.Reason = reason
	status.Healthy = reason == ""
	return status
}

func (m *Manager) Prepare(ctx context.Context, sessionID, threadID string) (Status, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return Status{}, err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()

	if _, err := os.Lstat(m.sessionDir(sessionID)); err == nil {
		current := m.inspectUnlocked(ctx, sessionID, threadID)
		if current.Healthy {
			return current, nil
		}
		if _, repoErr := os.Lstat(m.repoDir(sessionID)); repoErr == nil {
			return current, fmt.Errorf("%w: %s; call RebuildBaseline explicitly to create a new baseline", ErrWorkspaceUnhealthy, current.Reason)
		}
		wt := m.threadDir(sessionID, threadID)
		if _, wtErr := os.Lstat(wt); wtErr == nil {
			if _, linkErr := os.Lstat(filepath.Join(wt, ".git")); linkErr == nil {
				return current, fmt.Errorf("%w: repository metadata is missing or damaged; call RebuildBaseline explicitly", ErrWorkspaceUnhealthy)
			}
			return current, fmt.Errorf("%w: orphan thread directory is preserved", ErrDirectoryConflict)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return Status{}, err
	}

	if _, err := m.initBare(ctx, sessionID, threadID); err != nil {
		return Status{}, err
	}
	wt := m.threadDir(sessionID, threadID)
	if _, err := os.Lstat(wt); err == nil {
		return Status{}, fmt.Errorf("%w: thread path exists", ErrDirectoryConflict)
	} else if !errors.Is(err, os.ErrNotExist) {
		return Status{}, err
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "add", "--quiet", wt, branchName(threadID))...); err != nil {
		return Status{}, fmt.Errorf("add initial Thread worktree: %w", err)
	}
	status := m.inspectUnlocked(ctx, sessionID, threadID)
	if !status.Healthy {
		return status, fmt.Errorf("%w: %s", ErrWorkspaceUnhealthy, status.Reason)
	}
	return status, nil
}

func (m *Manager) ForkThread(ctx context.Context, sessionID, targetThreadID, commit string) (Status, error) {
	if err := validateIDs(sessionID, targetThreadID); err != nil {
		return Status{}, err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	if err := m.checkBare(ctx, sessionID); err != nil {
		return Status{}, fmt.Errorf("%w: repository check failed: %w", ErrWorkspaceUnhealthy, err)
	}
	resolved, err := m.resolveCommit(ctx, sessionID, commit)
	if err != nil {
		return Status{}, err
	}
	wt := m.threadDir(sessionID, targetThreadID)
	if _, err := os.Lstat(wt); err == nil {
		return Status{}, fmt.Errorf("%w: target Thread directory exists", ErrDirectoryConflict)
	} else if !errors.Is(err, os.ErrNotExist) {
		return Status{}, err
	}
	if _, ok, err := m.optionalRef(ctx, sessionID, branchRef(targetThreadID)); err != nil {
		return Status{}, err
	} else if ok {
		return Status{}, fmt.Errorf("%w: target Thread Git ref exists", ErrDirectoryConflict)
	}
	if err := m.ensureSessionStorage(sessionID); err != nil {
		return Status{}, err
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "add", "--quiet", "-b", branchName(targetThreadID), wt, resolved)...); err != nil {
		return Status{}, fmt.Errorf("add Thread worktree at historical commit: %w", err)
	}
	status := m.inspectUnlocked(ctx, sessionID, targetThreadID)
	if !status.Healthy || status.Commit != resolved {
		return status, fmt.Errorf("%w: created worktree did not start at requested commit", ErrWorkspaceUnhealthy)
	}
	return status, nil
}

// RebuildBaseline explicitly creates a new parentless current baseline from existing files.
// Damaged repository metadata and stale .git links are quarantined, never deleted.
func (m *Manager) RebuildBaseline(ctx context.Context, sessionID, threadID string) (SnapshotResult, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return SnapshotResult{}, err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()

	if err := m.ensureSessionStorage(sessionID); err != nil {
		return SnapshotResult{}, err
	}
	wt := m.threadDir(sessionID, threadID)
	if err := ensureRealDir(wt, 0o700); err != nil {
		return SnapshotResult{}, err
	}
	files, err := m.scanWorktree(sessionID, wt)
	if err != nil {
		return SnapshotResult{}, err
	}

	if err := m.checkBare(ctx, sessionID); err != nil {
		if ctx.Err() != nil {
			return SnapshotResult{}, ctx.Err()
		}
		if err := m.ensureSessionStorage(sessionID); err != nil {
			return SnapshotResult{}, err
		}
		quarantine, err := m.quarantineDir(sessionID)
		if err != nil {
			return SnapshotResult{}, err
		}
		if _, err := os.Lstat(m.repoDir(sessionID)); err == nil {
			backup := filepath.Join(quarantine, "repository.git-"+uuid.New())
			if err := os.Rename(m.repoDir(sessionID), backup); err != nil {
				return SnapshotResult{}, fmt.Errorf("quarantine damaged repository: %w", err)
			}
		} else if !errors.Is(err, os.ErrNotExist) {
			return SnapshotResult{}, err
		}
		if _, err := m.initBare(ctx, sessionID, threadID); err != nil {
			return SnapshotResult{}, err
		}
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		return SnapshotResult{}, err
	}
	commit, err := m.createTreeCommit(ctx, sessionID, threadID, files, "", "Rebuild workspace baseline "+uuid.New())
	if err != nil {
		return SnapshotResult{}, err
	}
	oldHead, _, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil {
		return SnapshotResult{}, err
	}
	if err := m.rebindWorktree(ctx, sessionID, threadID, wt, commit); err != nil {
		return SnapshotResult{}, err
	}
	if err := m.updateRefCAS(ctx, sessionID, branchRef(threadID), commit, oldHead); err != nil {
		return SnapshotResult{}, err
	}
	if _, err := m.runGit(ctx, wt, nil, nil, 4096, "read-tree", commit); err != nil {
		return SnapshotResult{}, fmt.Errorf("refresh rebuilt worktree index: %w", err)
	}
	return SnapshotResult{Commit: commit}, nil
}

func (m *Manager) quarantineDir(sessionID string) (string, error) {
	dir := filepath.Join(m.sessionDir(sessionID), "quarantine")
	if err := ensureRealDir(dir, 0o700); err != nil {
		return "", err
	}
	return dir, nil
}

func (m *Manager) rebindWorktree(ctx context.Context, sessionID, threadID, wt, startCommit string) error {
	threadsDir := filepath.Join(m.sessionDir(sessionID), "threads")
	if err := ensureRealDir(threadsDir, 0o700); err != nil {
		return err
	}
	tempDir, err := os.MkdirTemp(threadsDir, ".rebind-")
	if err != nil {
		return err
	}
	defer func() {
		_ = os.Remove(tempDir)
	}()

	tempBranchName := "rebind/" + uuid.New()
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "add", "--quiet", "--no-checkout", "-b", tempBranchName, tempDir, startCommit)...); err != nil {
		return fmt.Errorf("create temporary worktree metadata: %w", err)
	}
	tempGit := filepath.Join(tempDir, ".git")
	quarantine, err := m.quarantineDir(sessionID)
	if err != nil {
		return err
	}
	oldGit := filepath.Join(wt, ".git")
	if _, err := os.Lstat(oldGit); err == nil {
		if err := os.Rename(oldGit, filepath.Join(quarantine, "worktree.git-"+uuid.New())); err != nil {
			return fmt.Errorf("quarantine stale worktree metadata: %w", err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if err := os.Rename(tempGit, oldGit); err != nil {
		return fmt.Errorf("install rebound worktree link: %w", err)
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "repair", wt)...); err != nil {
		return fmt.Errorf("repair rebound worktree: %w", err)
	}
	if _, err := m.runGit(ctx, wt, nil, nil, 4096, "symbolic-ref", "HEAD", branchRef(threadID)); err != nil {
		return fmt.Errorf("restore Thread branch HEAD: %w", err)
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "update-ref", "-d", "refs/heads/"+tempBranchName)...); err != nil {
		return err
	}
	return nil
}

func (m *Manager) updateRefCAS(ctx context.Context, sessionID, ref, value, oldValue string) error {
	args := []string{"update-ref", ref, value, oldValue}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, args...)...); err != nil {
		return fmt.Errorf("compare-and-swap workspace ref: %w", err)
	}
	return nil
}
