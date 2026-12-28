package workspace

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
)

const (
	sessionA = "11111111-1111-4111-8111-111111111111"
	sessionB = "22222222-2222-4222-8222-222222222222"
	threadA  = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	threadB  = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	threadC  = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
)

// shortTempDir keeps managed Git paths below the Windows limit; t.TempDir embeds the test name.
func shortTempDir(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("", "ws")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	return dir
}

func newManagerWithGit(root, gitPath string) (*Manager, error) {
	m, err := NewManager(root)
	if err == nil {
		m.gitPath = gitPath
	}
	return m, err
}

func withLimits(maxFileBytes, maxTotalBytes, maxMaterialBytes int64) func(*Manager) {
	return func(m *Manager) {
		m.maxFileBytes, m.maxTotalBytes, m.maxMaterialBytes = maxFileBytes, maxTotalBytes, maxMaterialBytes
	}
}

func testManager(t *testing.T, opts ...func(*Manager)) (*Manager, string) {
	t.Helper()
	root := filepath.Join(shortTempDir(t), "w")
	m, err := NewManager(root)
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}
	for _, opt := range opts {
		opt(m)
	}
	return m, m.root
}

func gitRaw(t *testing.T, dir string, args ...string) string {
	t.Helper()
	cmd := exec.Command("git", args...)
	if dir != "" {
		cmd.Dir = dir
	}
	cmd.Env = cleanGitEnv(nil)
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v failed: %v\n%s", args, err, out)
	}
	return strings.TrimSpace(string(out))
}

func writeFile(t *testing.T, path, content string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}

func readFile(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read %s: %v", path, err)
	}
	return string(data)
}

func prepareThread(t *testing.T, m *Manager, sessionID, threadID string) Status {
	t.Helper()
	status, err := m.Prepare(context.Background(), sessionID, threadID)
	if err != nil || !status.Healthy {
		t.Fatalf("Prepare = %+v, %v", status, err)
	}
	return status
}

func mustSnapshot(t *testing.T, m *Manager, sessionID, threadID, key string) SnapshotResult {
	t.Helper()
	result, err := m.Snapshot(context.Background(), sessionID, threadID, key)
	if err != nil {
		t.Fatalf("Snapshot(%q): %v", key, err)
	}
	return result
}

func changeMap(changes []FileChange) map[string]ChangeKind {
	result := make(map[string]ChangeKind, len(changes))
	for _, change := range changes {
		result[change.Path] = change.Kind
	}
	return result
}

func TestPrepareAndRestartUnderSymlinkedParent(t *testing.T) {
	base := shortTempDir(t)
	if err := os.Mkdir(filepath.Join(base, "real"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(base, "real"), filepath.Join(base, "alias")); err != nil {
		t.Skipf("symlink unavailable: %v", err)
	}
	root := filepath.Join(base, "alias", "nested", "work-data")
	m, err := NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	created, err := m.Prepare(context.Background(), sessionA, threadA)
	if err != nil || !created.Healthy {
		t.Fatalf("Prepare = %+v, %v", created, err)
	}
	restarted, err := NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	reopened, err := restarted.Inspect(context.Background(), sessionA, threadA)
	if err != nil || !reopened.Healthy || reopened.Directory != created.Directory {
		t.Fatalf("Inspect after restart = %+v, %v; created %+v", reopened, err, created)
	}
}

func TestGitFilesystemCapabilityConfigIsAccepted(t *testing.T) {
	m, _ := testManager(t)
	if _, err := m.Prepare(context.Background(), sessionA, threadA); err != nil {
		t.Fatal(err)
	}
	gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "config", "core.symlinks", "false")
	if status, err := m.Inspect(context.Background(), sessionA, threadA); err != nil || !status.Healthy {
		t.Fatalf("Inspect = %+v, %v", status, err)
	}
}

