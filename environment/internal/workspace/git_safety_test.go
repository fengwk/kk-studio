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
	"time"
)

func TestAtomicSnapshotTransactionFailureDoesNotMoveRefsOrIndex(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "base.txt"), "base")
	base := mustSnapshot(t, m, sessionA, threadA, "base").Commit

	// Direct transaction check 1: stale branch expected value aborts create opRef too.
	tree := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", base+"^{tree}")
	candidate, err := m.commitTree(ctx, sessionA, tree, base, "unreferenced candidate")
	if err != nil {
		t.Fatal(err)
	}
	op1 := snapshotRef(threadA, "direct-fail-1")
	if err := m.writeSnapshotRefs(ctx, sessionA, threadA, candidate, strings.Repeat("0", 40), op1, false); err == nil {
		t.Fatal("stale branch update unexpectedly succeeded")
	}
	if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != base {
		t.Fatalf("branch moved on failed transaction: %s", got)
	}
	if _, ok, err := m.optionalRef(ctx, sessionA, op1); err != nil || ok {
		t.Fatalf("opRef survived rolled-back transaction: ok=%v err=%v", ok, err)
	}

	// Direct transaction check 2: create collision rolls back an otherwise valid branch update.
	op2 := snapshotRef(threadA, "direct-fail-2")
	otherCommit, err := m.commitTree(ctx, sessionA, tree, "", "other root commit")
	if err != nil {
		t.Fatal(err)
	}
	gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "update-ref", op2, otherCommit)
	if err := m.writeSnapshotRefs(ctx, sessionA, threadA, candidate, base, op2, false); err == nil {
		t.Fatal("create collision unexpectedly succeeded")
	}
	if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != base {
		t.Fatalf("branch moved despite opRef create failure: %s", got)
	}
	if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", op2); got != otherCommit {
		t.Fatalf("existing opRef changed: %s", got)
	}

	// Public Snapshot with a locked branch ref fails cleanly, leaves index/opRef alone and can retry once.
	writeFile(t, filepath.Join(wt, "work.txt"), "to snapshot")
	gitRaw(t, wt, "add", "base.txt")
	lockPath := filepath.Join(m.repoDir(sessionA), filepath.FromSlash(branchRef(threadA))+".lock")
	writeFile(t, lockPath, "held by test")
	if _, err := m.Snapshot(ctx, sessionA, threadA, "retry-after-lock"); err == nil {
		t.Fatal("Snapshot unexpectedly succeeded with branch lock held")
	}
	opRef := snapshotRef(threadA, "retry-after-lock")
	if _, ok, err := m.optionalRef(ctx, sessionA, opRef); err != nil || ok {
		t.Fatalf("failed Snapshot persisted opRef: ok=%v err=%v", ok, err)
	}
	if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != base {
		t.Fatalf("failed Snapshot moved branch: %s", got)
	}
	if err := os.Remove(lockPath); err != nil {
		t.Fatal(err)
	}
	beforeCountText := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-list", "--count", branchRef(threadA))
	beforeCount, err := strconv.Atoi(beforeCountText)
	if err != nil {
		t.Fatal(err)
	}
	committed := mustSnapshot(t, m, sessionA, threadA, "retry-after-lock")
	replayed := mustSnapshot(t, m, sessionA, threadA, "retry-after-lock")
	if replayed.Commit != committed.Commit || !replayed.ReusedOperation {
		t.Fatalf("retry after lock failure did not replay: %+v, %+v", committed, replayed)
	}
	afterCountText := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-list", "--count", branchRef(threadA))
	afterCount, err := strconv.Atoi(afterCountText)
	if err != nil || afterCount != beforeCount+1 {
		t.Fatalf("branch commit counts = %d -> %d, want one retry commit", beforeCount, afterCount)
	}
}

