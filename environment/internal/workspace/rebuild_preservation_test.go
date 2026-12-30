package workspace

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"testing"
)

func TestRebuildPreservesOriginalStagedVersion(t *testing.T) {
	for _, damage := range []string{"missing branch", "missing gitfile", "wrong backlink", "unlinked wrong backlink", "invalid index"} {
		t.Run(damage, func(t *testing.T) {
			m, _ := testManager(t)
			ctx := context.Background()
			initial := prepareThread(t, m, sessionA, threadA)
			wt := initial.Directory
			file := filepath.Join(wt, "f.txt")
			writeFile(t, file, "staged version")
			gitRaw(t, wt, "add", "f.txt")
			writeFile(t, file, "working version")
			checkpoint := mustSnapshot(t, m, sessionA, threadA, "changed")
			reused := mustSnapshot(t, m, sessionA, threadA, "unchanged")
			if !reused.ReusedTree || reused.Commit != checkpoint.Commit || gitRaw(t, wt, "show", ":f.txt") != "staged version" {
				t.Fatal("checkpoint or reuse changed the staged version")
			}
			admin, err := m.managedAdminDir(sessionA, wt)
			if err != nil {
				t.Fatal(err)
			}
			indexPath := filepath.Join(admin, "index")
			switch damage {
			case "missing branch", "invalid index":
				gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "update-ref", "-d", branchRef(threadA))
				if damage == "invalid index" {
					writeFile(t, indexPath, "invalid index bytes")
				}
			case "missing gitfile":
				if err := os.Remove(filepath.Join(wt, ".git")); err != nil {
					t.Fatal(err)
				}
			case "wrong backlink", "unlinked wrong backlink":
				if damage == "unlinked wrong backlink" {
					if err := os.Remove(filepath.Join(wt, ".git")); err != nil {
						t.Fatal(err)
					}
				}
				writeFile(t, filepath.Join(admin, "gitdir"), filepath.Join(m.threadDir(sessionA, threadB), ".git")+"\n")
			}
			before := readFile(t, indexPath)
			rebuilt, err := rebuildWithTicket(ctx, sessionA, threadA, m)
			if before != readFile(t, indexPath) || readFile(t, file) != "working version" {
				t.Fatal("rebuild changed the original index or worktree file")
			}
			if damage == "wrong backlink" || damage == "unlinked wrong backlink" {
				if !errors.Is(err, ErrUnsafeContent) {
					t.Fatalf("wrong backlink must be rejected: %v", err)
				}
				return
			}
			if damage == "invalid index" {
				if err == nil {
					t.Fatal("invalid index was accepted")
				}
				status, inspectErr := m.Inspect(ctx, sessionA, threadA)
				if inspectErr != nil || status.Reason != "THREAD_BRANCH_MISSING" {
					t.Fatalf("failed rebuild unexpectedly moved the branch: %+v, %v", status, inspectErr)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if damage == "missing branch" {
				admins, err := os.ReadDir(filepath.Dir(admin))
				if err != nil {
					t.Fatal(err)
				}
				if len(admins) != 1 || admins[0].Name() != filepath.Base(admin) {
					t.Fatalf("rebuild did not reuse the only worktree admin: %v", admins)
				}
			}
			if got := gitRaw(t, wt, "show", ":f.txt"); got != "staged version" {
				t.Fatalf("rebound index does not point to original staged content: %q", got)
			}
			if got := gitRaw(t, wt, "rev-list", "--parents", "-n", "1", "HEAD"); got != rebuilt.Commit {
				t.Fatalf("baseline must be parentless: %s", got)
			}
			if got := gitRaw(t, wt, "show", "HEAD:f.txt"); got != "working version" {
				t.Fatalf("baseline did not capture worktree: %q", got)
			}
		})
	}
}

func TestRebuildRecoversSiblingWithMissingAdmin(t *testing.T) {
	for _, damage := range []string{"only admin missing", "repo missing", "repo quarantined with failed first rebuild"} {
		t.Run(damage, func(t *testing.T) {
			if damage == "repo quarantined with failed first rebuild" && runtime.GOOS == "windows" {
				t.Skip("shell wrapper test is Unix-specific")
			}
			m, root := testManager(t)
			ctx := context.Background()
			a := prepareThread(t, m, sessionA, threadA)
			b, err := m.ForkThread(ctx, sessionA, threadB, a.Commit)
			if err != nil {
				t.Fatal(err)
			}
			oldAdmin, err := m.managedAdminDir(sessionA, b.Directory)
			if err != nil {
				t.Fatal(err)
			}
			writeFile(t, filepath.Join(b.Directory, "f.txt"), "staged B")
			gitRaw(t, b.Directory, "add", "f.txt")
			writeFile(t, filepath.Join(a.Directory, "f.txt"), "working A")
			writeFile(t, filepath.Join(b.Directory, "f.txt"), "working B")
			bare := m.repoDir(sessionA)
			bGitfile := readFile(t, filepath.Join(b.Directory, ".git"))
			oldIndex := readFile(t, filepath.Join(oldAdmin, "index"))
			switch damage {
			case "only admin missing":
				err = os.Rename(oldAdmin, filepath.Join(shortTempDir(t), "admin"))
			case "repo missing":
				err = os.Rename(bare, filepath.Join(shortTempDir(t), "repo.git"))
			case "repo quarantined with failed first rebuild":
				gitRaw(t, "", "--git-dir="+bare, "config", "core.hooksPath", "unused")
				git, err := exec.LookPath("git")
				if err != nil {
					t.Fatal(err)
				}
				wrapper := filepath.Join(t.TempDir(), "git-fail-init-config")
				writeFile(t, wrapper, "#!/bin/sh\ncase \"$*\" in *'core.longpaths true'*) exit 42;; esac\nexec \""+git+"\" \"$@\"\n")
				if err := os.Chmod(wrapper, 0o700); err != nil {
					t.Fatal(err)
				}
				faulty, err := newManagerWithGit(root, wrapper)
				if err != nil {
					t.Fatal(err)
				}
				if _, err := rebuildWithTicket(ctx, sessionA, threadA, faulty); !isExitCode(err, 42) {
					t.Fatalf("expected injected initialization failure after quarantine: %v", err)
				}
				if _, err := os.Lstat(bare); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("failed initialization left a published repository: %v", err)
				}
			}
			if err != nil {
				t.Fatal(err)
			}
			aCommit := a.Commit
			if damage != "only admin missing" {
				result, err := rebuildWithTicket(ctx, sessionA, threadA, m)
				if err != nil {
					t.Fatal(err)
				}
				aCommit = result.Commit
			}
			if got := readFile(t, filepath.Join(b.Directory, ".git")); got != bGitfile {
				t.Fatal("rebuilding A changed B's gitfile")
			}
			status, err := m.Inspect(ctx, sessionA, threadB)
			if err != nil || status.Reason != "WORKTREE_GIT_FILE_MISSING" {
				t.Fatalf("B's missing registration must remain rebuildable: %+v, %v", status, err)
			}
			if _, err := rebuildWithTicket(ctx, sessionA, threadB, m); err != nil {
				t.Fatal(err)
			}
			if gitRaw(t, b.Directory, "show", ":f.txt") != "working B" || gitRaw(t, b.Directory, "show", "HEAD:f.txt") != "working B" {
				t.Fatal("B fallback must use only working files in new baseline and index")
			}
			if gitRaw(t, a.Directory, "rev-parse", "HEAD") != aCommit || readFile(t, filepath.Join(a.Directory, "f.txt")) != "working A" {
				t.Fatal("rebuilding B changed A")
			}
			if damage == "repo quarantined with failed first rebuild" {
				backups, err := filepath.Glob(filepath.Join(m.sessionDir(sessionA), "quarantine", "repo.git-*"))
				if err != nil || len(backups) != 1 {
					t.Fatalf("expected one quarantined object store: %v, %v", backups, err)
				}
				admin := filepath.Join(backups[0], "worktrees", filepath.Base(oldAdmin))
				if readFile(t, filepath.Join(admin, "index")) != oldIndex {
					t.Fatal("quarantined B index changed")
				}
				if got := gitRaw(t, "", "--git-dir="+admin, "show", ":f.txt"); got != "staged B" {
					t.Fatalf("staged-only blob cannot be recovered from quarantine: %q", got)
				}
			}
		})
	}
}
