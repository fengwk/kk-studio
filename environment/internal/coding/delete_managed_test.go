package coding

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/workspace"
)

func TestDeleteManaged(t *testing.T) {
	root := t.TempDir()
	m, err := workspace.NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	p := Provider{Workspaces: m}
	var a, b workspaceStatusView
	wsOK(t, wsCall(t, p, map[string]any{"op": "PREPARE", "sessionId": wsSessionID, "threadId": wsThreadA}), &a)
	wsOK(t, wsCall(t, p, map[string]any{"op": "FORK", "sessionId": wsSessionID, "threadId": wsThreadB, "commit": *a.Commit}), &b)
	args := map[string]any{"op": "DELETE_MANAGED", "sessionId": wsSessionID, "threadId": wsThreadA, "lastSession": false}
	retain := func() {
		t.Helper()
		wsCode(t, wsCall(t, p, args))
		for _, dir := range []string{a.Directory, b.Directory} {
			if _, err := os.Stat(filepath.Join(dir, ".git")); err != nil {
				t.Fatal(err)
			}
		}
	}
	retain() // no IDE guard
	busy := true
	m.GuardDeletion = func() (func(), bool) { return func() {}, !busy }
	retain()
	busy = false
	args["lastSession"] = true
	retain() // another public worktree still shares the repository
	args["lastSession"] = false
	for k, v := range map[string]any{"path": b.Directory, "mode": "EXISTING"} {
		args[k] = v
		retain()
		delete(args, k)
	}
	args["lastSession"] = nil
	retain()
	args["lastSession"] = false
	file := filepath.Join(a.Directory, "draft")
	if err := os.WriteFile(file, []byte("dirty"), 0600); err != nil {
		t.Fatal(err)
	}
	retain()
	if err := os.Remove(file); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(b.Directory, file); err == nil {
		retain()
		if err := os.Remove(file); err != nil {
			t.Fatal(err)
		}
	}
	marker := a.Directory + ".managed.json"
	if err := os.Rename(marker, marker+".saved"); err != nil {
		t.Fatal(err)
	}
	retain()
	if err := os.Rename(marker+".saved", marker); err != nil {
		t.Fatal(err)
	}
	remove := func(path string) {
		t.Helper()
		for range 2 {
			wsOK(t, wsCall(t, p, args), &struct{}{})
			if _, err := os.Lstat(path); !os.IsNotExist(err) {
				t.Fatalf("not removed: %v", err)
			}
		}
	}
	remove(a.Directory)
	var status workspaceStatusView
	wsOK(t, wsCall(t, p, map[string]any{"op": "INSPECT", "sessionId": wsSessionID, "threadId": wsThreadB}), &status)
	if status.Commit == nil || *status.Commit != *b.Commit {
		t.Fatal("fork damaged")
	}
	args["lastSession"] = true
	args["threadId"] = wsThreadB
	session := filepath.Join(root, wsSessionID)
	unknown := filepath.Join(session, "unconfirmed")
	if err := os.Mkdir(unknown, 0700); err != nil {
		t.Fatal(err)
	}
	if code := wsCode(t, wsCall(t, p, args)); code != "WORKSPACE_CLEANUP_UNCONFIRMED" {
		t.Fatal(code)
	}
	if err := os.Remove(unknown); err != nil {
		t.Fatal(err)
	}
	remove(session)
}
