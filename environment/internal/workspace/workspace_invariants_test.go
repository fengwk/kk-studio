package workspace

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
)

func TestMergeBaseNoCommonVersusOperationalFailure(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("shell git wrapper test is Unix-specific")
	}
	m, root := testManager(t)
	ctx := context.Background()
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "base.txt"), "base")
	base := mustSnapshot(t, m, sessionA, threadA, "base").Commit

	unrelated, err := m.commitTree(ctx, sessionA, mustTree(t, m, sessionA, base), "", "unrelated root")
	if err != nil {
		t.Fatal(err)
	}
	if common, err := m.MergeBase(ctx, sessionA, base, unrelated); err != nil || common != "" {
		t.Fatalf("no-common MergeBase = %q, %v; want \"\", nil", common, err)
	}

	// Exit code 37 is an operational Git failure, never a "no common ancestor" result.
	realGit, err := exec.LookPath("git")
	if err != nil {
		t.Fatal(err)
	}
	wrapper := filepath.Join(t.TempDir(), "merge-base-fail.sh")
	script := "#!/bin/sh\nfor arg in \"$@\"; do\n  if [ \"$arg\" = \"merge-base\" ]; then echo simulated merge-base fault >&2; exit 37; fi\ndone\nexec \"" + realGit + "\" \"$@\"\n"
	writeFile(t, wrapper, script)
	if err := os.Chmod(wrapper, 0o700); err != nil {
		t.Fatal(err)
	}
	faulty, err := newManagerWithGit(root, wrapper)
	if err != nil {
		t.Fatal(err)
	}
	_, err = faulty.MergeBase(ctx, sessionA, base, base)
	var exitErr *exec.ExitError
	if err == nil || errors.Is(err, ErrCommitUnavailable) || !errors.As(err, &exitErr) || exitErr.ExitCode() != 37 {
		t.Fatalf("operational merge-base error was not propagated faithfully: %v", err)
	}
}

func TestIndexLockBlocksGitAddAndPreoccupiedSnapshot(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "base.txt"), "one")
	mustSnapshot(t, m, sessionA, threadA, "one")

	adminDir, err := m.managedAdminDir(sessionA, wt)
	if err != nil {
		t.Fatal(err)
	}
	indexPath := filepath.Join(adminDir, "index")
	lockPath := indexPath + ".lock"
	writeFile(t, filepath.Join(wt, "extra.txt"), "extra")

	guard, err := acquireIndexLock(indexPath)
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command("git", "-C", wt, "add", "extra.txt")
	cmd.Env = cleanGitEnv(nil)
	output, gitErr := cmd.CombinedOutput()
	if gitErr == nil || !strings.Contains(string(output), "index.lock") {
		t.Fatalf("git add was not blocked by standard index.lock: err=%v output=%s", gitErr, output)
	}
	if _, err := os.Stat(lockPath); err != nil {
		t.Fatalf("Git removed our held index.lock: %v", err)
	}
	guard.release()
	if _, err := os.Stat(lockPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("release left own lock behind: %v", err)
	}
	guard.release() // Idempotent, never removes a later user's lock.
	gitRaw(t, wt, "add", "extra.txt")

	// A pre-existing lock must abort Snapshot before refs change and must never be deleted.
	branchBefore := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
	indexBefore := readFile(t, indexPath)
	writeFile(t, lockPath, "foreign lock sentinel")
	writeFile(t, filepath.Join(wt, "base.txt"), "two")
	if _, err := m.Snapshot(ctx, sessionA, threadA, "index-lock-busy"); err == nil {
		t.Fatal("Snapshot succeeded while index.lock was held by another process")
	}
	if got := readFile(t, lockPath); got != "foreign lock sentinel" {
		t.Fatalf("foreign lock was modified: %q", got)
	}
	if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != branchBefore {
		t.Fatalf("index lock contention moved branch ref: %s != %s", got, branchBefore)
	}
	if _, ok, err := m.optionalRef(ctx, sessionA, snapshotRef(threadA, "index-lock-busy")); err != nil || ok {
		t.Fatalf("index lock contention persisted opRef: ok=%v err=%v", ok, err)
	}
	if got := readFile(t, indexPath); got != indexBefore {
		t.Fatal("index lock contention modified real index")
	}

	if err := os.Remove(lockPath); err != nil {
		t.Fatal(err)
	}
	result := mustSnapshot(t, m, sessionA, threadA, "index-lock-busy")
	if result.Commit == branchBefore {
		t.Fatal("Snapshot after lock release did not capture changed tree")
	}
	gitRaw(t, wt, "ls-files", "--stage")
}

