package ide

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
)

func TestWorkspaceDeletionGuard(t *testing.T) {
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	cfg := config.DaemonConfig{DataDir: root}
	paths := IDEPathsFor(cfg)
	docs, err := newDocumentService(root, paths.IDEDir)
	if err != nil {
		t.Fatal(err)
	}
	s := &Service{cfg: cfg, paths: paths, documents: docs}
	check := func(want bool) {
		t.Helper()
		release, ok := s.GuardWorkspaceDeletion()
		if ok {
			release()
		}
		if ok != want {
			t.Fatalf("guard allowed=%v, want %v", ok, want)
		}
	}
	check(true)
	s.views = map[string]*viewRecord{"active": {}}
	check(false)
	clear(s.views)
	s.reservations = map[string]struct{}{"opening": {}}
	check(false)
	clear(s.reservations)
	for _, dir := range []string{paths.ViewsDir, recoveryDirectory(cfg)} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(dir, "orphan")
		if err := os.WriteFile(path, nil, 0600); err != nil {
			t.Fatal(err)
		}
		check(false)
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
	}
	check(true)
	file := filepath.Join(root, "workspaces", "1", "threads", "2", "file")
	if err := os.MkdirAll(filepath.Dir(file), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(file, []byte("disk"), 0600); err != nil {
		t.Fatal(err)
	}
	doc, err := docs.store.Open(file)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := docs.store.Update(t.Context(), file, doc.Revision, []byte("draft"), nil); err != nil {
		t.Fatal(err)
	}
	check(false)
}
