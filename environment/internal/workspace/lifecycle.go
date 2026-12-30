package workspace

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func (m *Manager) Inspect(ctx context.Context, sessionID, threadID int64) (Status, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return Status{}, err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	return m.inspectUnlocked(ctx, sessionID, threadID), nil
}

func (m *Manager) inspectUnlocked(ctx context.Context, sessionID, threadID int64) Status {
	status := Status{
		SessionID: sessionID,
		ThreadID:  threadID,
		Directory: m.threadDir(sessionID, threadID),
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		status.Reason = m.bareFailureReason(ctx, sessionID, threadID, err)
		return status
	}
	if err := m.requireIndexComplete(ctx, sessionID, threadID); err != nil {
		status.Reason = "REPOSITORY_UNAVAILABLE"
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
func (m *Manager) bareFailureReason(ctx context.Context, sessionID, threadID int64, checkErr error) string {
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

func (m *Manager) Prepare(ctx context.Context, sessionID, threadID int64) (Status, error) {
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

func (m *Manager) ForkThread(ctx context.Context, sessionID, targetThreadID int64, commit string) (Status, error) {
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
	marker := threadOwnerMarker(sessionID, targetThreadID, resolved)
	// Pin the exclusively created file across Git add, even if the path is replaced.
	file, err := createNewJSON(ownerPath, marker)
	if err != nil {
		return Status{}, err
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "add", "--quiet", "-b", branchName(targetThreadID), wt, resolved)...); err != nil {
		addErr := fmt.Errorf("add Thread worktree at historical commit: %w", err)
		original, statErr := file.Stat()
		closeErr := file.Close()
		if statErr != nil {
			return Status{}, errors.Join(addErr, statErr, closeErr)
		}
		cleanupErr := m.removeUnusedMarker(ctx, sessionID, targetThreadID, original, marker)
		return Status{}, errors.Join(addErr, cleanupErr, closeErr)
	}
	if err := file.Close(); err != nil {
		return Status{}, err
	}
	status := m.inspectUnlocked(ctx, sessionID, targetThreadID)
	if !status.Healthy || status.Commit != resolved {
		return status, fmt.Errorf("%w: created worktree did not start at requested commit", ErrWorkspaceUnhealthy)
	}
	return status, nil
}

// Keep the marker for partial creations; never adopt or remove their files.
func (m *Manager) removeUnusedMarker(ctx context.Context, sessionID, threadID int64, original os.FileInfo, marker ownershipMarker) error {
	wt := m.threadDir(sessionID, threadID)
	if _, err := os.Lstat(wt); !errors.Is(err, os.ErrNotExist) {
		return err
	}
	cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	if _, exists, err := m.optionalRef(cleanupCtx, sessionID, branchRef(threadID)); err != nil || exists {
		return err
	}
	if admin, err := m.findUnlinkedAdmin(sessionID, threadID, filepath.Join(wt, ".git")); err != nil || admin != "" {
		return err
	}
	owner, err := m.readThreadOwner(sessionID, threadID)
	if err != nil || owner != marker {
		return err
	}
	path := m.threadOwnerPath(sessionID, threadID)
	current, err := os.Lstat(path)
	if err != nil || !os.SameFile(original, current) {
		return err
	}
	return os.Remove(path)
}

// maxRebuildTickets bounds process-local pending rebuild tickets, including tickets armed for
// canonical but non-existent targets; replacing a target's ticket never grows the map.
const maxRebuildTickets = 1024

type rebuildTicket struct {
	id      string
	expires time.Time
}

func rebuildTicketKey(sessionID, threadID int64) [2]int64 {
	return [2]int64{sessionID, threadID}
}

// ArmRebuild issues a fresh random one-shot rebuild ticket for (sessionID, threadID) inside the
// Manager session lock. A newer ticket replaces any unconsumed ticket for the same target.
// Tickets live only in this Manager's memory and are never persisted.
func (m *Manager) ArmRebuild(sessionID, threadID int64) (string, error) {
	if err := validateIDs(sessionID, threadID); err != nil {
		return "", err
	}
	unlock := m.lockSession(sessionID)
	defer unlock()
	m.ticketMu.Lock()
	defer m.ticketMu.Unlock()
	if m.rebuildTickets == nil {
		m.rebuildTickets = make(map[[2]int64]rebuildTicket)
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
func (m *Manager) FenceRebuild(sessionID, threadID int64) error {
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
func (m *Manager) RebuildBaseline(ctx context.Context, sessionID, threadID int64, ticket string) (SnapshotResult, error) {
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

	gitPath := filepath.Join(wt, ".git")
	oldGit, gitErr := readRegularFile(gitPath, 4096)
	hasGitfile := gitErr == nil
	adminDir := ""
	if hasGitfile {
		adminDir, err = m.managedAdminDir(sessionID, wt)
		if errors.Is(err, os.ErrNotExist) {
			adminDir = ""
		} else if err != nil {
			return SnapshotResult{}, fmt.Errorf("refusing unmanaged or external .git metadata: %w", err)
		}
	} else if !errors.Is(gitErr, os.ErrNotExist) {
		return SnapshotResult{}, gitErr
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
			backup := "repo.git-" + uuid.New()
			if err := os.Rename(repo, filepath.Join(quarantine, backup)); err != nil {
				return SnapshotResult{}, fmt.Errorf("quarantine marker-owned repository metadata: %w", err)
			}
			slog.Warn("Workspace repository quarantined before baseline rebuild", "sessionId", strconv.FormatInt(sessionID, 10), "backup", backup)
		} else if !errors.Is(statErr, os.ErrNotExist) {
			return SnapshotResult{}, statErr
		}
		// For a deleted repository, session + thread markers prove this fixed location is managed.
		if err := m.initBareRepository(ctx, sessionID, threadID); err != nil {
			return SnapshotResult{}, err
		}
		replacedRepo = true
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		return SnapshotResult{}, err
	}
	if replacedRepo {
		// An index belongs to its original object store. Never import it out of quarantine.
		adminDir = ""
	} else if !hasGitfile {
		adminDir, err = m.findUnlinkedAdmin(sessionID, threadID, gitPath)
		if err != nil {
			return SnapshotResult{}, err
		}
	}

	oldHead, _, err := m.optionalRef(ctx, sessionID, branchRef(threadID))
	if err != nil {
		return SnapshotResult{}, err
	}
	commit, err := m.createTreeCommit(ctx, sessionID, wt, files, "", "Rebuild workspace baseline "+uuid.New())
	if err != nil {
		return SnapshotResult{}, err
	}
	if adminDir == "" {
		if err := m.rebindWorktree(ctx, sessionID, threadID, wt, commit, oldHead, oldGit); err != nil {
			return SnapshotResult{}, err
		}
		slog.Warn("Workspace baseline rebuilt from current files; original index unavailable", "sessionId", strconv.FormatInt(sessionID, 10), "threadId", strconv.FormatInt(threadID, 10), "reason", inspected.Reason)
	} else {
		indexPath := filepath.Join(adminDir, "index")
		guard, err := acquireIndexLock(indexPath)
		if err != nil {
			return SnapshotResult{}, err
		}
		defer guard.release()
		args := []string{"--git-dir=" + adminDir, "--work-tree=" + wt}
		info, err := os.Lstat(indexPath)
		missingIndex := errors.Is(err, os.ErrNotExist)
		var preparedIndex string
		switch {
		case missingIndex:
			env, cleanup, err := m.tempIndexEnv(sessionID)
			if err != nil {
				return SnapshotResult{}, err
			}
			defer cleanup()
			if _, err := m.runGit(ctx, wt, []string{env}, nil, 4096, append(args, "read-tree", commit)...); err != nil {
				return SnapshotResult{}, err
			}
			preparedIndex = strings.TrimPrefix(env, "GIT_INDEX_FILE=")
		case err != nil:
			return SnapshotResult{}, err
		case !info.Mode().IsRegular():
			return SnapshotResult{}, fmt.Errorf("%w: worktree index is not a regular file", ErrUnsafeContent)
		default:
			// The old HEAD may be gone, so no index entry can be assumed clean. Keep the index verbatim.
			// Parse the index without enumerating its entries in the captured output.
			if _, err := m.runGit(ctx, wt, []string{"GIT_LITERAL_PATHSPECS=0"}, nil, 4096,
				append(args, "ls-files", "--stage", "--", ":(exclude)*")...); err != nil {
				return SnapshotResult{}, fmt.Errorf("original index could not be validated; left in place: %w", err)
			}
		}
		if err := m.updateRefCAS(ctx, sessionID, threadID, commit, oldHead); err != nil {
			return SnapshotResult{}, err
		}
		if missingIndex {
			if err := guard.installMissing(preparedIndex); err != nil {
				return SnapshotResult{}, errors.Join(err, m.rollbackRefs(ctx, sessionID, threadID, commit, oldHead, ""))
			}
		}
		if !hasGitfile {
			if err := installGitfile(gitPath, adminDir); err != nil {
				if missingIndex {
					if current, statErr := os.Lstat(indexPath); statErr == nil && os.SameFile(current, guard.info) {
						err = errors.Join(err, os.Remove(indexPath))
					}
				}
				return SnapshotResult{}, errors.Join(err, m.rollbackRefs(ctx, sessionID, threadID, commit, oldHead, ""))
			}
		}
		if missingIndex {
			slog.Warn("Workspace baseline rebuilt from current files; original index missing", "sessionId", strconv.FormatInt(sessionID, 10), "threadId", strconv.FormatInt(threadID, 10))
		}
	}
	return SnapshotResult{Commit: commit}, nil
}

func (m *Manager) quarantineDir(sessionID int64) (string, error) {
	dir := filepath.Join(m.sessionDir(sessionID), "quarantine")
	if err := ensureRealDir(dir, 0o700); err != nil {
		return "", err
	}
	return dir, nil
}

// findUnlinkedAdmin is called only after checkBare. Without a gitfile, require
// both a unique backlink and the exact Thread HEAD before touching an old index.
func (m *Manager) findUnlinkedAdmin(sessionID, threadID int64, gitPath string) (string, error) {
	repo := m.repoDir(sessionID)
	root := filepath.Join(repo, "worktrees")
	entries, err := os.ReadDir(root)
	if errors.Is(err, os.ErrNotExist) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	var found string
	for _, entry := range entries {
		dir := filepath.Join(root, entry.Name())
		back, err := readRegularFile(filepath.Join(dir, "gitdir"), 4096)
		if err != nil {
			return "", fmt.Errorf("cannot establish ownership of unlinked worktree metadata: %w", err)
		}
		head, err := readRegularFile(filepath.Join(dir, "HEAD"), 4096)
		if err != nil {
			return "", classifyAdminReadError("HEAD", err)
		}
		pathMatches := filepath.Clean(filepath.FromSlash(strings.TrimSpace(string(back)))) == gitPath
		branchMatches := strings.TrimSpace(string(head)) == "ref: "+branchRef(threadID)
		if !pathMatches && !branchMatches {
			continue
		}
		if found != "" || !pathMatches || !branchMatches {
			return "", fmt.Errorf("%w: conflicting unlinked worktree registration", ErrUnsafeContent)
		}
		if err := validateAdminBacklink(repo, dir, gitPath); err != nil {
			return "", err
		}
		found = dir
	}
	return found, nil
}

func installGitfile(path, adminDir string) error {
	file, err := os.CreateTemp(filepath.Dir(path), ".git-rebuild-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	_, writeErr := fmt.Fprintln(file, "gitdir:", filepath.ToSlash(adminDir))
	if err := errors.Join(writeErr, file.Close()); err != nil {
		return err
	}
	// Publish without replacing a path created by another writer.
	return os.Link(file.Name(), path)
}

func (m *Manager) rebindWorktree(ctx context.Context, sessionID, threadID int64, wt, commit, oldHead string, oldGit []byte) error {
	// Stage a detached registration without checking files out. Do not use
	// worktree repair: it may also rewrite neighboring worktree links.
	tempDir, err := os.MkdirTemp(filepath.Dir(wt), ".rebind-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(tempDir)
	if _, err := m.runGit(ctx, m.root, nil, nil, 1<<20,
		m.bareArgs(sessionID, "worktree", "add", "--quiet", "--no-checkout", "--detach", tempDir, commit)...); err != nil {
		return fmt.Errorf("create temporary worktree metadata: %w", err)
	}
	adminDir, err := m.managedAdminDir(sessionID, tempDir)
	if err != nil {
		return err
	}
	published := false
	defer func() {
		if !published {
			_ = os.RemoveAll(adminDir)
		}
	}()
	if _, err := m.runGit(ctx, tempDir, nil, nil, 4096,
		"--git-dir="+adminDir, "--work-tree="+tempDir, "read-tree", commit); err != nil {
		return fmt.Errorf("prepare rebound index: %w", err)
	}
	if _, err := m.runGit(ctx, tempDir, nil, nil, 4096,
		"--git-dir="+adminDir, "symbolic-ref", "HEAD", branchRef(threadID)); err != nil {
		return err
	}
	gitPath := filepath.Join(wt, ".git")
	if err := os.WriteFile(filepath.Join(adminDir, "gitdir"), []byte(filepath.ToSlash(gitPath)+"\n"), 0o600); err != nil {
		return err
	}
	if oldGit != nil {
		current, err := readRegularFile(gitPath, 4096)
		if err != nil || !bytes.Equal(current, oldGit) {
			return fmt.Errorf("%w: gitfile changed during rebuild", ErrUnsafeContent)
		}
		quarantine, err := m.quarantineDir(sessionID)
		if err != nil {
			return err
		}
		if err := os.WriteFile(filepath.Join(quarantine, "worktree.git-"+uuid.New()), oldGit, 0o600); err != nil {
			return fmt.Errorf("preserve old managed gitfile: %w", err)
		}
	}
	if err := m.updateRefCAS(ctx, sessionID, threadID, commit, oldHead); err != nil {
		return err
	}
	if oldGit == nil {
		err = installGitfile(gitPath, adminDir)
	} else {
		current, readErr := readRegularFile(gitPath, 4096)
		if readErr != nil || !bytes.Equal(current, oldGit) {
			err = fmt.Errorf("%w: gitfile changed during rebuild", ErrUnsafeContent)
		} else {
			err = os.Rename(filepath.Join(tempDir, ".git"), gitPath)
		}
	}
	if err != nil {
		return errors.Join(fmt.Errorf("install rebound worktree link: %w", err), m.rollbackRefs(ctx, sessionID, threadID, commit, oldHead, ""))
	}
	published = true
	return nil
}

// Undo only the exact publication, including the operation mapping when present.
func (m *Manager) rollbackRefs(ctx context.Context, sessionID, threadID int64, commit, oldHead, opRef string) error {
	cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	branch := branchRef(threadID)
	input := "delete " + branch + " " + commit + "\n"
	if oldHead != "" {
		input = "update " + branch + " " + oldHead + " " + commit + "\n"
	}
	if opRef != "" {
		input += "delete " + opRef + " " + commit + "\n"
		input += "delete " + pendingIndexRef(threadID) + " " + commit + "\n"
	}
	if _, err := m.runGit(cleanupCtx, m.root, nil, strings.NewReader(input), 4096, m.bareArgs(sessionID, "update-ref", "--no-deref", "--stdin")...); err != nil {
		return fmt.Errorf("%w: workspace ref rollback failed for %s; recovery required: %w", ErrWorkspaceUnhealthy, commit, err)
	}
	return nil
}

func (m *Manager) updateRefCAS(ctx context.Context, sessionID, threadID int64, value, oldValue string) error {
	ref := branchRef(threadID)
	_, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, "update-ref", ref, value, oldValue)...)
	if err == nil {
		return nil
	}
	// The command may have committed before cancellation or a lost acknowledgement.
	casErr := fmt.Errorf("compare-and-swap workspace ref: %w", err)
	checkCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	current, _, readErr := m.optionalRef(checkCtx, sessionID, ref)
	if readErr != nil || (current != value && current != oldValue) {
		return errors.Join(casErr, readErr, fmt.Errorf("%w: rebuild ref outcome uncertain for %s; recovery required", ErrWorkspaceUnhealthy, value))
	}
	if current == value {
		return errors.Join(casErr, m.rollbackRefs(ctx, sessionID, threadID, value, oldValue, ""))
	}
	return casErr
}
