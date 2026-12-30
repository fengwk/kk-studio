package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func faultGit(t *testing.T, root, pattern, action string) *Manager {
	t.Helper()
	if runtime.GOOS == "windows" {
		t.Skip("Unix Git wrapper")
	}
	git, err := exec.LookPath("git")
	if err != nil {
		t.Fatal(err)
	}
	wrapper := filepath.Join(shortTempDir(t), "git-wrapper")
	writeFile(t, wrapper, fmt.Sprintf("#!/bin/sh\nset -e\ngit=%q\ncase \"$*\" in *'%s'*) %s;; esac\nexec \"$git\" \"$@\"\n", git, pattern, action))
	if err := os.Chmod(wrapper, 0700); err != nil {
		t.Fatal(err)
	}
	m, err := newManagerWithGit(root, wrapper)
	if err != nil {
		t.Fatal(err)
	}
	return m
}

func TestForkAddFailure(t *testing.T) {
	for _, partial := range []bool{false, true} {
		t.Run(fmt.Sprint(partial), func(t *testing.T) {
			m, root := testManager(t)
			ctx := context.Background()
			base := prepareThread(t, m, sessionA, threadA).Commit
			wt := m.threadDir(sessionA, threadB)
			action := "exit 42"
			if partial {
				action = fmt.Sprintf("mkdir %q; echo keep > %q; exit 42", wt, filepath.Join(wt, "user"))
			}
			faulty := faultGit(t, root, "worktree add", action)
			if _, err := faulty.ForkThread(ctx, sessionA, threadB, base); err == nil {
				t.Fatal("add did not fail")
			}
			status, err := m.ForkThread(ctx, sessionA, threadB, base)
			if partial {
				if err == nil || readFile(t, filepath.Join(wt, "user")) != "keep\n" {
					t.Fatal("partial worktree not protected")
				}
				return
			}
			if err != nil || status.Commit != base {
				t.Fatalf("retry failed: %v", err)
			}
		})
	}
}

func TestForkAddFailurePreservesReplacementMarker(t *testing.T) {
	m, root := testManager(t)
	base := prepareThread(t, m, sessionA, threadA).Commit
	owner := m.threadOwnerPath(sessionA, threadB)
	faulty := faultGit(t, root, "worktree add", fmt.Sprintf(`marker=%q; cp "$marker" "$marker.copy"; rm "$marker"; cp "$marker.copy" "$marker"; exit 42`, owner))
	if _, err := faulty.ForkThread(context.Background(), sessionA, threadB, base); err == nil {
		t.Fatal("expected add failure")
	}
	if readFile(t, owner) != readFile(t, owner+".copy") {
		t.Fatal("replacement marker changed")
	}
}

func TestRebuildPublicationFailure(t *testing.T) {
	for _, damage := range []string{"locked branch", "link collision", "unlinked collision", "missing index collision"} {
		t.Run(damage, func(t *testing.T) {
			m, root := testManager(t)
			ctx := context.Background()
			initial := prepareThread(t, m, sessionA, threadA)
			wt := initial.Directory
			admin, err := m.managedAdminDir(sessionA, wt)
			if err != nil {
				t.Fatal(err)
			}
			index := filepath.Join(admin, "index")
			link := filepath.Join(wt, ".git")
			lock := filepath.Join(m.repoDir(sessionA), branchRef(threadA)+".lock")
			writeFile(t, filepath.Join(wt, "user"), "keep")
			if err := os.Remove(link); err != nil {
				t.Fatal(err)
			}
			faulty := m
			missingIndex := damage == "locked branch" || damage == "missing index collision"
			if missingIndex {
				if err := os.Remove(index); err != nil {
					t.Fatal(err)
				}
			}
			if damage == "locked branch" {
				writeFile(t, lock, "held")
			} else {
				if damage == "link collision" {
					if err := os.RemoveAll(admin); err != nil {
						t.Fatal(err)
					}
				}
				faulty = faultGit(t, root, "update-ref "+branchRef(threadA), fmt.Sprintf(`"$git" "$@"; echo other > %q; exit 0`, link))
			}
			if _, err := rebuildWithTicket(ctx, sessionA, threadA, faulty); err == nil {
				t.Fatal("expected publication failure")
			}
			if got := gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "rev-parse", branchRef(threadA)); got != initial.Commit {
				t.Error("failed publication moved branch")
			}
			if missingIndex {
				if _, err := os.Lstat(index); !errors.Is(err, os.ErrNotExist) {
					t.Error("new index survived failed publication")
				}
			}
			if damage == "locked branch" {
				if err := os.Remove(lock); err != nil {
					t.Fatal(err)
				}
			} else {
				if readFile(t, link) != "other\n" {
					t.Fatal("overwrote other link")
				}
				if err := os.Remove(link); err != nil {
					t.Fatal(err)
				}
			}
			if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); err != nil {
				t.Fatal(err)
			}
			if readFile(t, filepath.Join(wt, "user")) != "keep" || gitRaw(t, wt, "show", "HEAD:user") != "keep" {
				t.Fatal("lost user content")
			}
		})
	}
}

