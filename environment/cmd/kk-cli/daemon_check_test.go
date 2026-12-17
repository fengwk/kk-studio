package main

import (
	"context"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func TestDaemonCheckDoesNotCreateConfigurationCache(t *testing.T) {
	binary := buildCLIForTest(t)
	home := t.TempDir()
	if err := installLifecycleCard(home); err != nil {
		t.Fatal(err)
	}
	root := filepath.Join(home, ".kk-studio", "environments")
	before := snapshotCardTree(t, root)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	check := exec.CommandContext(ctx, binary, "daemon", "check", "Lifecycle", "--card-root", root)
	output, err := check.CombinedOutput()
	if err != nil {
		t.Fatalf("daemon check error = %v, output = %q", err, output)
	}
	if !reflect.DeepEqual(before, snapshotCardTree(t, root)) {
		t.Error("check modified the card tree")
	}
	for _, path := range []string{"configuration.json", "configuration-cache.json"} {
		if _, err := os.Stat(filepath.Join(root, "123e4567-e89b-42d3-a456-426614174000", path)); !os.IsNotExist(err) {
			t.Errorf("daemon check created obsolete configuration cache %q: %v", path, err)
		}
	}
}

type cardTreeEntry struct {
	mode     fs.FileMode
	modified time.Time
	contents []byte
}

func snapshotCardTree(t *testing.T, root string) map[string]cardTreeEntry {
	t.Helper()
	out := make(map[string]cardTreeEntry)
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		item := cardTreeEntry{mode: info.Mode(), modified: info.ModTime()}
		if !d.IsDir() {
			item.contents, err = os.ReadFile(path)
			if err != nil {
				return err
			}
		}
		out[path] = item
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return out
}