func TestIndexSymlinkNeverFollowedOrReplaced(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	initial := prepareThread(t, m, sessionA, threadA).Commit
	wt := m.threadDir(sessionA, threadA)
	writeFile(t, filepath.Join(wt, "a.txt"), "content")
	committed := mustSnapshot(t, m, sessionA, threadA, "content").Commit
	adminDir, err := m.managedAdminDir(sessionA, wt)
	if err != nil {
		t.Fatal(err)
	}
	indexPath := filepath.Join(adminDir, "index")
	backup := filepath.Join(adminDir, "index.test-backup")
	if err := os.Rename(indexPath, backup); err != nil {
		t.Fatal(err)
	}
	external := filepath.Join(t.TempDir(), "external-index")
	writeFile(t, external, "outside-index-bytes")
	if err := os.Symlink(external, indexPath); err != nil {
		t.Fatal(err)
	}

	guard, err := acquireIndexLock(indexPath)
	if err != nil {
		t.Fatal(err)
	}
	_, _, prepErr := m.prepareSyncedIndex(ctx, sessionA, adminDir, wt, initial, committed)
	guard.release()
	if !errors.Is(prepErr, ErrUnsafeContent) {
		t.Fatalf("prepareSyncedIndex symlink error = %v, want ErrUnsafeContent", prepErr)
	}
	if info, err := os.Lstat(indexPath); err != nil || info.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("index symlink was replaced: %v", err)
	}
	if readFile(t, external) != "outside-index-bytes" {
		t.Fatal("external symlink target was modified")
	}
	if _, err := os.Stat(guard.lockPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("guard left its own lock after failure: %v", err)
	}

	// Public Snapshot also refuses before touching refs or the symlink.
	branchBefore := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
	if _, err := m.Snapshot(ctx, sessionA, threadA, "snapshot-symlink-index"); err == nil {
		t.Fatal("Snapshot accepted symlinked index")
	}
	if gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)) != branchBefore {
		t.Fatal("symlink-index rejection moved branch")
	}
}

func TestIndexLockSymlinkNeverFollowedOrRemoved(t *testing.T) {
	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory
	adminDir, err := m.managedAdminDir(sessionA, wt)
	if err != nil {
		t.Fatal(err)
	}
	external := filepath.Join(t.TempDir(), "lock-symlink-target")
	writeFile(t, external, "external lock bytes")
	lockPath := filepath.Join(adminDir, "index.lock")
	if err := os.Symlink(external, lockPath); err != nil {
		t.Fatal(err)
	}
	guard, err := acquireIndexLock(filepath.Join(adminDir, "index"))
	if err == nil {
		guard.release()
		t.Fatal("acquireIndexLock followed an existing lock symlink")
	}
	if info, statErr := os.Lstat(lockPath); statErr != nil || info.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("lock symlink was removed or replaced: %v", statErr)
	}
	if readFile(t, external) != "external lock bytes" {
		t.Fatal("lock symlink target was modified")
	}
}

func TestSnapshotPreservesUnmergedConflictEntriesUnderLock(t *testing.T) {
	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "conflict.txt"), "base conflict content")
	writeFile(t, filepath.Join(wt, "clean.txt"), "clean before")
	mustSnapshot(t, m, sessionA, threadA, "before-conflict")

	var record strings.Builder
	for stage, content := range []string{"stage one", "stage two", "stage three"} {
		blobFile := filepath.Join(t.TempDir(), "blob")
		writeFile(t, blobFile, content)
		oid := gitRaw(t, wt, "hash-object", "-w", blobFile)
		record.WriteString("100644 " + oid + " " + strconv.Itoa(stage+1) + "\tconflict.txt\x00")
	}
	cmd := exec.Command("git", "-C", wt, "update-index", "-z", "--index-info")
	cmd.Env = cleanGitEnv(nil)
	cmd.Stdin = strings.NewReader(record.String())
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("install unmerged index fixture: %v: %s", err, out)
	}
	before := gitRaw(t, wt, "ls-files", "--stage")
	if !strings.Contains(before, "\tconflict.txt") {
		t.Fatalf("conflict fixture missing: %s", before)
	}
	writeFile(t, filepath.Join(wt, "conflict.txt"), "resolved in worktree snapshot")
	writeFile(t, filepath.Join(wt, "clean.txt"), "clean changed")
	result := mustSnapshot(t, m, sessionA, threadA, "snapshot-conflict-index")
	if got := string(mustReadMaterial(t, m, sessionA, result.Commit, "conflict.txt", 0)); got != "resolved in worktree snapshot" {
		t.Fatalf("snapshot commit did not capture worktree content: %q", got)
	}
	after := gitRaw(t, wt, "ls-files", "--stage")
	for _, line := range strings.Split(before, "\n") {
		if strings.Contains(line, "\tconflict.txt") && !strings.Contains(after, line) {
			t.Fatalf("unmerged stage entry was overwritten by snapshot sync: missing %q in %s", line, after)
		}
	}
}

