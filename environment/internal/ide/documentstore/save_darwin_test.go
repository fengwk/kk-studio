package documentstore

import (
	"context"
	"os"
	"os/exec"
	"testing"
)

func TestSaveRefusesDarwinACL(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "draft", nil)
	if output, err := exec.Command("/bin/chmod", "+a", "everyone deny delete", path).CombinedOutput(); err != nil {
		t.Fatalf("set ACL: %v: %s", err, output)
	}
	t.Cleanup(func() { _ = exec.Command("/bin/chmod", "-N", path).Run() })
	_, err := s.Save(context.Background(), path, d.Revision)
	requireError(t, err, ErrUnsafeSave)
	got := must(t, func() ([]byte, error) { return os.ReadFile(path) })
	if string(got) != string(d.Base) || !open(t, restart(t, s, dir), path).Dirty {
		t.Fatal("unsafe save changed disk or lost draft")
	}
}