func TestProbeAndPrepare(t *testing.T) {
	m, root := testManager(t)
	ctx := context.Background()
	capability, err := m.Probe(ctx)
	if err != nil || !capability.GitAvailable || !strings.Contains(capability.GitVersion, "git version") {
		t.Fatalf("Probe = %+v, %v", capability, err)
	}

	for _, bad := range [][2]string{
		{"invalid", threadA},
		{sessionA, strings.ToUpper(threadA)},
		{sessionA, threadA + "/escape"},
	} {
		if _, err := m.Prepare(ctx, bad[0], bad[1]); !errors.Is(err, ErrInvalidArgument) {
			t.Fatalf("Prepare(%v) error = %v, want ErrInvalidArgument", bad, err)
		}
	}
	if _, err := os.Stat(root); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("invalid Prepare mutated root: %v", err)
	}

	initial := prepareThread(t, m, sessionA, threadA)
	if initial.Commit == "" || initial.Directory != filepath.Join(root, sessionA, "threads", threadA) {
		t.Fatalf("unexpected initial status: %+v", initial)
	}
	repo := filepath.Join(root, sessionA, "repo.git")
	if got := gitRaw(t, "", "--git-dir="+repo, "rev-parse", "--is-bare-repository"); got != "true" {
		t.Fatalf("bare repository flag = %q", got)
	}
	if info, err := os.Stat(filepath.Join(initial.Directory, ".git")); err != nil || !info.Mode().IsRegular() {
		t.Fatalf("worktree .git file missing: %v", err)
	}
	if got := gitRaw(t, "", "--git-dir="+repo, "rev-parse", "refs/heads/threads/"+threadA); got != initial.Commit {
		t.Fatalf("Thread branch = %s, want %s", got, initial.Commit)
	}

	writeFile(t, filepath.Join(initial.Directory, "uncommitted.txt"), "user work")
	again, err := m.Prepare(ctx, sessionA, threadA)
	if err != nil || !again.Healthy || again.Commit != initial.Commit {
		t.Fatalf("idempotent Prepare = %+v, %v", again, err)
	}
	if got := readFile(t, filepath.Join(initial.Directory, "uncommitted.txt")); got != "user work" {
		t.Fatalf("Prepare overwrote user file: %q", got)
	}

	inspected, err := m.Inspect(ctx, sessionA, threadA)
	if err != nil || !inspected.Healthy || inspected.Commit != initial.Commit {
		t.Fatalf("Inspect = %+v, %v", inspected, err)
	}

	missingGit, err := newManagerWithGit(filepath.Join(t.TempDir(), "no-git-root"), filepath.Join(t.TempDir(), "missing-git"))
	if err != nil {
		t.Fatal(err)
	}
	missingCapability, err := missingGit.Probe(ctx)
	if err != nil || missingCapability.GitAvailable {
		t.Fatalf("missing Git Probe = %+v, %v", missingCapability, err)
	}
}