func TestOwnershipMarkersCheckedByCheckBareAndVerifyWorktree(t *testing.T) {
	t.Run("missing repo marker rejects otherwise identical healthy bare", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "keep.txt"), "keep")
		before := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
		// Equivalent to a user-replaced bare repository that lacks our control marker.
		if err := os.Remove(m.repoOwnerPath(sessionA)); err != nil {
			t.Fatal(err)
		}
		status, err := m.Inspect(context.Background(), sessionA, threadA)
		if err != nil || status.Healthy {
			t.Fatalf("unowned bare repo Inspect = %+v, %v", status, err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "unowned-bare"); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("unowned bare Snapshot error = %v", err)
		}
		if _, err := m.ForkThread(context.Background(), sessionA, threadB, before); err == nil {
			t.Fatal("ForkThread operated on unowned bare repo")
		}
		if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != before {
			t.Fatal("unowned bare branch was modified")
		}
	})

	t.Run("wrong scope marker is rejected", func(t *testing.T) {
		m, _ := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		sessionMarker := readFile(t, m.sessionOwnerPath(sessionA))
		writeFile(t, m.repoOwnerPath(sessionA), sessionMarker)
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "scope-confusion"); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("session marker accepted as repository marker: %v", err)
		}
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("Rebuild accepted wrong-scope repository marker")
		}
	})

	t.Run("noncanonical session ID never owns an existing baseline", func(t *testing.T) {
		m, _ := testManager(t)
		initial := prepareThread(t, m, sessionA, threadA)
		path := m.repoOwnerPath(sessionA)
		marker := readFile(t, path)
		canonical := `"sessionId":"9007199254740993"`
		if !strings.Contains(marker, canonical) {
			t.Fatalf("missing canonical session ID in %s", marker)
		}
		for _, alias := range []string{`"sessionId":9007199254740993`, `"sessionId":"09007199254740993"`, `"sessionId":"11111111-1111-4111-8111-111111111111"`, `"sessionId":"1",` + canonical} {
			writeFile(t, path, strings.Replace(marker, canonical, alias, 1))
			if _, err := m.Snapshot(t.Context(), sessionA, threadA, "bad-owner"); !errors.Is(err, ErrWorkspaceUnhealthy) {
				t.Fatalf("Snapshot with alias %s = %v", alias, err)
			}
			if head := m.lastBranchCommit(t, sessionA, threadA); head != initial.Commit {
				t.Fatalf("invalid ownership changed baseline to %s", head)
			}
		}
	})

	t.Run("missing thread marker rejects verifyWorktree and rebuild", func(t *testing.T) {
		m, _ := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		before := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
		if err := os.Remove(m.threadOwnerPath(sessionA, threadA)); err != nil {
			t.Fatal(err)
		}
		status, err := m.Inspect(context.Background(), sessionA, threadA)
		if err != nil || status.Healthy || status.Reason != "WORKTREE_OWNERSHIP_UNVERIFIED" {
			t.Fatalf("missing thread marker Inspect = %+v, %v", status, err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "unowned-worktree"); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("missing thread marker Snapshot error = %v", err)
		}
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("Rebuild without thread marker succeeded")
		}
		if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != before {
			t.Fatal("missing thread marker path modified branch")
		}
	})

	t.Run("all creation paths write markers and initialize cleanly", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		prepareThread(t, m, sessionA, threadA)
		if err := m.requireSessionOwner(sessionA); err != nil {
			t.Fatal(err)
		}
		if err := m.requireRepoOwner(sessionA); err != nil {
			t.Fatal(err)
		}
		owner, err := m.readThreadOwner(sessionA, threadA)
		if err != nil || owner.InitialCommit == "" {
			t.Fatalf("initial thread owner marker = %+v, %v", owner, err)
		}
		if _, err := m.ForkThread(ctx, sessionA, threadB, owner.InitialCommit); err != nil {
			t.Fatalf("ForkThread failed marker checks on newly initialized repo: %v", err)
		}
		if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); err == nil {
			t.Fatal("healthy workspace rebuild must be refused")
		}
		if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != owner.InitialCommit {
			t.Fatalf("healthy rebuild refusal moved branch from initial commit %s to %s", owner.InitialCommit, got)
		}
	})
}