func TestRebuildLostReceipt(t *testing.T) {
	for _, mode := range []string{"reuse", "rebind", "foreign"} {
		t.Run(mode, func(t *testing.T) {
			m, root := testManager(t)
			ctx := context.Background()
			initial := prepareThread(t, m, sessionA, threadA)
			wt := initial.Directory
			writeFile(t, filepath.Join(wt, "file"), "user")
			admin, err := m.managedAdminDir(sessionA, wt)
			if err != nil {
				t.Fatal(err)
			}
			link := filepath.Join(wt, ".git")
			if err := os.Remove(link); err != nil {
				t.Fatal(err)
			}
			if mode == "rebind" {
				if err := os.RemoveAll(admin); err != nil {
					t.Fatal(err)
				}
			}
			branch := branchRef(threadA)
			repo := "--git-dir=" + m.repoDir(sessionA)
			action := `"$git" "$@"; `
			want := initial.Commit
			if mode == "foreign" {
				tree := gitRaw(t, "", repo, "rev-parse", want+"^{tree}")
				want, err = m.commitTree(ctx, sessionA, tree, want, "another writer")
				if err != nil {
					t.Fatal(err)
				}
				action += fmt.Sprintf(`"$git" %q update-ref %q %q; `, repo, branch, want)
			}
			faulty := faultGit(t, root, "update-ref "+branch, action+"exit 42")
			_, err = rebuildWithTicket(ctx, sessionA, threadA, faulty)
			if err == nil || mode == "foreign" && !errors.Is(err, ErrWorkspaceUnhealthy) {
				t.Errorf("unexpected receipt error: %v", err)
			}
			if gitRaw(t, "", repo, "rev-parse", branch) != want {
				t.Error("lost receipt left wrong branch")
			}
			if _, err := os.Lstat(link); !errors.Is(err, os.ErrNotExist) || readFile(t, filepath.Join(wt, "file")) != "user" {
				t.Fatal("changed worktree")
			}
			if mode != "foreign" {
				if _, err := rebuildWithTicket(ctx, sessionA, threadA, m); err != nil {
					t.Fatal(err)
				}
			}
		})
	}
}

