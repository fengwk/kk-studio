package workspace

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func TestInspectCorruptVsUnavailableAndRebuildGate(t *testing.T) {
	t.Run("deleted bare repo is REPOSITORY_CORRUPT and rebuilds", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		prepareThread(t, m, sessionA, threadA)
		if err := os.RemoveAll(m.repoDir(sessionA)); err != nil {
			t.Fatal(err)
		}
		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Healthy || status.Reason != "REPOSITORY_CORRUPT" {
			t.Fatalf("deleted bare Inspect = %+v, %v, want REPOSITORY_CORRUPT", status, err)
		}
		if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); err != nil {
			t.Fatalf("owned missing metadata rebuild failed: %v", err)
		}
	})

	t.Run("never-prepared is NOT_PREPARED and refuses rebuild", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Reason != "NOT_PREPARED" {
			t.Fatalf("never-prepared Inspect = %+v, %v", status, err)
		}
		if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); err == nil {
			t.Fatal("never-prepared rebuild unexpectedly succeeded")
		}
	})

	t.Run("missing Git reports REPOSITORY_UNAVAILABLE and refuses rebuild", func(t *testing.T) {
		m, root := testManager(t)
		ctx := context.Background()
		prepareThread(t, m, sessionA, threadA)
		missingGit, err := NewManager(root, WithGitPath(filepath.Join(t.TempDir(), "no-git")))
		if err != nil {
			t.Fatal(err)
		}
		status, err := missingGit.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Healthy || status.Reason != "REPOSITORY_UNAVAILABLE" {
			t.Fatalf("missing Git Inspect = %+v, %v, want REPOSITORY_UNAVAILABLE", status, err)
		}
		if _, err := rebuildWithTicket(ctx, sessionA, threadA, missingGit); !errors.Is(err, ErrGitUnavailable) {
			t.Fatalf("missing Git rebuild error = %v, want ErrGitUnavailable", err)
		}
	})

	if runtime.GOOS == "windows" {
		return
	}
	t.Run("git timeout and operational failure are REPOSITORY_UNAVAILABLE and never quarantined", func(t *testing.T) {
		realGit, err := exec.LookPath("git")
		if err != nil {
			t.Fatal(err)
		}
		for _, tc := range []struct {
			name   string
			script string
		}{
			{"timeout", "#!/bin/sh\nsleep 2\n"},
			{"operational-failure", "#!/bin/sh\nfor arg in \"$@\"; do\n  if [ \"$arg\" = \"config\" ]; then echo backend busy >&2; exit 42; fi\ndone\nexec \"" + realGit + "\" \"$@\"\n"},
		} {
			t.Run(tc.name, func(t *testing.T) {
				m, root := testManager(t)
				prepareThread(t, m, sessionA, threadA)
				wrapper := filepath.Join(t.TempDir(), "faulty-git.sh")
				writeFile(t, wrapper, tc.script)
				if err := os.Chmod(wrapper, 0o700); err != nil {
					t.Fatal(err)
				}
				faulty, err := NewManager(root, WithGitPath(wrapper))
				if err != nil {
					t.Fatal(err)
				}
				ctx, cancel := context.WithTimeout(context.Background(), 80*time.Millisecond)
				defer cancel()
				status, err := faulty.Inspect(ctx, sessionA, threadA)
				if err != nil {
					t.Fatal(err)
				}
				if tc.name == "operational-failure" {
					status, err = faulty.Inspect(context.Background(), sessionA, threadA)
					if err != nil {
						t.Fatal(err)
					}
				}
				if status.Healthy || status.Reason != "REPOSITORY_UNAVAILABLE" {
					t.Fatalf("%s Inspect reason = %s, want REPOSITORY_UNAVAILABLE", tc.name, status.Reason)
				}
				beforeHead := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
				rebuildCtx := ctx
				if tc.name == "operational-failure" {
					rebuildCtx = context.Background()
				}
				if _, err := rebuildWithTicket(rebuildCtx, sessionA, threadA, faulty); err == nil {
					t.Fatalf("%s rebuild unexpectedly succeeded", tc.name)
				}
				if _, err := os.Stat(filepath.Join(m.sessionDir(sessionA), "quarantine")); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("%s rebuild created quarantine directory: %v", tc.name, err)
				}
				afterHead := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
				if afterHead != beforeHead {
					t.Fatalf("%s rebuild moved branch: %s -> %s", tc.name, beforeHead, afterHead)
				}
			})
		}
	})
}