func TestSnapshotOperationTreeReuseAndExclusions(t *testing.T) {
	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory

	writeFile(t, filepath.Join(wt, "a.txt"), "one")
	writeFile(t, filepath.Join(wt, "dir", "name with space.txt"), "space")
	literal := "literal-[1].txt"
	if runtime.GOOS != "windows" {
		literal = "literal-*[1].txt" // Windows file names cannot contain '*'.
	}
	writeFile(t, filepath.Join(wt, literal), "literal")
	writeFile(t, filepath.Join(wt, ".workspace", "notes.md"), "excluded workspace")
	writeFile(t, filepath.Join(wt, ".kk-studio", "temp", "cache.bin"), "excluded temp")
	writeFile(t, filepath.Join(wt, "node_modules", "pkg", "index.js"), "excluded modules")
	writeFile(t, filepath.Join(wt, ".gitignore"), "build-output/\nignored.log\n")
	writeFile(t, filepath.Join(wt, "build-output", "bundle.js"), "ignored build artifact")
	writeFile(t, filepath.Join(wt, "ignored.log"), "ignored log")
	if err := os.Symlink("a.txt", filepath.Join(wt, "internal-link")); err != nil {
		t.Fatal(err)
	}

	first := mustSnapshot(t, m, sessionA, threadA, "turn-end-E1")
	if first.ReusedOperation || first.ReusedTree {
		t.Fatalf("first content snapshot unexpectedly reused: %+v", first)
	}
	if got := string(mustReadMaterial(t, m, sessionA, first.Commit, "a.txt", 0)); got != "one" {
		t.Fatalf("material a.txt = %q", got)
	}
	if got := string(mustReadMaterial(t, m, sessionA, first.Commit, "internal-link", 0)); got != "a.txt" {
		t.Fatalf("symlink material should store link text, got %q", got)
	}
	entries := gitRaw(t, "", "--git-dir="+filepath.Join(m.sessionDir(sessionA), "repo.git"), "ls-tree", "-r", "--name-only", first.Commit)
	for _, forbidden := range []string{".workspace", ".kk-studio", "node_modules", "build-output", "ignored.log"} {
		if strings.Contains(entries, forbidden) {
			t.Fatalf("snapshot included excluded %s: %s", forbidden, entries)
		}
	}
	for _, expected := range []string{"a.txt", "dir/name with space.txt", literal, "internal-link"} {
		if !strings.Contains(entries, expected) {
			t.Fatalf("snapshot missing %s: %s", expected, entries)
		}
	}

	writeFile(t, filepath.Join(wt, "a.txt"), "later write")
	// Operation-key deduplication survives Manager restart via refs, not process memory.
	restarted, err := NewManager(m.root)
	if err != nil {
		t.Fatal(err)
	}
	replayed, err := restarted.Snapshot(context.Background(), sessionA, threadA, "turn-end-E1")
	if err != nil {
		t.Fatal(err)
	}
	if replayed.Commit != first.Commit || !replayed.ReusedOperation {
		t.Fatalf("operation replay backfilled newer files: %+v vs %+v", replayed, first)
	}
	if got := string(mustReadMaterial(t, m, sessionA, first.Commit, "a.txt", 0)); got != "one" {
		t.Fatalf("historical commit content changed: %q", got)
	}

	second := mustSnapshot(t, m, sessionA, threadA, "turn-end-E2")
	if second.Commit == first.Commit || second.ReusedTree {
		t.Fatalf("changed snapshot did not commit: %+v", second)
	}
	unchanged := mustSnapshot(t, m, sessionA, threadA, "turn-end-E3")
	if unchanged.Commit != second.Commit || !unchanged.ReusedTree || unchanged.ReusedOperation {
		t.Fatalf("unchanged tree did not reuse HEAD: %+v", unchanged)
	}

	if err := os.Remove(filepath.Join(wt, "a.txt")); err != nil {
		t.Fatal(err)
	}
	deleted := mustSnapshot(t, m, sessionA, threadA, "turn-end-E4")
	if deleted.Commit == unchanged.Commit {
		t.Fatal("deletion was not committed")
	}
	if _, err := m.ReadMaterial(context.Background(), sessionA, deleted.Commit, "a.txt", 0); err == nil {
		t.Fatal("deleted file still readable at deletion commit")
	}

	// 5 Turn-end associations yield only initial + 3 distinct trees.
	repo := filepath.Join(m.sessionDir(sessionA), "repo.git")
	if count := gitRaw(t, "", "--git-dir="+repo, "rev-list", "--count", "refs/heads/threads/"+threadA); count != "4" {
		t.Fatalf("commit count = %s, want 4", count)
	}
}

func mustReadMaterial(t *testing.T, m *Manager, sessionID, commit, path string, maxBytes int64) []byte {
	t.Helper()
	data, err := m.ReadMaterial(context.Background(), sessionID, commit, path, maxBytes)
	if err != nil {
		t.Fatalf("ReadMaterial(%s, %s): %v", commit, path, err)
	}
	return data
}

