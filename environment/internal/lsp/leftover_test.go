package lsp

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestCleanupLeftoversOnlyManagedPackageTemps(t *testing.T) {
	store := t.TempDir()
	card := filepath.Join(store, "card")
	root := filepath.Join(card, "lsp")
	kept := []string{
		filepath.Join(store, "other", "lsp", ".install-1", "archive"),
		filepath.Join(root, "jdtls", "digest", "payload", ".uninstall-1", "file"),
		filepath.Join(root, ".install-", "file"),
		filepath.Join(root, ".uninstall-1-copy", "file"),
		filepath.Join(root, ".staging-1", "file"),
		filepath.Join(root, ".install-2"),
	}
	for _, path := range kept {
		writeFixture(t, path, []byte("keep"))
	}
	var stale []string
	for _, prefix := range []string{installPrefix, uninstallPrefix} {
		dir, err := os.MkdirTemp(root, prefix)
		if err != nil {
			t.Fatal(err)
		}
		writeFixture(t, filepath.Join(dir, "nested", "file"), nil)
		stale = append(stale, dir)
	}
	if err := CleanupLeftovers(card); err != nil {
		t.Fatal(err)
	}
	for _, path := range stale {
		if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
			t.Errorf("leftover %s: %v", path, err)
		}
	}
	for _, path := range kept {
		if body, err := os.ReadFile(path); err != nil || string(body) != "keep" {
			t.Errorf("expected %s unchanged: %v", path, err)
		}
	}
}

func TestCleanupLeftoversMissingOrInvalidRoot(t *testing.T) {
	card := t.TempDir()
	root := filepath.Join(card, "lsp")
	if err := CleanupLeftovers(card); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(root); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("missing root should stay absent: %v", err)
	}
	writeFixture(t, root, []byte("keep"))
	if err := CleanupLeftovers(card); err == nil {
		t.Fatal("accepted a file as the package root")
	}
	if body, err := os.ReadFile(root); err != nil || string(body) != "keep" {
		t.Fatalf("invalid root not preserved: %v", err)
	}
}

func TestCleanupLeftoversDoesNotFollowLinks(t *testing.T) {
	store := t.TempDir()
	card := filepath.Join(store, "card")
	root := filepath.Join(card, "lsp")
	outside := filepath.Join(store, "other", "lsp")
	marker := filepath.Join(outside, ".install-1", "archive")
	writeFixture(t, marker, nil)
	if err := os.Mkdir(card, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, root); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	if err := CleanupLeftovers(card); err == nil {
		t.Fatal("accepted a linked package root")
	}
	if err := os.Remove(root); err != nil {
		t.Fatal(err)
	}
	stage := filepath.Join(root, ".install-1")
	if err := os.MkdirAll(stage, 0700); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(root, ".uninstall-2")
	for _, path := range []string{link, filepath.Join(stage, "payload")} {
		if err := os.Symlink(outside, path); err != nil {
			t.Fatal(err)
		}
	}
	if err := CleanupLeftovers(card); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(stage); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("stage not removed: %v", err)
	}
	for _, path := range []string{link, marker} {
		if _, err := os.Lstat(path); err != nil {
			t.Error(err)
		}
	}
}
