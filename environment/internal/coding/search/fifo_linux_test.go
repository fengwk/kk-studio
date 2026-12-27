package search

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestSearchFIFOWithoutWriter(t *testing.T) {
	root := t.TempDir()
	pipes := []string{".gitignore", "pipe"}
	for _, name := range pipes {
		path := filepath.Join(root, name)
		if err := syscall.Mkfifo(path, 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := GrepContextWithReadLease(t.Context(), path, "target", true, false, "", 10, nil); !errors.Is(err, ErrNotRegular) {
			t.Fatalf("direct grep: %v", err)
		}
		if _, err := readBoundedFile(path, maxGitPointerFileBytes); !errors.Is(err, ErrNotRegular) {
			t.Fatalf("metadata: %v", err)
		}
	}
	data := strings.Repeat("normal line\n", 100000) + "target\n"
	if err := os.WriteFile(filepath.Join(root, "text"), []byte(data), 0600); err != nil {
		t.Fatal(err)
	}
	check := func(out SearchOutcome, err error) {
		t.Helper()
		if err != nil || out.ResultCount != 1 || out.SkippedCount != 2 || !slices.Equal(out.Skipped, pipes) {
			t.Fatalf("outcome=%+v err=%v", out, err)
		}
	}
	check(FindContext(t.Context(), root, "*", 10))
	leases, releases := 0, 0
	check(GrepContextWithReadLease(t.Context(), root, "target", true, false, "", 10, func(string) (func(), error) {
		leases++
		return func() { releases++ }, nil
	}))
	if leases != 1 || releases != 1 {
		t.Fatalf("leases=%d releases=%d", leases, releases)
	}
}

func TestExcludeSymlinkToFIFOIsNonblocking(t *testing.T) {
	root := t.TempDir()
	makeSearchTestGitDir(t, filepath.Join(root, ".git"))
	fifo := filepath.Join(t.TempDir(), "fifo")
	if err := syscall.Mkfifo(fifo, 0o600); err != nil {
		t.Fatal(err)
	}
	exclude := filepath.Join(root, ".git", "info", "exclude")
	_ = os.Remove(exclude)
	if err := os.Symlink(fifo, exclude); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "visible.txt"), []byte("target\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	start := time.Now()
	out, err := FindContext(ctx, root, "*.txt", 10)
	if err != nil || time.Since(start) > time.Second || len(out.Results) != 1 || out.Results[0] != "visible.txt" {
		t.Fatalf("exclude FIFO symlink blocked or failed: out=%+v err=%v elapsed=%v", out, err, time.Since(start))
	}
}

func TestGrepFIFOSwapAfterDiscovery(t *testing.T) {
	for _, tc := range []struct {
		name, pattern     string
		directory, cancel bool
	}{
		{"direct", "x", false, false},
		{"multiline", "x\ny", false, false},
		{"walk", "x", true, false},
		{"cancel", "x\ny", true, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			dir := t.TempDir()
			path := filepath.Join(dir, "file")
			if err := os.WriteFile(path, nil, 0600); err != nil {
				t.Fatal(err)
			}
			root := path
			if tc.directory {
				root = dir
			}
			releases := 0
			out, err := GrepContextWithReadLease(ctx, root, tc.pattern, true, false, "", 10, func(string) (func(), error) {
				if err := os.Remove(path); err != nil {
					t.Fatal(err)
				}
				if err := syscall.Mkfifo(path, 0600); err != nil {
					t.Fatal(err)
				}
				if tc.cancel {
					cancel()
				}
				return func() { releases++ }, nil
			})
			wantErr := ErrNotRegular
			if tc.cancel {
				wantErr = context.Canceled
			} else if tc.directory {
				wantErr = nil
				if out.SkippedCount != 1 || !slices.Equal(out.Skipped, []string{"file"}) {
					t.Fatalf("outcome=%+v", out)
				}
			}
			if !errors.Is(err, wantErr) || releases != 1 {
				t.Fatalf("err=%v releases=%d", err, releases)
			}
			// A nonblocking writer succeeds only if a reader leaked.
			if f, err := os.OpenFile(path, os.O_WRONLY|syscall.O_NONBLOCK, 0); !errors.Is(err, syscall.ENXIO) {
				if f != nil {
					f.Close()
				}
				t.Fatalf("writer open: %v, want ENXIO", err)
			}
		})
	}
}