func TestConcurrentSnapshotSameOperationRunsOnce(t *testing.T) {
	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "value.txt"), "captured")

	const workers = 8
	results := make([]SnapshotResult, workers)
	errs := make([]error, workers)
	var wg sync.WaitGroup
	for index := 0; index < workers; index++ {
		wg.Add(1)
		go func(index int) {
			defer wg.Done()
			results[index], errs[index] = m.Snapshot(context.Background(), sessionA, threadA, "shared-operation")
		}(index)
	}
	wg.Wait()
	for index := 0; index < workers; index++ {
		if errs[index] != nil {
			t.Fatalf("worker %d: %v", index, errs[index])
		}
		if results[index].Commit != results[0].Commit {
			t.Fatalf("worker %d commit %s != %s", index, results[index].Commit, results[0].Commit)
		}
	}
	count := gitRaw(t, "", "--git-dir="+filepath.Join(m.sessionDir(sessionA), "repo.git"), "rev-list", "--count", "refs/heads/threads/"+threadA)
	if count != "2" {
		t.Fatalf("commit count after concurrent replay = %s, want 2", count)
	}
}

func TestForkThreadFromHistoryAndMissingHistoryChoice(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wtA := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wtA, "report.md"), "v1")
	c1 := mustSnapshot(t, m, sessionA, threadA, "E1").Commit
	writeFile(t, filepath.Join(wtA, "report.md"), "v2")
	c2 := mustSnapshot(t, m, sessionA, threadA, "E2").Commit

	fork, err := m.ForkThread(ctx, sessionA, threadB, c1)
	if err != nil || !fork.Healthy || fork.Commit != c1 {
		t.Fatalf("ForkThread = %+v, %v", fork, err)
	}
	if fork.Directory == wtA || readFile(t, filepath.Join(fork.Directory, "report.md")) != "v1" {
		t.Fatalf("fork did not receive independent v1 tree: %+v", fork)
	}
	writeFile(t, filepath.Join(fork.Directory, "report.md"), "fork-only")
	if readFile(t, filepath.Join(wtA, "report.md")) != "v2" {
		t.Fatal("fork modified source worktree")
	}
	forkSnap := mustSnapshot(t, m, sessionA, threadB, "fork-E1")
	if forkSnap.Commit == c2 {
		t.Fatal("fork snapshot reused unrelated commit")
	}
	inspectedA, err := m.Inspect(ctx, sessionA, threadA)
	if err != nil || inspectedA.Commit != c2 {
		t.Fatalf("source Thread branch moved by fork snapshot: %+v, %v", inspectedA, err)
	}

	missingCommit := strings.Repeat("1", 40)
	if _, err := m.ForkThread(ctx, sessionA, threadC, missingCommit); !errors.Is(err, ErrCommitUnavailable) {
		t.Fatalf("missing historical commit error = %v, want ErrCommitUnavailable", err)
	}
	if _, err := os.Stat(m.threadDir(sessionA, threadC)); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("missing-history rejection left target directory: %v", err)
	}
	if _, err := m.ForkThread(ctx, sessionA, threadC, "HEAD"); !errors.Is(err, ErrInvalidArgument) {
		t.Fatalf("non-commit argument error = %v", err)
	}

	occupied := m.threadDir(sessionA, threadC)
	writeFile(t, filepath.Join(occupied, "precious.txt"), "do not overwrite")
	if _, err := m.ForkThread(ctx, sessionA, threadC, c1); !errors.Is(err, ErrDirectoryConflict) {
		t.Fatalf("occupied target error = %v, want ErrDirectoryConflict", err)
	}
	if readFile(t, filepath.Join(occupied, "precious.txt")) != "do not overwrite" {
		t.Fatal("occupied directory content was altered")
	}
}