func TestCaptureReadOnlyIsolatedIndexAndOperationReplay(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	checkout := prepareThread(t, m, sessionA, threadA)
	wt := checkout.Directory
	file := filepath.Join(wt, "a.txt")
	writeFile(t, file, "staged")
	gitRaw(t, wt, "add", "a.txt")
	writeFile(t, file, "live")
	admin, err := m.managedAdminDir(sessionA, wt)
	if err != nil {
		t.Fatal(err)
	}
	index := func() string {
		b, err := os.ReadFile(filepath.Join(admin, "index"))
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	before := index()
	capture := func() SnapshotResult {
		r, err := m.CaptureReadOnly(ctx, sessionA, threadA, "op")
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	first := capture()
	if first.ReusedOperation || string(mustReadMaterial(t, m, sessionA, first.Commit, "a.txt", 0)) != "live" || gitRaw(t, wt, "rev-parse", first.Commit+"^") != checkout.Commit {
		t.Fatal("capture did not pin current tree on its original parent")
	}
	writeFile(t, file, "later")
	replayed := capture()
	if !replayed.ReusedOperation || replayed.Commit != first.Commit || gitRaw(t, wt, "rev-parse", "HEAD") != checkout.Commit || index() != before {
		t.Fatal("capture changed branch, index or replay mapping")
	}
	if b, err := os.ReadFile(file); err != nil || string(b) != "later" {
		t.Fatal("worktree changed")
	}
	if saved := mustSnapshot(t, m, sessionA, threadA, "op"); saved.ReusedOperation || saved.Commit == first.Commit {
		t.Fatal("capture shared checkpoint namespace")
	}
}

func TestSnapshotPreservesUserStagedIndexEntries(t *testing.T) {
	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "staged.txt"), "original")
	writeFile(t, filepath.Join(wt, "clean.txt"), "clean original")
	writeFile(t, filepath.Join(wt, "deleted-from-worktree.txt"), "keep staged add")
	mustSnapshot(t, m, sessionA, threadA, "initial-content")

	writeFile(t, filepath.Join(wt, "staged.txt"), "user staged blob")
	gitRaw(t, wt, "add", "staged.txt")
	stagedOID := gitRaw(t, wt, "rev-parse", ":staged.txt")
	writeFile(t, filepath.Join(wt, "only-staged.txt"), "only in user index")
	gitRaw(t, wt, "add", "only-staged.txt")
	onlyStagedOID := gitRaw(t, wt, "rev-parse", ":only-staged.txt")

	// Worktree differs further from staged state; Snapshot captures worktree but must not overwrite index.
	writeFile(t, filepath.Join(wt, "staged.txt"), "later unstaged edit")
	writeFile(t, filepath.Join(wt, "clean.txt"), "clean committed change")
	if err := os.Remove(filepath.Join(wt, "only-staged.txt")); err != nil {
		t.Fatal(err)
	}

	result := mustSnapshot(t, m, sessionA, threadA, "snapshot-with-user-index")
	if got := gitRaw(t, wt, "rev-parse", ":staged.txt"); got != stagedOID {
		t.Fatalf("staged.txt index entry was overwritten: %s != %s", got, stagedOID)
	}
	if got := gitRaw(t, wt, "show", ":staged.txt"); got != "user staged blob" {
		t.Fatalf("staged blob content lost: %q", got)
	}
	if got := gitRaw(t, wt, "rev-parse", ":only-staged.txt"); got != onlyStagedOID {
		t.Fatalf("staged addition was dropped from real index: %s != %s", got, onlyStagedOID)
	}
	if got := readFile(t, filepath.Join(wt, "staged.txt")); got != "later unstaged edit" {
		t.Fatalf("worktree content modified: %q", got)
	}
	if got := string(mustReadMaterial(t, m, sessionA, result.Commit, "clean.txt", 0)); got != "clean committed change" {
		t.Fatalf("snapshot commit missing clean worktree change: %q", got)
	}
	cachedNames := gitRaw(t, wt, "diff", "--cached", "--name-only", "HEAD")
	if strings.Contains(cachedNames, "clean.txt") {
		t.Fatalf("clean committed file left as staged reversal: %q", cachedNames)
	}
	if !strings.Contains(cachedNames, "staged.txt") {
		t.Fatalf("user staged modification missing from cached diff: %q", cachedNames)
	}
}

