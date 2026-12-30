package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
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