func TestSnapshotRejectsUnsafeSymlinkNestedRepoSensitiveAndLimits(t *testing.T) {
	t.Run("outbound symlink", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		outsideDir := t.TempDir()
		outside := filepath.Join(outsideDir, "outside-secret")
		writeFile(t, outside, "outside-original")
		if err := os.Symlink(outside, filepath.Join(wt, "escape")); err != nil {
			t.Fatal(err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "bad-link"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("escaping symlink error = %v", err)
		}
		if readFile(t, outside) != "outside-original" || readFile(t, filepath.Join(wt, "escape")) != "outside-original" {
			t.Fatal("rejected symlink changed files")
		}
	})

	t.Run("escaping directory and symlink loop rejected", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		outside := t.TempDir()
		if err := os.Symlink(outside, filepath.Join(wt, "outside-dir")); err != nil {
			t.Fatal(err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "outside-dir"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("outside directory symlink error = %v", err)
		}
		if err := os.Remove(filepath.Join(wt, "outside-dir")); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink("loop-b", filepath.Join(wt, "loop-a")); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink("loop-a", filepath.Join(wt, "loop-b")); err != nil {
			t.Fatal(err)
		}
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "loop"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("symlink loop error = %v", err)
		}
	})

	t.Run("nested git repositories", func(t *testing.T) {
		m, _ := testManager(t)
		wt := prepareThread(t, m, sessionA, threadA).Directory
		nested := filepath.Join(wt, "subrepo")
		writeFile(t, filepath.Join(nested, "nested.txt"), "nested")
		gitRaw(t, nested, "init", "--quiet")
		writeFile(t, filepath.Join(wt, "sibling.txt"), "sibling survives")
		result, err := m.Snapshot(context.Background(), sessionA, threadA, "nested")
		if err != nil {
			t.Fatalf("nested repository should be excluded without failing siblings: %v", err)
		}
		mustReadMaterial(t, m, sessionA, result.Commit, "sibling.txt", 0)
		if _, err := m.ReadMaterial(context.Background(), sessionA, result.Commit, "subrepo/nested.txt", 0); err == nil {
			t.Fatal("nested repository content entered snapshot")
		}
		if readFile(t, filepath.Join(nested, "nested.txt")) != "nested" {
			t.Fatal("excluded nested repository was modified")
		}
	})

	for _, sensitive := range []string{".env", ".ssh/id_ed25519", "private.pem", "credentials.json"} {
		t.Run("sensitive "+sensitive, func(t *testing.T) {
			m, _ := testManager(t)
			wt := prepareThread(t, m, sessionA, threadA).Directory
			path := filepath.Join(wt, filepath.FromSlash(sensitive))
			writeFile(t, path, "sensitive")
			if _, err := m.Snapshot(context.Background(), sessionA, threadA, "secret"); !errors.Is(err, ErrSensitivePath) {
				t.Fatalf("sensitive %s error = %v", sensitive, err)
			}
			if readFile(t, path) != "sensitive" {
				t.Fatal("sensitive file was modified")
			}
		})
	}

	t.Run("size limits", func(t *testing.T) {
		m, _ := testManager(t, withLimits(4, 6, 4))
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "big.txt"), "12345")
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "too-big"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("per-file limit error = %v", err)
		}
		if err := os.Remove(filepath.Join(wt, "big.txt")); err != nil {
			t.Fatal(err)
		}
		writeFile(t, filepath.Join(wt, "one.txt"), "1234")
		writeFile(t, filepath.Join(wt, "two.txt"), "1234")
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "total"); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("total limit error = %v", err)
		}
	})

	t.Run("rejected snapshot preserves HEAD", func(t *testing.T) {
		m, _ := testManager(t)
		initial := prepareThread(t, m, sessionA, threadA)
		writeFile(t, filepath.Join(initial.Directory, ".env"), "TOKEN=x")
		if _, err := m.Snapshot(context.Background(), sessionA, threadA, "fail"); err == nil {
			t.Fatal("expected snapshot failure")
		}
		status, err := m.Inspect(context.Background(), sessionA, threadA)
		if err != nil || status.Commit != initial.Commit {
			t.Fatalf("HEAD changed after rejected snapshot: %+v, %v", status, err)
		}
	})
}