func TestForkThreadIdempotentByInitialCommitNotCurrentHead(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wtA := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wtA, "f.txt"), "one")
	c1 := mustSnapshot(t, m, sessionA, threadA, "one").Commit

	forked, err := m.ForkThread(ctx, sessionA, threadB, c1)
	if err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(forked.Directory, "f.txt"), "two")
	advanced := mustSnapshot(t, m, sessionA, threadB, "fork-advanced").Commit
	writeFile(t, filepath.Join(forked.Directory, "local.txt"), "uncommitted user work")

	replayed, err := m.ForkThread(ctx, sessionA, threadB, c1)
	if err != nil || !replayed.Healthy || replayed.Commit != advanced {
		t.Fatalf("idempotent ForkThread replay must keep advanced HEAD: %+v, %v", replayed, err)
	}
	if readFile(t, filepath.Join(forked.Directory, "local.txt")) != "uncommitted user work" {
		t.Fatal("ForkThread replay touched local files")
	}
	// c0 is the session initial commit (parent of c1), distinct from c1.
	initialParent := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", c1+"~1")
	if _, err := m.ForkThread(ctx, sessionA, threadB, initialParent); !errors.Is(err, ErrDirectoryConflict) {
		t.Fatalf("same target with conflicting initial commit error = %v", err)
	}
	if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadB)); got != advanced {
		t.Fatalf("conflicting ForkThread moved branch to %s", got)
	}
}

func TestRebuildRefusesUnmanagedPathsAndNeverRecreatesWorktree(t *testing.T) {
	t.Run("missing worktree directory is not recreated", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "user.txt"), "keep")
		moved := filepath.Join(m.sessionDir(sessionA), "threads", "moved-user-worktree")
		if err := os.Rename(wt, moved); err != nil {
			t.Fatal(err)
		}
		beforeHead := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("RebuildBaseline recreated or accepted missing worktree")
		}
		if _, err := os.Lstat(wt); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("missing worktree path was recreated: %v", err)
		}
		if readFile(t, filepath.Join(moved, "user.txt")) != "keep" {
			t.Fatal("moved user directory content lost")
		}
		if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != beforeHead {
			t.Fatal("missing-worktree refusal modified branch")
		}
	})

	t.Run("user .git directory never moved", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		if err := os.Remove(filepath.Join(wt, ".git")); err != nil {
			t.Fatal(err)
		}
		writeFile(t, filepath.Join(wt, ".git", "config"), "[core]\n\trepositoryformatversion = 0\n")
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("user .git directory was accepted for quarantine")
		}
		info, err := os.Lstat(filepath.Join(wt, ".git"))
		if err != nil || !info.IsDir() {
			t.Fatalf("user .git directory was moved: %v", err)
		}
		if _, err := os.Lstat(m.repoOwnerPath(sessionA)); err != nil {
			t.Fatalf("managed repository was moved before .git refusal: %v", err)
		}
	})

	t.Run("external gitfile pointer rejected even when bare config corrupt", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		external := filepath.Join(t.TempDir(), "external.git")
		gitRaw(t, "", "init", "--bare", "--template=", external)
		pointer := "gitdir: " + filepath.ToSlash(external) + "\n"
		if err := os.WriteFile(filepath.Join(wt, ".git"), []byte(pointer), 0o600); err != nil {
			t.Fatal(err)
		}
		writeFile(t, filepath.Join(m.repoDir(sessionA), "config"), "[core]\n\tbare = true\n\thooksPath = /tmp\n")
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("external .git pointer accepted")
		}
		if got := readFile(t, filepath.Join(wt, ".git")); got != pointer {
			t.Fatalf("external pointer was replaced: %q", got)
		}
		// Repo must not be quarantined before external .git preflight succeeds.
		if data, err := os.ReadFile(filepath.Join(m.repoDir(sessionA), "config")); err != nil || !strings.Contains(string(data), "hooksPath") {
			t.Fatalf("untrusted bare config moved despite external .git refusal: %v", err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "external-pointer"); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("Snapshot external gitfile error = %v", err)
		}
	})

	t.Run("replacement user bare repository without owner marker untouched", func(t *testing.T) {
		m, _ := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		if err := os.RemoveAll(m.repoDir(sessionA)); err != nil {
			t.Fatal(err)
		}
		userBare := m.repoDir(sessionA)
		gitRaw(t, "", "init", "--bare", "--template=", userBare)
		headBefore := readFile(t, filepath.Join(userBare, "HEAD"))
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("unowned bare repository at managed path was used")
		}
		if readFile(t, filepath.Join(userBare, "HEAD")) != headBefore {
			t.Fatal("user bare HEAD modified")
		}
		if out := gitRaw(t, "", "--git-dir="+userBare, "for-each-ref", "--format=%(refname)"); strings.Contains(out, branchRef(threadA)) {
			t.Fatalf("user bare received managed branch ref: %s", out)
		}
	})
}

