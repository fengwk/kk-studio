//go:build linux || darwin

package card

import (
	"os"
	"path/filepath"
	"testing"
)

func TestVerifyPrivateRejectsPermissiveUnixModes(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "card")
	if err := makePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(dir, 0755); err != nil {
		t.Fatal(err)
	}
	if err := verifyPrivate(dir, true); err == nil {
		t.Fatal("verifyPrivate accepted a directory accessible to other users")
	}

	file := filepath.Join(t.TempDir(), "token")
	if err := os.WriteFile(file, []byte(testBindToken), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(file, 0644); err != nil {
		t.Fatal(err)
	}
	if err := verifyPrivate(file, false); err == nil {
		t.Fatal("verifyPrivate accepted a file accessible to other users")
	}
}