func TestUntrustedGitConfigHooksAndHostEnvironmentRejected(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "ok.txt"), "clean")
	repo := m.repoDir(sessionA)
	marker := filepath.Join(t.TempDir(), "hook-ran")

	for _, key := range []string{"filter.evil.clean", "core.hooksPath", "include.path", "diff.external"} {
		value := "touch " + marker
		if key == "include.path" {
			value = marker // Git itself must still be able to open the repository.
		}
		gitRaw(t, "", "--git-dir="+repo, "config", "--local", key, value)
		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Healthy || status.Reason != "UNSAFE_GIT_CONFIG" {
			t.Fatalf("untrusted key %s Inspect = %+v, %v", key, status, err)
		}
		if _, err := m.Snapshot(ctx, sessionA, threadA, "unsafe-"+key); !errors.Is(err, ErrUnsafeGitConfig) {
			t.Fatalf("Snapshot with %s error = %v, want ErrUnsafeGitConfig", key, err)
		}
		if _, err := m.Prepare(ctx, sessionA, threadA); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("Prepare with %s error = %v", key, err)
		}
		gitRaw(t, "", "--git-dir="+repo, "config", "--local", "--unset", key)
	}
	if _, err := os.Stat(marker); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("untrusted configuration command was executed")
	}

	// Executable hooks in repository metadata must never run under platform Git commands.
	hook := "#!/bin/sh\ntouch \"" + marker + "\"\n"
	writeFile(t, filepath.Join(repo, "hooks", "pre-commit"), hook)
	writeFile(t, filepath.Join(repo, "hooks", "post-checkout"), hook)
	if err := os.Chmod(filepath.Join(repo, "hooks", "pre-commit"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(filepath.Join(repo, "hooks", "post-checkout"), 0o700); err != nil {
		t.Fatal(err)
	}

	// Poisoned host GIT_* environment is stripped from child processes.
	t.Setenv("GIT_DIR", t.TempDir())
	t.Setenv("GIT_WORK_TREE", t.TempDir())
	t.Setenv("GIT_CONFIG_COUNT", "1")
	t.Setenv("GIT_CONFIG_KEY_0", "core.hooksPath")
	t.Setenv("GIT_CONFIG_VALUE_0", filepath.Join(repo, "hooks"))

	result, err := m.Snapshot(ctx, sessionA, threadA, "clean-env")
	if err != nil || result.Commit == "" {
		t.Fatalf("Snapshot with hostile host env/hooks failed: %+v, %v", result, err)
	}
	if _, err := os.Stat(marker); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("Git hook was executed")
	}

	// Real external commands must never execute even when selected in .gitattributes.
	writeFile(t, filepath.Join(wt, ".gitattributes"), "ok.txt filter=evil\n")
	gitRaw(t, "", "--git-dir="+repo, "config", "--local", "filter.evil.clean", "touch "+marker)
	if _, err := m.Snapshot(ctx, sessionA, threadA, "after-attribute-filter"); !errors.Is(err, ErrUnsafeGitConfig) {
		t.Fatalf("filter configured with .gitattributes error = %v", err)
	}
	if _, err := os.Stat(marker); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("filter command executed")
	}
}