func TestRebuildDoesNotQuarantineOnMissingGitPermissionOrTimeout(t *testing.T) {
	t.Run("missing Git", func(t *testing.T) {
		m, root := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		missingGit, err := newManagerWithGit(root, filepath.Join(t.TempDir(), "absent-git"))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, missingGit); !errors.Is(err, ErrGitUnavailable) {
			t.Fatalf("missing Git Rebuild error = %v, want ErrGitUnavailable", err)
		}
		if _, err := os.Stat(m.repoOwnerPath(sessionA)); err != nil {
			t.Fatalf("repository moved on missing Git: %v", err)
		}
	})

	t.Run("canceled and timed out contexts", func(t *testing.T) {
		m, root := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		canceled, cancel := context.WithCancel(context.Background())
		cancel()
		if _, err := rebuildWithTicket(canceled, sessionA, threadA, m); !errors.Is(err, context.Canceled) {
			t.Fatalf("canceled Rebuild error = %v", err)
		}

		if runtime.GOOS == "windows" {
			return
		}
		wrapper := filepath.Join(t.TempDir(), "slow-git.sh")
		writeFile(t, wrapper, "#!/bin/sh\nsleep 2\n")
		if err := os.Chmod(wrapper, 0o700); err != nil {
			t.Fatal(err)
		}
		slow, err := newManagerWithGit(root, wrapper)
		if err != nil {
			t.Fatal(err)
		}
		timeoutCtx, timeoutCancel := context.WithTimeout(context.Background(), 60*time.Millisecond)
		defer timeoutCancel()
		start := time.Now()
		_, err = rebuildWithTicket(timeoutCtx, sessionA, threadA, slow)
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("timeout Rebuild error = %v, want DeadlineExceeded", err)
		}
		if time.Since(start) > 1*time.Second {
			t.Fatalf("timeout did not abort promptly: %v", time.Since(start))
		}
		if _, err := os.Stat(m.repoOwnerPath(sessionA)); err != nil {
			t.Fatalf("repository quarantined on timeout: %v", err)
		}
		if _, err := os.Stat(filepath.Join(m.sessionDir(sessionA), "quarantine")); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("quarantine created on timeout: %v", err)
		}
	})

	t.Run("config permission denied", func(t *testing.T) {
		m, _ := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		config := filepath.Join(m.repoDir(sessionA), "config")
		if err := os.Chmod(config, 0o000); err != nil {
			t.Fatal(err)
		}
		defer func() { _ = os.Chmod(config, 0o600) }()
		if _, err := os.ReadFile(config); err == nil {
			t.Skip("process bypasses file permission bits (running as root)")
		}
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, m); err == nil {
			t.Fatal("permission-denied repository rebuild unexpectedly succeeded")
		}
		if _, err := os.Stat(m.repoOwnerPath(sessionA)); err != nil {
			t.Fatalf("repository moved on permission error: %v", err)
		}
	})
}

