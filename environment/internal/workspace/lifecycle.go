package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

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
		status.Reason = m.bareFailureReason(ctx, sessionID, threadID, err)
		return status
	}
	head, reason := m.verifyWorktree(ctx, sessionID, threadID)
	status.Commit = head
	status.Reason = reason
	status.Healthy = reason == ""
	return status
}

// bareFailureReason reserves REPOSITORY_CORRUPT for confirmed corruption or owned metadata loss.
// Timeouts, missing Git, permission errors and ordinary Git/IO failures stay REPOSITORY_UNAVAILABLE.
func (m *Manager) bareFailureReason(ctx context.Context, sessionID, threadID string, checkErr error) string {
	if ctx.Err() != nil || errors.Is(checkErr, context.Canceled) || errors.Is(checkErr, context.DeadlineExceeded) ||
		errors.Is(checkErr, ErrGitUnavailable) || isPermissionError(checkErr) {
		return "REPOSITORY_UNAVAILABLE"
	}
	if errors.Is(checkErr, ErrUnsafeGitConfig) {
		return "UNSAFE_GIT_CONFIG"
	}
	if errors.Is(checkErr, ErrRepositoryCorrupt) {
		return "REPOSITORY_CORRUPT"
	}
	if errors.Is(checkErr, ErrUnsafeContent) {
		if m.requireSessionOwner(sessionID) != nil {
			return "WORKTREE_OWNERSHIP_UNVERIFIED"
		}
		return "UNSAFE_METADATA"
	}
	if _, statErr := os.Lstat(m.repoDir(sessionID)); statErr == nil {
		if errors.Is(checkErr, os.ErrNotExist) {
			return "WORKTREE_OWNERSHIP_UNVERIFIED"
		}
		return "REPOSITORY_UNAVAILABLE"
	} else if !errors.Is(statErr, os.ErrNotExist) {
		return "REPOSITORY_UNAVAILABLE"
	}
	// Bare repository directory is confirmed absent: distinguish owned metadata loss from never-prepared.
	if m.requireSessionOwner(sessionID) == nil {
		if _, ownerErr := m.readThreadOwner(sessionID, threadID); ownerErr == nil {
			return "REPOSITORY_CORRUPT"
		}
	}
	if _, sessionErr := os.Lstat(m.sessionDir(sessionID)); errors.Is(sessionErr, os.ErrNotExist) {
		return "NOT_PREPARED"
	}
	return "WORKTREE_OWNERSHIP_UNVERIFIED"
}

