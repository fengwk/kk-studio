package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
)

// DeleteManaged accepts only IDs in this card's persistent root. A missing session or
// fully absent branch is a replay; partial or ambiguous ownership requires review.
func (m *Manager) DeleteManaged(ctx context.Context, sessionID, threadID int64, lastSession bool) error {
	if err := validateIDs(sessionID, threadID); err != nil {
		return err
	}
	defer m.lockSession(sessionID)()
	session := m.sessionDir(sessionID)
	wt := m.threadDir(sessionID, threadID)
	marker := m.threadOwnerPath(sessionID, threadID)
	repo := m.repoDir(sessionID)
	for _, dir := range []string{m.root, session} {
		resolved, err := filepath.EvalSymlinks(dir)
		if errors.Is(err, os.ErrNotExist) {
			if _, err := os.Lstat(dir); errors.Is(err, os.ErrNotExist) {
				return nil
			}
		}
		if err != nil || resolved != dir {
			return ErrUnsafeContent
		}
	}
	sessionInfo, err := os.Lstat(session)
	if err != nil || !sessionInfo.IsDir() {
		return ErrUnsafeContent
	}
	if err := m.checkBare(ctx, sessionID); err != nil {
		return err
	}
	registered, err := m.findUnlinkedAdmin(sessionID, threadID, filepath.Join(wt, ".git"))
	if err != nil {
		return err
	}
	if _, err := os.Lstat(wt); errors.Is(err, os.ErrNotExist) && !lastSession && registered == "" {
		_, markerErr := os.Lstat(marker)
		_, exists, refErr := m.optionalRef(ctx, sessionID, branchRef(threadID))
		if errors.Is(markerErr, os.ErrNotExist) && refErr == nil && !exists {
			return nil
		}
		return ErrUnsafeContent
	}
	if _, err := m.readThreadOwner(sessionID, threadID); err != nil {
		return err
	}
	if err := m.rejectMetadataSymlinks(wt); err != nil {
		return err
	}
	if err := m.rejectMetadataSymlinks(repo); err != nil {
		return err
	}
	if err := m.requireIndexComplete(ctx, sessionID, threadID); err != nil {
		return err
	}
	head, reason := m.verifyWorktree(ctx, sessionID, threadID)
	if reason != "" {
		return ErrUnsafeContent
	}
	admin, err := m.managedAdminDir(sessionID, wt)
	if err != nil || admin != registered {
		return ErrUnsafeContent
	}
	if _, err := os.Lstat(filepath.Join(admin, "locked")); !errors.Is(err, os.ErrNotExist) {
		return ErrUnsafeContent
	}
	if lastSession {
		if err := onlyEntries(filepath.Dir(wt), wt, marker); err != nil {
			return err
		}
		if err := onlyEntries(filepath.Dir(admin), admin); err != nil {
			return err
		}
		refs, err := m.runGit(ctx, m.root, nil, nil, 1<<20, m.bareArgs(sessionID, "for-each-ref", "--format=%(refname)")...)
		if err != nil {
			return err
		}
		for ref := range strings.Lines(string(refs)) {
			ref = strings.TrimSpace(ref)
			if ref != branchRef(threadID) && !strings.HasPrefix(ref, "refs/kk-studio/snapshots/") {
				return ErrUnsafeContent
			}
		}
	}
	if m.GuardDeletion == nil {
		return ErrUnsafeContent
	}
	release, safe := m.GuardDeletion()
	if !safe {
		return ErrUnsafeContent
	}
	defer release()
	dirty, err := m.runGit(ctx, wt, nil, nil, 4096, "--no-optional-locks", "status", "--porcelain=v1", "--ignored", "--untracked-files=all")
	if err != nil || len(dirty) != 0 {
		return ErrUnsafeContent
	}
	for _, lock := range []string{filepath.Join(admin, "index.lock"), filepath.Join(repo, branchRef(threadID)+".lock"), filepath.Join(repo, "packed-refs.lock")} {
		if _, err := os.Lstat(lock); !errors.Is(err, os.ErrNotExist) {
			return ErrUnsafeContent
		}
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	m.ticketMu.Lock()
	delete(m.rebuildTickets, rebuildTicketKey(sessionID, threadID))
	m.ticketMu.Unlock()
	if lastSession {
		root, err := os.OpenRoot(m.root)
		if err != nil {
			return err
		}
		defer root.Close()
		name := filepath.Base(session)
		current, err := root.Lstat(name)
		if err != nil || !os.SameFile(sessionInfo, current) {
			return ErrUnsafeContent
		}
		if err := onlyEntries(session, m.sessionOwnerPath(sessionID), repo, filepath.Dir(wt)); err != nil {
			return err
		}
		return root.RemoveAll(name)
	}
	// No --force: Git rechecks cleanliness and removes only this worktree's admin data.
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, "worktree", "remove", "--", wt)...); err != nil {
		return err
	}
	if _, err := m.runGit(ctx, m.root, nil, nil, 4096, m.bareArgs(sessionID, "update-ref", "--no-deref", "-d", branchRef(threadID), head)...); err != nil {
		return err
	}
	return os.Remove(marker)
}

func onlyEntries(dir string, allowed ...string) error {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if !slices.Contains(allowed, filepath.Join(dir, entry.Name())) {
			return ErrUnsafeContent
		}
	}
	return nil
}