func TestControlDirectoriesHooksTemplatesAndAlternatesNeverTrusted(t *testing.T) {
	root := filepath.Join(shortTempDir(t), "env-root")
	marker := filepath.Join(t.TempDir(), "executed")
	hookContent := "#!/bin/sh\ntouch \"" + marker + "\"\n"
	for _, dir := range []string{
		filepath.Join(root, ".kk-studio-git-control", "hooks"),
		filepath.Join(root, ".kk-studio-git-control", "templates", "hooks"),
	} {
		writeFile(t, filepath.Join(dir, "pre-commit"), hookContent)
		writeFile(t, filepath.Join(dir, "post-checkout"), hookContent)
		if err := os.Chmod(filepath.Join(dir, "pre-commit"), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(filepath.Join(dir, "post-checkout"), 0o700); err != nil {
			t.Fatal(err)
		}
	}
	m, err := NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	wt := prepareThread(t, m, sessionA, threadA).Directory
	if _, err := os.Stat(filepath.Join(m.repoDir(sessionA), "hooks", "pre-commit")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("malicious template hook copied into repository: %v", err)
	}
	writeFile(t, filepath.Join(wt, "a.txt"), "content")
	mustSnapshot(t, m, sessionA, threadA, "safe-control")
	if _, err := m.ForkThread(context.Background(), sessionA, threadB, m.lastBranchCommit(t, sessionA, threadA)); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(marker); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("pre-populated control directory hook executed")
	}
	if readFile(t, filepath.Join(root, ".kk-studio-git-control", "hooks", "pre-commit")) != hookContent {
		t.Fatal("preexisting control directory content was altered")
	}

	// Object alternates and alternates outside object stores are rejected before Git can borrow objects.
	external := filepath.Join(t.TempDir(), "external-objects.git")
	gitRaw(t, "", "init", "--bare", "--template=", external)
	alternates := filepath.Join(m.repoDir(sessionA), "objects", "info", "alternates")
	writeFile(t, alternates, filepath.Join(external, "objects")+"\n")
	status, err := m.Inspect(context.Background(), sessionA, threadA)
	if err != nil || status.Healthy || status.Reason != "UNSAFE_GIT_CONFIG" {
		t.Fatalf("alternates Inspect = %+v, %v", status, err)
	}
	if _, err := m.Snapshot(context.Background(), sessionA, threadA, "alternates"); !errors.Is(err, ErrUnsafeGitConfig) {
		t.Fatalf("alternates Snapshot error = %v", err)
	}
	if readFile(t, alternates) == "" {
		t.Fatal("alternates file was silently removed")
	}
}

func (m *Manager) lastBranchCommit(t *testing.T, sessionID, threadID int64) string {
	t.Helper()
	return gitRaw(t, "", "--git-dir="+m.repoDir(sessionID), "rev-parse", branchRef(threadID))
}

func TestExternalAlternatesEnvAndMetadataSymlinksRejected(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	prepareThread(t, m, sessionA, threadA)
	externalRepo := filepath.Join(t.TempDir(), "external-work")
	if err := os.MkdirAll(externalRepo, 0o700); err != nil {
		t.Fatal(err)
	}
	gitRaw(t, externalRepo, "init", "--quiet")
	writeFile(t, filepath.Join(externalRepo, "external.txt"), "external object")
	gitRaw(t, externalRepo, "add", "external.txt")
	gitRaw(t, externalRepo, "-c", "user.name=x", "-c", "user.email=x@x", "commit", "-qm", "external")
	externalCommit := gitRaw(t, externalRepo, "rev-parse", "HEAD")
	externalObjects := filepath.Join(externalRepo, ".git", "objects")

	t.Setenv("GIT_ALTERNATE_OBJECT_DIRECTORIES", externalObjects)
	if _, err := m.ForkThread(ctx, sessionA, threadB, externalCommit); !errors.Is(err, ErrCommitUnavailable) {
		t.Fatalf("environment alternates borrowed external object: %v", err)
	}

	// Symlinked pack/object metadata pointing outside the repository must be rejected.
	externalPack := filepath.Join(t.TempDir(), "external.pack")
	writeFile(t, externalPack, "external pack bytes")
	link := filepath.Join(m.repoDir(sessionA), "objects", "pack", "linked.pack")
	if err := os.Symlink(externalPack, link); err != nil {
		t.Fatal(err)
	}
	status, err := m.Inspect(ctx, sessionA, threadA)
	if err != nil || status.Healthy {
		t.Fatalf("symlinked pack metadata reported healthy: %+v, %v", status, err)
	}
	if _, err := m.Snapshot(ctx, sessionA, threadA, "linked-pack"); !errors.Is(err, ErrWorkspaceUnhealthy) {
		t.Fatalf("Snapshot with external pack symlink error = %v", err)
	}
	if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); !errors.Is(err, ErrUnsafeContent) {
		t.Fatalf("Rebuild with external metadata symlink error = %v, want ErrUnsafeContent", err)
	}
	if info, err := os.Lstat(link); err != nil || info.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("external metadata symlink moved or replaced: %v", err)
	}
	if readFile(t, externalPack) != "external pack bytes" {
		t.Fatal("external pack target modified")
	}
}