// rebuildableInspectionStatus is the closed set of inspection reasons RebuildBaseline may act on.
// Healthy, unavailable, never-prepared, mismatched-branch and ownership-unverified states are excluded.
func rebuildableInspectionStatus(reason string) bool {
	switch reason {
	case "REPOSITORY_CORRUPT", "UNSAFE_GIT_CONFIG", "WORKTREE_GIT_FILE_MISSING", "THREAD_BRANCH_MISSING":
		return true
	default:
		return false
	}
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
			return current, fmt.Errorf("%w: %s", ErrWorkspaceUnhealthy, current.Reason)
		}
		wt := m.threadDir(sessionID, threadID)
		if _, wtErr := os.Lstat(wt); wtErr == nil {
			if _, markerErr := os.Lstat(m.threadOwnerPath(sessionID, threadID)); markerErr == nil {
				return current, fmt.Errorf("%w: repository metadata is missing or damaged; call RebuildBaseline explicitly", ErrWorkspaceUnhealthy)
			}
			return current, fmt.Errorf("%w: orphan thread directory is preserved", ErrDirectoryConflict)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return Status{}, err
	}

	initialCommit, err := m.initBare(ctx, sessionID, threadID)
	if err != nil {
		return Status{}, err
	}
	if err := writeNewJSON(m.threadOwnerPath(sessionID, threadID), threadOwnerMarker(sessionID, threadID, initialCommit)); err != nil {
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
	ownerPath := m.threadOwnerPath(sessionID, targetThreadID)
	if _, err := os.Lstat(ownerPath); err == nil {
		owner, err := m.readThreadOwner(sessionID, targetThreadID)
		if err != nil || owner.InitialCommit != resolved {
			return Status{}, fmt.Errorf("%w: target Thread was initialized from a different commit", ErrDirectoryConflict)
		}
		if _, err := os.Lstat(wt); err != nil {
			return Status{}, fmt.Errorf("%w: managed target Thread directory is missing or inaccessible", ErrDirectoryConflict)
		}
		status := m.inspectUnlocked(ctx, sessionID, targetThreadID)
		if !status.Healthy {
			return status, fmt.Errorf("%w: existing target Thread worktree is unhealthy: %s", ErrWorkspaceUnhealthy, status.Reason)
		}
		// Idempotent replay intentionally ignores HEAD advances after initial creation.
		return status, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return Status{}, err
	}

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
	if err := writeNewJSON(ownerPath, threadOwnerMarker(sessionID, targetThreadID, resolved)); err != nil {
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

type rebuildLinkMode int

const (
	rebuildExistingAdmin rebuildLinkMode = iota
	rebuildFreshAdmin
)

// maxRebuildTickets bounds process-local pending rebuild tickets, including tickets armed for
// canonical but non-existent targets; replacing a target's ticket never grows the map.
const maxRebuildTickets = 1024

type rebuildTicket struct {
	id      string
	expires time.Time
}

func rebuildTicketKey(sessionID, threadID string) string {
	return sessionID + "/" + threadID
}

// ArmRebuild issues a fresh random one-shot rebuild ticket for (sessionID, threadID) inside the
// Manager session lock. A newer ticket replaces any unconsumed ticket for the same target.
// Tickets live only in this Manager's memory and are never persisted.
func (m *Manager) ArmRebuild(sessionID, threadID string) (string, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return "", err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	m.ticketMu.Lock()
	defer m.ticketMu.Unlock()
	if m.rebuildTickets == nil {
		m.rebuildTickets = make(map[string]rebuildTicket)
	}
	key := rebuildTicketKey(sessionID, threadID)
	now := time.Now()
	// An ARM response can be lost before the caller obtains the ticket.
	if len(m.rebuildTickets) >= maxRebuildTickets {
		for k, pending := range m.rebuildTickets {
			if !now.Before(pending.expires) {
				delete(m.rebuildTickets, k)
			}
		}
	}
	if _, exists := m.rebuildTickets[key]; !exists && len(m.rebuildTickets) >= maxRebuildTickets {
		return "", fmt.Errorf("%w: rebuild ticket capacity reached", ErrInvalidArgument)
	}
	ticket := uuid.New()
	m.rebuildTickets[key] = rebuildTicket{id: ticket, expires: now.Add(2 * time.Minute)}
	return ticket, nil
}

// FenceRebuild revokes every unconsumed ticket for (sessionID, threadID) inside the same session
// lock held by RebuildBaseline. Returning nil therefore proves no previously armed rebuild is
// still running or can still enter with a ticket issued before this fence.
func (m *Manager) FenceRebuild(sessionID, threadID string) error {
	if err := validateIDs(sessionID, threadID); err != nil {
		return err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	m.ticketMu.Lock()
	defer m.ticketMu.Unlock()
	delete(m.rebuildTickets, rebuildTicketKey(sessionID, threadID))
	return nil
}

// RebuildBaseline explicitly creates a new parentless current baseline from existing files.
// It consumes ticket once under the session lock before running all safety rechecks and rebuild
// steps; there is no ticketless rebuild path.
// Only marker-proven internal metadata is quarantined; user .git directories and external pointers never move.
func (m *Manager) RebuildBaseline(ctx context.Context, sessionID, threadID, ticket string) (SnapshotResult, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return SnapshotResult{}, err
	}
	if !uuid.Canonical(ticket) {
		return SnapshotResult{}, ErrRebuildTicket
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	key := rebuildTicketKey(sessionID, threadID)
	m.ticketMu.Lock()
	pending := m.rebuildTickets[key]
	valid := pending.id == ticket && time.Now().Before(pending.expires)
	if valid {
		delete(m.rebuildTickets, key)
	}
	m.ticketMu.Unlock()
	if !valid {
		return SnapshotResult{}, ErrRebuildTicket
	}
	if err := ctx.Err(); err != nil {
		return SnapshotResult{}, err
	}
	if err := m.checkSessionStorage(sessionID); err != nil {
		return SnapshotResult{}, err
	}
	if err := m.requireSessionOwner(sessionID); err != nil {
		return SnapshotResult{}, err
	}
	if _, err := m.readThreadOwner(sessionID, threadID); err != nil {
		return SnapshotResult{}, err
	}

	wt := m.threadDir(sessionID, threadID)
	wtInfo, err := os.Lstat(wt)
	if err != nil {
		return SnapshotResult{}, fmt.Errorf("worktree directory must already exist: %w", err)
	}
	if wtInfo.Mode()&os.ModeSymlink != 0 || !wtInfo.IsDir() {
		return SnapshotResult{}, fmt.Errorf("%w: worktree path is not a real directory", ErrUnsafeContent)
	}

	linkMode := rebuildFreshAdmin
	adminDir := ""
	_, gitErr := os.Lstat(filepath.Join(wt, ".git"))
	if errors.Is(gitErr, os.ErrNotExist) {
		linkMode = rebuildFreshAdmin
	} else if gitErr != nil {
		return SnapshotResult{}, gitErr
	} else {
		adminDir, err = m.managedAdminDir(sessionID, wt, true)
		if err != nil {
			return SnapshotResult{}, fmt.Errorf("refusing unmanaged or external .git metadata: %w", err)
		}
		if _, statErr := os.Lstat(adminDir); errors.Is(statErr, os.ErrNotExist) {
			linkMode = rebuildFreshAdmin
		} else if statErr != nil {
			return SnapshotResult{}, statErr
		}
	}

	files, err := m.scanWorktree(wt)
	if err != nil {
		return SnapshotResult{}, err
	}
	// Prove Git exists and is executable before quarantining anything. Never quarantine on missing Git/timeout.
	if err := m.probeGit(ctx); err != nil {
		return SnapshotResult{}, err
	}

	// Re-evaluate inside the host session lock: only confirmed corruption/metadata loss is rebuildable.
	inspected := m.inspectUnlocked(ctx, sessionID, threadID)
	if err := ctx.Err(); err != nil {
		return SnapshotResult{}, err
	}
	if inspected.Healthy || !rebuildableInspectionStatus(inspected.Reason) {
		if inspected.Reason == "UNSAFE_METADATA" || inspected.Reason == "WORKTREE_GIT_METADATA_UNSAFE" {
			return SnapshotResult{}, fmt.Errorf("%w: baseline rebuild refused for status %s", ErrUnsafeContent, inspected.Reason)
		}
		return SnapshotResult{}, fmt.Errorf("baseline rebuild refused for inspection status %q", inspected.Reason)
	}

	repo := m.repoDir(sessionID)
	replacedRepo := false
	if _, statErr := os.Lstat(repo); statErr == nil {
		if err := m.requireRepoOwner(sessionID); err != nil {
			return SnapshotResult{}, fmt.Errorf("refusing unowned repository path: %w", err)
		}
	} else if !errors.Is(statErr, os.ErrNotExist) {
		return SnapshotResult{}, statErr
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		if ctx.Err() != nil {
			return SnapshotResult{}, ctx.Err()
		}
		_, statErr := os.Lstat(repo)
		if statErr == nil {
			if errors.Is(err, ErrGitUnavailable) || isPermissionError(err) {
				return SnapshotResult{}, err
			}
			// Require ownership and non-destructive metadata classification before moving a bare repository.
			if err := m.requireRepoOwner(sessionID); err != nil {
				return SnapshotResult{}, fmt.Errorf("refusing to move unowned repository path: %w", err)
			}
			if errors.Is(err, ErrUnsafeContent) {
				return SnapshotResult{}, err
			}
			if !errors.Is(err, ErrUnsafeGitConfig) && !errors.Is(err, ErrRepositoryCorrupt) {
				return SnapshotResult{}, err
			}
			quarantine, err := m.quarantineDir(sessionID)
			if err != nil {
				return SnapshotResult{}, err
			}
			if err := os.Rename(repo, filepath.Join(quarantine, "repository.git-"+uuid.New())); err != nil {
				return SnapshotResult{}, fmt.Errorf("quarantine marker-owned repository metadata: %w", err)
			}
		} else if !errors.Is(statErr, os.ErrNotExist) {
			return SnapshotResult{}, statErr
		}
		// For a deleted repository, session + thread markers prove this fixed location is managed.
		if _, err := m.initBare(ctx, sessionID, threadID); err != nil {
			return SnapshotResult{}, err
		}
		replacedRepo = true
	}
	if replacedRepo {
		linkMode = rebuildFreshAdmin
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		return SnapshotResult{}, err
	}
	if ctx.Err() != nil {
		return SnapshotResult{}, ctx.Err()
	}

	oldHead, _, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil {
		return SnapshotResult{}, err
	}
	previousHead := oldHead
	if linkMode == rebuildExistingAdmin {
		out, err := m.runGit(ctx, wt, nil, nil, 4096, "--git-dir="+adminDir, "rev-parse", "--verify", "HEAD^{commit}")
		if err == nil {
			previousHead = strings.TrimSpace(string(out))
		}
	}
	commit, err := m.createTreeCommit(ctx, sessionID, wt, files, "", "Rebuild workspace baseline "+uuid.New())
	if err != nil {
		return SnapshotResult{}, err
	}
	if linkMode == rebuildFreshAdmin {
		adminDir, err = m.rebindWorktree(ctx, sessionID, threadID, wt, commit)
		if err != nil {
			return SnapshotResult{}, err
		}
		indexGuard, err := acquireIndexLock(filepath.Join(adminDir, "index"))
		if err != nil {
			return SnapshotResult{}, err
		}
		defer indexGuard.release()
		tempEnv, cleanup, err := m.tempIndexEnv(sessionID)
		if err != nil {
			return SnapshotResult{}, err
		}
		defer cleanup()
		privateIndex := strings.TrimPrefix(tempEnv, "GIT_INDEX_FILE=")
		if _, err := m.runGit(ctx, wt, []string{tempEnv}, nil, 4096,
			"--git-dir="+adminDir, "--work-tree="+wt, "read-tree", commit); err != nil {
			return SnapshotResult{}, fmt.Errorf("prepare rebound index copy: %w", err)
		}
		if err := m.updateRefCAS(ctx, sessionID, branchRef(threadID), commit, oldHead); err != nil {
			return SnapshotResult{}, err
		}
		if err := indexGuard.replaceWith(privateIndex); err != nil {
			return SnapshotResult{}, err
		}
	} else {
		indexGuard, err := acquireIndexLock(filepath.Join(adminDir, "index"))
		if err != nil {
			return SnapshotResult{}, err
		}
		defer indexGuard.release()
		workCopy, changed, err := m.prepareSyncedIndex(ctx, sessionID, adminDir, wt, previousHead, commit)
		if err != nil {
			return SnapshotResult{}, err
		}
		defer func() {
			if workCopy != "" {
				_ = os.Remove(workCopy)
				_ = os.Remove(workCopy + ".lock")
			}
		}()
		if err := m.updateRefCAS(ctx, sessionID, branchRef(threadID), commit, oldHead); err != nil {
			return SnapshotResult{}, err
		}
		if _, err := m.runGit(ctx, wt, nil, nil, 4096,
			"--git-dir="+adminDir, "--work-tree="+wt, "symbolic-ref", "HEAD", branchRef(threadID)); err != nil {
			return SnapshotResult{}, err
		}
		if changed {
			if err := indexGuard.replaceWith(workCopy); err != nil {
				return SnapshotResult{}, err
			}
		}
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

func (m *Manager) rebindWorktree(ctx context.Context, sessionID, threadID, wt, startCommit string) (string, error) {
	threadsDir := filepath.Join(m.sessionDir(sessionID), "threads")
	if err := ensureRealDir(threadsDir, 0o700); err != nil {
		return "", err
	}
	tempDir, err := os.MkdirTemp(threadsDir, ".rebind-")
	if err != nil {
		return "", err
	}
	defer func() { _ = os.Remove(tempDir) }()

	tempBranchName := "rebind/" + uuid.New()
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "add", "--quiet", "--no-checkout", "-b", tempBranchName, tempDir, startCommit)...); err != nil {
		return "", fmt.Errorf("create temporary worktree metadata: %w", err)
	}
	tempGit := filepath.Join(tempDir, ".git")
	oldGit := filepath.Join(wt, ".git")
	if oldInfo, err := os.Lstat(oldGit); err == nil {
		// Re-check immediately before moving: only a regular gitfile is allowed.
		if !oldInfo.Mode().IsRegular() {
			return "", fmt.Errorf("%w: refusing to move non-gitfile .git path", ErrUnsafeContent)
		}
		quarantine, err := m.quarantineDir(sessionID)
		if err != nil {
			return "", err
		}
		if err := os.Rename(oldGit, filepath.Join(quarantine, "worktree.git-"+uuid.New())); err != nil {
			return "", fmt.Errorf("quarantine managed gitfile: %w", err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	if err := os.Rename(tempGit, oldGit); err != nil {
		return "", fmt.Errorf("install rebound worktree link: %w", err)
	}
	if _, err := m.runGit(ctx, wt, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "repair", wt)...); err != nil {
		return "", fmt.Errorf("repair rebound worktree: %w", err)
	}
	adminDir, err := m.managedAdminDir(sessionID, wt, false)
	if err != nil {
		return "", fmt.Errorf("verify newly installed gitfile: %w", err)
	}
	if _, err := m.runGit(ctx, wt, nil, nil, 4096, "--git-dir="+adminDir, "symbolic-ref", "HEAD", branchRef(threadID)); err != nil {
		return "", fmt.Errorf("restore Thread branch HEAD: %w", err)
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096,
		m.bareArgs(sessionID, "update-ref", "-d", "refs/heads/"+tempBranchName)...); err != nil {
		return "", err
	}
	return adminDir, nil
}

func (m *Manager) updateRefCAS(ctx context.Context, sessionID, ref, value, oldValue string) error {
	args := []string{"update-ref", ref, value, oldValue}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, args...)...); err != nil {
		return fmt.Errorf("compare-and-swap workspace ref: %w", err)
	}
	return nil
}