func TestVerifyWorktreeBranchReadFailureVsMissingAndSafeSet(t *testing.T) {
	t.Run("branch read failure is REPOSITORY_UNAVAILABLE not missing and refuses rebuild", func(t *testing.T) {
		if runtime.GOOS == "windows" {
			t.Skip("shell wrapper test is Unix-specific")
		}
		m, root := testManager(t)
		prepareThread(t, m, sessionA, threadA)
		realGit, err := exec.LookPath("git")
		if err != nil {
			t.Fatal(err)
		}
		wrapper := filepath.Join(t.TempDir(), "ref-fail-git.sh")
		script := "#!/bin/sh\nfor arg in \"$@\"; do\n  if [ \"$arg\" = \"--quiet\" ]; then echo simulated ref io failure >&2; exit 42; fi\ndone\nexec \"" + realGit + "\" \"$@\"\n"
		writeFile(t, wrapper, script)
		if err := os.Chmod(wrapper, 0o700); err != nil {
			t.Fatal(err)
		}
		beforeRef := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA))
		faulty, err := NewManager(root, WithGitPath(wrapper))
		if err != nil {
			t.Fatal(err)
		}
		status, err := faulty.Inspect(context.Background(), sessionA, threadA)
		if err != nil || status.Healthy || status.Reason != "REPOSITORY_UNAVAILABLE" {
			t.Fatalf("branch read failure Inspect = %+v, %v, want REPOSITORY_UNAVAILABLE", status, err)
		}
		if _, err := rebuildWithTicket(context.Background(), sessionA, threadA, faulty); err == nil {
			t.Fatal("branch read failure rebuild unexpectedly succeeded")
		}
		if afterRef := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); afterRef != beforeRef {
			t.Fatalf("branch read failure rebuild moved ref: %s -> %s", beforeRef, afterRef)
		}
	})

	t.Run("confirmed missing branch ref reports THREAD_BRANCH_MISSING and rebuilds", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "keep.txt"), "branch loss content")
		gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "update-ref", "-d", branchRef(threadA))

		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Reason != "THREAD_BRANCH_MISSING" {
			t.Fatalf("deleted branch Inspect = %+v, %v, want THREAD_BRANCH_MISSING", status, err)
		}
		rebuilt, err := rebuildWithTicket(ctx, sessionA, threadA, m)
		if err != nil || rebuilt.Commit == "" {
			t.Fatalf("THREAD_BRANCH_MISSING rebuild failed: %+v %v", rebuilt, err)
		}
	})

	t.Run("missing .git gitfile reports WORKTREE_GIT_FILE_MISSING and rebuilds", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		wt := prepareThread(t, m, sessionA, threadA).Directory
		writeFile(t, filepath.Join(wt, "keep.txt"), "gitfile loss content")
		if err := os.Remove(filepath.Join(wt, ".git")); err != nil {
			t.Fatal(err)
		}
		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Reason != "WORKTREE_GIT_FILE_MISSING" {
			t.Fatalf("missing .git Inspect = %+v, %v, want WORKTREE_GIT_FILE_MISSING", status, err)
		}
		rebuilt, err := rebuildWithTicket(ctx, sessionA, threadA, m)
		if err != nil || rebuilt.Commit == "" {
			t.Fatalf("WORKTREE_GIT_FILE_MISSING rebuild failed: %+v %v", rebuilt, err)
		}
	})

	t.Run("unowned bare metadata symlink is UNSAFE_METADATA and refused", func(t *testing.T) {
		m, _ := testManager(t)
		ctx := context.Background()
		prepareThread(t, m, sessionA, threadA)
		link := filepath.Join(m.repoDir(sessionA), "objects", "pack", "bad-link")
		if err := os.Symlink(t.TempDir(), link); err != nil {
			t.Fatal(err)
		}
		status, err := m.Inspect(ctx, sessionA, threadA)
		if err != nil || status.Reason != "UNSAFE_METADATA" {
			t.Fatalf("symlink metadata Inspect = %+v, %v, want UNSAFE_METADATA", status, err)
		}
		if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); !errors.Is(err, ErrUnsafeContent) {
			t.Fatalf("UNSAFE_METADATA rebuild error = %v, want ErrUnsafeContent", err)
		}
		if _, err := os.Lstat(link); err != nil {
			t.Fatalf("unsafe symlink moved: %v", err)
		}
	})
}