func TestRebuildDoesNotQuarantineOnOperationalGitFailure(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("shell wrapper test is Unix-specific")
	}
	m, root := testManager(t)
	prepareThread(t, m, sessionA, threadA)
	realGit, err := exec.LookPath("git")
	if err != nil {
		t.Fatal(err)
	}
	wrapper := filepath.Join(t.TempDir(), "failing-git.sh")
	script := "#!/bin/sh\nfor arg in \"$@\"; do\n  if [ \"$arg\" = \"config\" ]; then echo simulated backend failure >&2; exit 42; fi\ndone\nexec \"" + realGit + "\" \"$@\"\n"
	writeFile(t, wrapper, script)
	if err := os.Chmod(wrapper, 0o700); err != nil {
		t.Fatal(err)
	}
	faulty, err := newManagerWithGit(root, wrapper)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, faulty); err == nil {
		t.Fatal("operational config command failure unexpectedly rebuilt repository")
	}
	if _, err := os.Stat(m.repoOwnerPath(sessionA)); err != nil {
		t.Fatalf("repository moved after operational Git failure: %v", err)
	}
	if _, err := os.Stat(filepath.Join(m.sessionDir(sessionA), "quarantine")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("quarantine created after operational Git failure: %v", err)
	}
}

func TestExcludedDirectoriesNestedReposSlashAndSymlinkRules(t *testing.T) {
	for _, rel := range []string{
		".workspace\\notes",
		".kk-studio\\temp\\job\\file",
		"build\\output",
		"dist\\bundle",
		"target\\debug",
		"node_modules\\pkg",
	} {
		if !excludedRelativeDir(rel) {
			t.Errorf("excludedRelativeDir(%q) = false; slash normalization broken", rel)
		}
	}

	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "kept.txt"), "visible")
	for _, dir := range []string{".workspace", ".kk-studio/temp", "build", "dist", "target"} {
		sub := filepath.Join(wt, filepath.FromSlash(dir), "nested-git")
		writeFile(t, filepath.Join(sub, "inside.txt"), "excluded")
		gitRaw(t, sub, "init", "--quiet")
	}
	// A nested repository marked by a .git file rather than directory is also skipped whole.
	writeFile(t, filepath.Join(wt, "worktree-like", ".git"), "gitdir: /nonexistent/metadata\n")
	writeFile(t, filepath.Join(wt, "worktree-like", "inside.txt"), "excluded worktree")

	result, err := m.Snapshot(context.Background(), sessionA, threadA, "exclusions")
	if err != nil {
		t.Fatalf("excluded nested repositories failed snapshot: %v", err)
	}
	mustReadMaterial(t, m, sessionA, result.Commit, "kept.txt", 0)
	for _, forbidden := range []string{"worktree-like/inside.txt", ".workspace/nested-git/inside.txt", "build/nested-git/inside.txt"} {
		if _, err := m.ReadMaterial(context.Background(), sessionA, result.Commit, forbidden, 0); err == nil {
			t.Fatalf("excluded path entered commit: %s", forbidden)
		}
	}

	t.Run("absolute internal and cross-branch symlinks rejected", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "target.txt"), "target")
		// Absolute link pointing inside the same worktree is still rejected by relative-only policy.
		absLink := filepath.Join(wt, "abs-link")
		if err := os.Symlink(filepath.Join(wt, "target.txt"), absLink); err != nil {
			t.Fatal(err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "abs"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("absolute internal symlink error = %v", err)
		}
		if err := os.Remove(absLink); err != nil {
			t.Fatal(err)
		}
		// Relative link escaping this branch's root into a sibling branch is rejected.
		crossLink := filepath.Join(wt, "cross-branch")
		if err := os.Symlink(filepath.Join("..", "9007199254740996", "target.txt"), crossLink); err != nil {
			t.Fatal(err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "cross"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("cross-branch symlink error = %v", err)
		}
	})
}