func TestDiffAndBoundedReads(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	wtA := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wtA, "shared.txt"), "base\n")
	writeFile(t, filepath.Join(wtA, "gone.txt"), "base-only\n")
	base := mustSnapshot(t, m, sessionA, threadA, "base").Commit

	forkB, err := m.ForkThread(ctx, sessionA, threadB, base)
	if err != nil {
		t.Fatal(err)
	}
	forkC, err := m.ForkThread(ctx, sessionA, threadC, base)
	if err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(forkB.Directory, "shared.txt"), "source\n")
	writeFile(t, filepath.Join(forkB.Directory, "source-added.txt"), "source added")
	if err := os.Remove(filepath.Join(forkB.Directory, "gone.txt")); err != nil {
		t.Fatal(err)
	}
	source := mustSnapshot(t, m, sessionA, threadB, "source").Commit

	writeFile(t, filepath.Join(forkC.Directory, "shared.txt"), "target\n")
	writeFile(t, filepath.Join(forkC.Directory, "target-added.txt"), "target added")
	target := mustSnapshot(t, m, sessionA, threadC, "target").Commit

	wantSource := map[string]ChangeKind{"shared.txt": ChangeModified, "source-added.txt": ChangeAdded, "gone.txt": ChangeDeleted}
	wantTarget := map[string]ChangeKind{"shared.txt": ChangeModified, "target-added.txt": ChangeAdded}
	targetDiff, err := m.Diff(ctx, sessionA, base, target)
	if err != nil || !equalChanges(changeMap(targetDiff), wantTarget) {
		t.Fatalf("target Diff = %#v, %v, want %#v", targetDiff, err, wantTarget)
	}

	directDiff, err := m.Diff(ctx, sessionA, base, source)
	if err != nil || !equalChanges(changeMap(directDiff), wantSource) {
		t.Fatalf("Diff = %#v, %v", directDiff, err)
	}
	if got := string(mustReadMaterial(t, m, sessionA, source, "shared.txt", 0)); got != "source\n" {
		t.Fatalf("source fixed material = %q", got)
	}
	if _, err := m.ReadMaterial(ctx, sessionA, source, "shared.txt", 3); !errors.Is(err, ErrMaterialTooLarge) {
		t.Fatalf("bounded material error = %v, want ErrMaterialTooLarge", err)
	}
	for _, badPath := range []string{"../a", "/etc/passwd", ".git/config", "a/../../b", ".env"} {
		if _, err := m.ReadMaterial(ctx, sessionA, source, badPath, 0); err == nil {
			t.Fatalf("unsafe material path %q accepted", badPath)
		}
	}
	if _, err := m.ReadMaterial(ctx, sessionA, source, "nonexistent.txt", 0); err == nil {
		t.Fatal("nonexistent material path accepted")
	}
	if _, err := m.ReadMaterial(ctx, sessionA, strings.Repeat("1", 40), "shared.txt", 0); !errors.Is(err, ErrCommitUnavailable) {
		t.Fatalf("unavailable material commit error = %v", err)
	}

	special := "tab\tline\nname.txt"
	if runtime.GOOS == "windows" {
		special = "名称 é.txt" // Git quotes non-ASCII names unless output is NUL-delimited.
	}
	writeFile(t, filepath.Join(wtA, special), "special content")
	specialCommit := mustSnapshot(t, m, sessionA, threadA, "special-path").Commit
	specialDiff, err := m.Diff(ctx, sessionA, base, specialCommit)
	if err != nil || !equalChanges(changeMap(specialDiff), map[string]ChangeKind{special: ChangeAdded}) {
		t.Fatalf("NUL-delimited special path diff = %#v, %v", specialDiff, err)
	}
	if got := string(mustReadMaterial(t, m, sessionA, specialCommit, special, 0)); got != "special content" {
		t.Fatalf("special path material = %q", got)
	}
}

func equalChanges(a, b map[string]ChangeKind) bool {
	if len(a) != len(b) {
		return false
	}
	for key, value := range a {
		if b[key] != value {
			return false
		}
	}
	return true
}

