//go:build windows

package native

import (
	"os"
	"path/filepath"
	"testing"
)

// Locking an existing private card must not rewrite its ACL and revoke access
// inherited by skill and staging descendants. Keep the strict root ACL check.
func TestWindowsDirectoryLockPreservesDescendantAccess(t *testing.T) {
	root := filepath.Join(t.TempDir(), "card")
	if err := EnsurePrivateDirectory(root); err != nil {
		t.Fatal(err)
	}
	child := filepath.Join(root, "skills", "one")
	if err := os.MkdirAll(child, 0700); err != nil {
		t.Fatal(err)
	}
	skill := filepath.Join(child, "SKILL.md")
	if err := os.WriteFile(skill, []byte("before"), 0600); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		lock, err := AcquireDirectoryLock(root, InstallLockFileName)
		if err != nil {
			t.Fatal(err)
		}
		if err := lock.Close(); err != nil {
			t.Fatal(err)
		}
		if err := verifyPrivateDirectory(root); err != nil {
			t.Fatal(err)
		}
		if err := verifyPrivateFile(filepath.Join(root, InstallLockFileName)); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(skill, []byte("after"), 0600); err != nil {
			t.Fatal(err)
		}
		staging := filepath.Join(child, "stage")
		if err := os.Mkdir(staging, 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.Remove(staging); err != nil {
			t.Fatal(err)
		}
	}
}