func TestSnapshotPendingRecovery(t *testing.T) {
	for _, mode := range []string{"lost receipt", "rollback blocked", "completion blocked"} {
		t.Run(mode, func(t *testing.T) {
			m, root := testManager(t)
			ctx := context.Background()
			wt := prepareThread(t, m, sessionA, threadA).Directory
			writeFile(t, filepath.Join(wt, "clean"), "old")
			mustSnapshot(t, m, sessionA, threadA, "base")
			writeFile(t, filepath.Join(wt, "clean"), "new")
			admin, err := m.managedAdminDir(sessionA, wt)
			if err != nil {
				t.Fatal(err)
			}
			pending := fmt.Sprintf("refs/kk-studio/index-pending/%d", threadA)
			lock := filepath.Join(admin, "index.lock")
			branchLock := filepath.Join(m.repoDir(sessionA), branchRef(threadA)+".lock")
			action := `"$git" "$@"; `
			switch mode {
			case "lost receipt":
				action += "exit 42"
			case "rollback blocked":
				action += fmt.Sprintf(`rm %q; echo other > %q; echo held > %q; exit 0`, lock, lock, branchLock)
			case "completion blocked":
				p := filepath.Join(m.repoDir(sessionA), pending+".lock")
				action += fmt.Sprintf(`mkdir -p %q; echo held > %q; exit 0`, filepath.Dir(p), p)
			}
			faulty := faultGit(t, root, "update-ref --stdin", action)
			if _, err := faulty.Snapshot(ctx, sessionA, threadA, "retry"); !errors.Is(err, ErrWorkspaceUnhealthy) {
				t.Errorf("expected recovery error: %v", err)
			}
			head := gitRaw(t, wt, "rev-parse", "HEAD")
			if gitRaw(t, wt, "show", "HEAD:clean") != "new" || gitRaw(t, wt, "rev-parse", snapshotRef(threadA, "retry")) != head {
				t.Fatal("fixture did not publish refs")
			}
			if got, ok, err := m.optionalRef(ctx, sessionA, pending); err != nil || !ok || got != head {
				t.Error("no pending ref for published commit")
			}
			if mode == "rollback blocked" {
				for _, p := range []string{lock, branchLock} {
					if readFile(t, p) == "" {
						t.Fatal("lost foreign lock")
					}
					if err := os.Remove(p); err != nil {
						t.Fatal(err)
					}
				}
			}
			if mode == "completion blocked" {
				p := filepath.Join(m.repoDir(sessionA), pending+".lock")
				if readFile(t, p) != "held\n" {
					t.Fatal("lost pending lock")
				}
				if err := os.Remove(p); err != nil {
					t.Fatal(err)
				}
			}
			want := "old"
			if mode == "completion blocked" {
				want = "new"
			}
			if gitRaw(t, wt, "show", ":clean") != want {
				t.Fatal("unexpected index state")
			}
			writeFile(t, filepath.Join(wt, "clean"), "later staged")
			gitRaw(t, wt, "add", "clean")
			writeFile(t, filepath.Join(wt, "clean"), "later work")
			restarted, err := NewManager(root)
			if err != nil {
				t.Fatal(err)
			}
			for _, key := range []string{"retry", "different"} {
				if _, err := restarted.Snapshot(ctx, sessionA, threadA, key); !errors.Is(err, ErrWorkspaceUnhealthy) {
					t.Errorf("pending snapshot accepted after restart: %v", err)
				}
			}
			if status, err := restarted.Inspect(ctx, sessionA, threadA); err != nil || status.Healthy || rebuildableInspectionStatus(status.Reason) {
				t.Error("inspection allowed pending operation")
			}
			if gitRaw(t, wt, "show", ":clean") != "later staged" || readFile(t, filepath.Join(wt, "clean")) != "later work" || gitRaw(t, wt, "rev-parse", "HEAD") != head {
				t.Fatal("retry changed user state")
			}
			// Operator verified the user's newer staging and explicitly accepts it.
			input := fmt.Sprintf("verify %s %s\nverify %s %s\ndelete %s %s\n", branchRef(threadA), head, snapshotRef(threadA, "retry"), head, pending, head)
			if _, err := m.runGit(ctx, m.root, nil, strings.NewReader(input), 4096, m.bareArgs(sessionA, "update-ref", "--no-deref", "--stdin")...); err != nil {
				t.Fatal(err)
			}
			if result := mustSnapshot(t, restarted, sessionA, threadA, "retry"); !result.ReusedOperation || result.Commit != head || gitRaw(t, wt, "show", ":clean") != "later staged" {
				t.Fatal("confirmed recovery changed staged content or operation")
			}
		})
	}
}

