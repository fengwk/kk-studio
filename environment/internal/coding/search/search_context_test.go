package search

import (
	"context"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func TestNoFilesReadAfterLimit(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "a.txt"), []byte("x\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "b.txt"), []byte("x\n"), 0600); err != nil {
		t.Fatal(err)
	}
	var readPaths []string
	reader := func(ctx context.Context, path string) ([]byte, func(), bool, error) {
		readPaths = append(readPaths, filepath.Base(path))
		return readPooledContext(ctx, path)
	}
	outcome, err := grepContextWithReader(context.Background(), root, "x", true, false, "", 1, reader)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(readPaths, []string{"a.txt"}) {
		t.Fatalf("read paths=%v", readPaths)
	}
	if !reflect.DeepEqual(outcome.Results, []string{"a.txt:1:x"}) || !outcome.LimitReached || outcome.Incomplete {
		t.Fatalf("outcome=%#v", outcome)
	}
}

// The limit notice is emitted at N without reading another file to look for N+1.
func TestGrepExactLimitReportsLimitReached(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "a.txt"), []byte("x\nx\n"), 0600); err != nil {
		t.Fatal(err)
	}
	outcome, err := GrepContextWithReadLease(context.Background(), root, "x", true, false, "", 2, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(outcome.Results, []string{"a.txt:1:x", "a.txt:2:x"}) || !outcome.LimitReached || outcome.Incomplete {
		t.Fatalf("outcome=%#v", outcome)
	}
}

// Deadline checks stop pooled reads before requesting the next chunk.
func TestReadPooledReaderStopsAtDeadlineChunkBoundary(t *testing.T) {
	ctx := &deadlineAfterFirstCheckContext{Context: context.Background()}
	reader := &deadlineChunkReader{}
	closeCalls := 0
	data, release, timedOut, err := readPooledReader(ctx, reader, func() error {
		closeCalls++
		return nil
	})
	defer release()
	if err != nil || !timedOut || string(data) != "partial" || reader.reads != 1 || closeCalls != 1 {
		t.Fatalf("data=%q timeout=%v reads=%d closes=%d err=%v", data, timedOut, reader.reads, closeCalls, err)
	}
}

type deadlineAfterFirstCheckContext struct {
	context.Context
	checks int
}

func (ctx *deadlineAfterFirstCheckContext) Err() error {
	ctx.checks++
	if ctx.checks > 1 {
		return context.DeadlineExceeded
	}
	return nil
}

type deadlineChunkReader struct{ reads int }

func (reader *deadlineChunkReader) Read(p []byte) (int, error) {
	reader.reads++
	if reader.reads == 1 {
		return copy(p, "partial"), nil
	}
	return copy(p, "must not read"), nil
}

func TestFindContextReturnsPartialOnDeadlineAndCancellationError(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "a.txt"), []byte("x"), 0600); err != nil {
		t.Fatal(err)
	}
	deadline, cancelDeadline := context.WithDeadline(context.Background(), time.Unix(1, 0))
	defer cancelDeadline()
	outcome, err := FindContext(deadline, root, "", 0)
	if err != nil || !outcome.Incomplete || outcome.StopReason != "TIMED_OUT" || len(outcome.Results) != 0 {
		t.Fatalf("outcome=%#v err=%v", outcome, err)
	}
	cancelled, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := FindContext(cancelled, root, "", 0); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancellation error=%v", err)
	}
}

// Find preserves path-access failures for the capability summary.
func TestFindCollectsUnreadablePathsAsSkipped(t *testing.T) {
	root := t.TempDir()
	blocked := filepath.Join(root, "blocked")
	if err := os.Mkdir(blocked, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "readable.txt"), []byte("x"), 0600); err != nil {
		t.Fatal(err)
	}
	reader := func(ctx context.Context, dirPath string, onBatch func([]fs.DirEntry) error) error {
		if filepath.Base(dirPath) == "blocked" {
			return os.ErrPermission
		}
		return defaultDirReader(ctx, dirPath, onBatch)
	}
	var files []string
	result, err := findStreamWithReader(context.Background(), root, "", 0, reader, func(rel string) error {
		files = append(files, rel)
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(files, []string{"readable.txt"}) || !reflect.DeepEqual(result.Skipped, []string{"blocked"}) || result.SkippedCount != 1 {
		t.Fatalf("find result=%#v files=%v", result, files)
	}
}

func TestSearchTimeoutPreservesCurrentFilePartialAndStopsScheduling(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "a.txt"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "b.txt"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var readPaths []string
	reader := func(_ context.Context, path string) ([]byte, func(), bool, error) {
		readPaths = append(readPaths, filepath.Base(path))
		return []byte("match line\n"), func() {}, true, nil
	}
	outcome, err := grepContextWithReader(ctx, root, "match", true, false, "", 10, reader)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(outcome.Results, []string{"a.txt:1:match line"}) || outcome.StopReason != "TIMED_OUT" || !outcome.Incomplete {
		t.Fatalf("outcome=%#v", outcome)
	}
	if !reflect.DeepEqual(readPaths, []string{"a.txt"}) {
		t.Fatalf("read paths=%v", readPaths)
	}
}