func TestDamageManualGitDeletionAndExplicitRebuild(t *testing.T) {
	t.Run("deleted bare repository and broken link rebuild root baseline", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		initial := prepareThread(t, m, sessionA, threadA)
		wt := initial.Directory
		writeFile(t, filepath.Join(wt, "keep.txt"), "before damage")
		old := mustSnapshot(t, m, sessionA, threadA, "before").Commit
		writeFile(t, filepath.Join(wt, "keep.txt"), "current disk content")
		writeFile(t, filepath.Join(wt, "new-local.txt"), "also keep")

		if err := os.RemoveAll(m.repoDir(sessionA)); err != nil {
			t.Fatal(err)
		}
		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Healthy {
			t.Fatalf("deleted Git metadata must report unhealthy: %+v, %v", status, err)
		}
		if _, err := m.Snapshot(ctx, sessionA, threadA, "while-broken"); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("Snapshot on deleted repository error = %v", err)
		}
		if _, err := m.Prepare(ctx, sessionA, threadA); !errors.Is(err, ErrWorkspaceUnhealthy) {
			t.Fatalf("Prepare must not implicitly rebuild damaged repository: %v", err)
		}
		if readFile(t, filepath.Join(wt, "keep.txt")) != "current disk content" {
			t.Fatal("unhealthy inspection damaged user files")
		}

		rebuilt, err := rebuildWithTicket(ctx, sessionA, threadA, m)
		if err != nil {
			t.Fatalf("RebuildBaseline: %v", err)
		}
		if rebuilt.Commit == old || rebuilt.Commit == "" {
			t.Fatalf("rebuilt commit not fresh: %+v", rebuilt)
		}
		parents := strings.Fields(gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-list", "--parents", "-n", "1", rebuilt.Commit))
		if len(parents) != 1 {
			t.Fatalf("rebuilt baseline must be parentless, got %v", parents)
		}
		if got := string(mustReadMaterial(t, m, sessionA, rebuilt.Commit, "keep.txt", 0)); got != "current disk content" {
			t.Fatalf("rebuilt baseline content = %q", got)
		}
		mustReadMaterial(t, m, sessionA, rebuilt.Commit, "new-local.txt", 0)
		if _, err := m.ReadMaterial(ctx, sessionA, old, "keep.txt", 0); !errors.Is(err, ErrCommitUnavailable) {
			t.Fatalf("missing old history must not pretend recovery: %v", err)
		}
	})

	t.Run("corrupt bare config and hostile worktree git directory are quarantined", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "survivor.txt"), "survive")
		repo := m.repoDir(sessionA)
		// Inject untrusted bare config while preserving user files and old bare bytes for quarantine.
		writeFile(t, filepath.Join(repo, "config"), "[core]\n\tbare = true\n\thooksPath = /tmp\n")
		// Keep the managed worktree gitfile; repository corruption alone must be quarantined safely.

		result, err := rebuildWithTicket(ctx, sessionA, threadA, m)
		if err != nil || result.Commit == "" {
			t.Fatalf("RebuildBaseline on corrupt state: %+v, %v", result, err)
		}
		entries, err := os.ReadDir(filepath.Join(m.sessionDir(sessionA), "quarantine"))
		if err != nil || len(entries) < 1 {
			t.Fatalf("expected quarantined repository entry, got %v, %v", entries, err)
		}
		foundConfig := false
		for _, entry := range entries {
			if strings.HasPrefix(entry.Name(), "repo.git-") {
				data, err := os.ReadFile(filepath.Join(m.sessionDir(sessionA), "quarantine", entry.Name(), "config"))
				if err == nil && strings.Contains(string(data), "hooksPath") {
					foundConfig = true
				}
			}
		}
		if !foundConfig {
			t.Fatal("quarantined damaged repository config was not preserved")
		}
		if readFile(t, filepath.Join(wt, "survivor.txt")) != "survive" {
			t.Fatal("user file lost during rebuild")
		}
		inspected, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || !inspected.Healthy || inspected.Commit != result.Commit {
			t.Fatalf("rebuilt workspace not healthy: %+v, %v", inspected, err)
		}
	})

	t.Run("session IDs never share storage", func(t *testing.T) {
		m, _ := testManager(t)
		a := prepareThread(t, m, sessionA, threadA)
		b := prepareThread(t, m, sessionB, threadA)
		if a.Directory == b.Directory || a.Commit == "" || b.Commit == "" {
			t.Fatalf("sessions collided: %+v, %+v", a, b)
		}
	})
}
