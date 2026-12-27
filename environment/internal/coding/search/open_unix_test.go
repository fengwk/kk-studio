//go:build unix

package search

import (
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func TestOpenGuardsRejectSymlinkSwaps(t *testing.T) {
	root := t.TempDir()
	outsideDir := t.TempDir()
	outsideFile := filepath.Join(outsideDir, "outside.txt")
	if err := os.WriteFile(outsideFile, []byte("secret-needle\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	linkFile := filepath.Join(root, "link.txt")
	linkDir := filepath.Join(root, "linkdir")
	if err := os.Symlink(outsideFile, linkFile); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideDir, linkDir); err != nil {
		t.Fatal(err)
	}
	if f, _, err := openRegular(linkFile); err == nil {
		f.Close()
		t.Fatal("openRegular followed a symlink")
	}
	if err := defaultDirReader(t.Context(), linkDir, func([]fs.DirEntry) error { return nil }); err == nil {
		t.Fatal("defaultDirReader followed a directory symlink")
	}

	for _, multiline := range []bool{false, true} {
		root := t.TempDir()
		pattern := "secret"
		if multiline {
			pattern = "secret\nneedle"
		}
		outsideMultiline := filepath.Join(outsideDir, "multi.txt")
		if err := os.WriteFile(outsideMultiline, []byte("secret\nneedle\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		targetName := "victim.txt"
		target := filepath.Join(root, targetName)
		if err := os.WriteFile(target, []byte("original\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		swapped := false
		out, err := GrepContextWithReadLease(t.Context(), root, pattern, false, false, "", 10, func(p string) (func(), error) {
			if !swapped && filepath.Base(p) == targetName {
				swapped = true
				if err := os.Remove(target); err != nil {
					t.Fatal(err)
				}
				source := outsideFile
				if multiline {
					source = outsideMultiline
				}
				if err := os.Symlink(source, target); err != nil {
					t.Fatal(err)
				}
			}
			return func() {}, nil
		})
		if err != nil || out.ResultCount != 0 || out.SkippedCount != 1 || !slices.Equal(out.Skipped, []string{targetName}) {
			t.Fatalf("multiline=%v symlink swap searched or miscounted: out=%+v err=%v", multiline, out, err)
		}
	}
}