func TestSnapshotReplayLeavesRefLocksAlone(t *testing.T) {
	m, _ := testManager(t)
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "file"), "new")
	first := mustSnapshot(t, m, sessionA, threadA, "done")
	for _, ref := range []string{snapshotRef(threadA, "done"), pendingIndexRef(threadA)} {
		lock := filepath.Join(m.repoDir(sessionA), ref+".lock")
		writeFile(t, lock, "held")
		got, err := m.Snapshot(context.Background(), sessionA, threadA, "done")
		if err != nil || !got.ReusedOperation || got.Commit != first.Commit {
			t.Errorf("read-only replay blocked by %s.lock: %v", ref, err)
		}
		if readFile(t, lock) != "held" {
			t.Fatal("foreign lock changed")
		}
		if err := os.Remove(lock); err != nil {
			t.Fatal(err)
		}
	}
}

func TestSnapshotReplayDuringRollback(t *testing.T) {
	m, root := testManager(t)
	ctx := context.Background()
	wt := prepareThread(t, m, sessionA, threadA).Directory
	base := gitRaw(t, wt, "rev-parse", "HEAD")
	writeFile(t, filepath.Join(wt, "file"), "new")
	lost := faultGit(t, root, "update-ref --stdin", `"$git" "$@"; exit 42`)
	if _, err := lost.Snapshot(ctx, sessionA, threadA, "retry"); !errors.Is(err, ErrWorkspaceUnhealthy) {
		t.Fatal(err)
	}
	op := snapshotRef(threadA, "retry")
	commit := gitRaw(t, wt, "rev-parse", op)
	input := fmt.Sprintf("update %s %s %s\ndelete %s %s\ndelete %s %s\n", branchRef(threadA), base, commit, op, commit, pendingIndexRef(threadA), commit)
	// Finish another manager's rollback after the reader has observed opRef.
	reader := faultGit(t, root, "--quiet "+op, fmt.Sprintf(`"$git" "$@"; printf '%%s' '%s' | "$git" %q update-ref --no-deref --stdin; exit 0`, input, "--git-dir="+m.repoDir(sessionA)))
	if _, err := reader.Snapshot(ctx, sessionA, threadA, "retry"); err == nil {
		t.Error("replayed a rolled-back operation")
	}
	if gitRaw(t, wt, "rev-parse", "HEAD") != base {
		t.Fatal("rollback did not run")
	}
}

func TestSnapshotIndexPublicationFailure(t *testing.T) {
	m, root := testManager(t)
	ctx := context.Background()
	wt := prepareThread(t, m, sessionA, threadA).Directory
	writeFile(t, filepath.Join(wt, "clean"), "old")
	base := mustSnapshot(t, m, sessionA, threadA, "base").Commit
	writeFile(t, filepath.Join(wt, "clean"), "new")
	writeFile(t, filepath.Join(wt, "user"), "staged")
	gitRaw(t, wt, "add", "user")
	writeFile(t, filepath.Join(wt, "user"), "working")
	admin, err := m.managedAdminDir(sessionA, wt)
	if err != nil {
		t.Fatal(err)
	}
	lock := filepath.Join(admin, "index.lock")
	faulty := faultGit(t, root, "update-ref --stdin", fmt.Sprintf(`"$git" "$@"; rm %q; echo other > %q; exit 0`, lock, lock))
	if _, err := faulty.Snapshot(ctx, sessionA, threadA, "retry"); err == nil {
		t.Fatal("expected sync failure")
	}
	if readFile(t, lock) != "other\n" {
		t.Fatal("lost replacement lock")
	}
	if err := os.Remove(lock); err != nil {
		t.Fatal(err)
	}
	if gitRaw(t, wt, "rev-parse", "HEAD") != base || gitRaw(t, wt, "show", ":clean") != "old" {
		t.Error("failed snapshot left inconsistent HEAD/index")
	}
	retry := mustSnapshot(t, m, sessionA, threadA, "retry")
	if retry.ReusedOperation || gitRaw(t, wt, "show", ":clean") != "new" || gitRaw(t, wt, "show", ":user") != "staged" {
		t.Error("retry masked incomplete sync or lost staged data")
	}
}