func TestReadMaterialConfiguredCapCannotBeBypassed(t *testing.T) {
	m, _ := testManager(t, withLimits(1024, 4096, 64))
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "large.txt"), strings.Repeat("x", 100))
	writeFile(t, filepath.Join(wt, "small.txt"), "12345678901234567890")
	commit := mustSnapshot(t, m, sessionA, threadA, "material-cap").Commit

	for _, requested := range []int64{0, 65, 1 << 40, 1<<63 - 1} {
		if _, err := m.ReadMaterial(context.Background(), sessionA, commit, "large.txt", requested); !errors.Is(err, ErrMaterialTooLarge) {
			t.Fatalf("ReadMaterial maxBytes=%d bypassed configured cap: err=%v", requested, err)
		}
	}
	if _, err := m.ReadMaterial(context.Background(), sessionA, commit, "small.txt", 10); !errors.Is(err, ErrMaterialTooLarge) {
		t.Fatalf("caller tighter limit ignored: %v", err)
	}
	if data := mustReadMaterial(t, m, sessionA, commit, "small.txt", 64); len(data) != 20 {
		t.Fatalf("allowed material length = %d", len(data))
	}
}

func TestMergeBaseFindsCommonBaseAndRejectsUnrelatedOrMissing(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wtA := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wtA, "f.txt"), "base")
	base := mustSnapshot(t, m, sessionA, threadA, "base").Commit
	fork, err := m.ForkThread(ctx, sessionA, threadB, base)
	if err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(wtA, "a.txt"), "source")
	source := mustSnapshot(t, m, sessionA, threadA, "source").Commit
	writeFile(t, filepath.Join(fork.Directory, "b.txt"), "target")
	target := mustSnapshot(t, m, sessionA, threadB, "target").Commit

	common, err := m.MergeBase(ctx, sessionA, source, target)
	if err != nil || common != base {
		t.Fatalf("MergeBase(source,target) = %q, %v; want %q", common, err, base)
	}
	if common2, err := m.MergeBase(ctx, sessionA, source, base); err != nil || common2 != base {
		t.Fatalf("MergeBase(source,base) = %q, %v", common2, err)
	}
	if _, err := m.MergeBase(ctx, sessionA, source, strings.Repeat("1", 40)); !errors.Is(err, ErrCommitUnavailable) {
		t.Fatalf("missing commit MergeBase error = %v", err)
	}
	if _, err := m.MergeBase(ctx, -1, source, target); !errors.Is(err, ErrInvalidArgument) {
		t.Fatalf("invalid session MergeBase error = %v", err)
	}
	unrelated, err := m.commitTree(ctx, sessionA, mustTree(t, m, sessionA, base), "", "unrelated root")
	if err != nil {
		t.Fatal(err)
	}
	if common, err := m.MergeBase(ctx, sessionA, source, unrelated); err != nil || common != "" {
		t.Fatalf("unrelated root MergeBase = %q, %v; want empty commit and nil error", common, err)
	}
}

func mustTree(t *testing.T, m *Manager, sessionID int64, commit string) string {
	t.Helper()
	return gitRaw(t, "", "--git-dir="+m.repoDir(sessionID), "rev-parse", commit+"^{tree}")
}
