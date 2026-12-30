package documentstore

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"testing"
)

func must[T any](t *testing.T, f func() (T, error)) T {
	t.Helper()
	v, err := f()
	requireError(t, err, nil)
	return v
}

func requireError(t *testing.T, err, expected error) {
	t.Helper()
	if !errors.Is(err, expected) {
		t.Fatalf("error = %v, want %v", err, expected)
	}
}

func fixture(t *testing.T, max int64) (*Store, string, string) {
	t.Helper()
	dir := must(t, func() (string, error) { return filepath.EvalSymlinks(t.TempDir()) })
	stateDir := filepath.Join(dir, "drafts")
	s := must(t, func() (*Store, error) { return New(stateDir, Limits{1024, max}) })
	path := filepath.Join(dir, "file.txt")
	requireError(t, os.WriteFile(path, []byte("\xef\xbb\xbfbase\r\n"), 0600), nil)
	return s, stateDir, path
}

func open(t *testing.T, s *Store, path string) Document {
	t.Helper()
	return must(t, func() (Document, error) { return s.Open(path) })
}

func update(t *testing.T, s *Store, d Document, text string, cp []byte) Document {
	t.Helper()
	return must(t, func() (Document, error) { return s.Update(context.Background(), d.Path, d.Revision, []byte(text), cp) })
}

func restart(t *testing.T, s *Store, dir string) *Store {
	t.Helper()
	return must(t, func() (*Store, error) { return New(dir, s.limits) })
}

func TestCancelledPublicationLeavesExistingState(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	draft := update(t, s, open(t, s, path), "draft", nil)
	file := filepath.Join(dir, stateName)
	before := must(t, func() ([]byte, error) { return os.ReadFile(file) })
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	// A cancellation observed after staging must not replace the committed state.
	requireError(t, s.publish(ctx, []byte("replacement")), context.Canceled)
	if after := must(t, func() ([]byte, error) { return os.ReadFile(file) }); !bytes.Equal(before, after) {
		t.Fatal("cancelled publication replaced the committed state")
	}
	if recovered := open(t, restart(t, s, dir), path); !bytes.Equal(draft.Draft, recovered.Draft) || recovered.Revision != draft.Revision {
		t.Fatal("cancelled publication lost the visible draft")
	}
}

func TestConcurrentUpdatesAndRecovery(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	orig := open(t, s, path)
	results := make(chan error, 2)
	var wg sync.WaitGroup
	for _, text := range []string{"one\r\n", "two\n"} {
		wg.Go(func() {
			_, err := s.Update(context.Background(), path, orig.Revision, []byte(text), []byte{0, 255})
			results <- err
		})
	}
	wg.Wait()
	close(results)
	var ok, stale int
	for err := range results {
		switch {
		case err == nil:
			ok++
		case errors.Is(err, ErrRevision):
			stale++
		default:
			t.Fatal(err)
		}
	}
	if ok != 1 || stale != 1 {
		t.Fatalf("success=%d stale=%d", ok, stale)
	}
	d := open(t, s, path)
	d.Base[0], d.Draft[0], d.Checkpoint[0] = 0, 0, 12
	s = restart(t, s, dir)
	paths := must(t, s.ListDirty)
	recovered := open(t, s, path)
	if len(paths) != 1 || paths[0] != path || !recovered.Dirty || recovered.Revision != d.Revision || string(recovered.Base) != "\xef\xbb\xbfbase\r\n" || (string(recovered.Draft) != "one\r\n" && string(recovered.Draft) != "two\n") || !bytes.Equal(recovered.Checkpoint, []byte{0, 255}) {
		t.Fatalf("incorrect recovery: %+v", recovered)
	}
	requireError(t, s.Discard(path, recovered.Revision), nil)
	reopened := open(t, restart(t, s, dir), path)
	if reopened.Dirty || reopened.Revision <= recovered.Revision {
		t.Fatal("discarded revision reused")
	}
}

func TestQuotaAndPublicationFailureDoNotAcknowledge(t *testing.T) {
	s, dir, path := fixture(t, 700)
	d := update(t, s, open(t, s, path), "first", nil)
	_, err := s.Update(context.Background(), path, d.Revision, []byte("second"), make([]byte, 650))
	requireError(t, err, ErrLimit)
	_, err = s.Update(context.Background(), path, d.Revision, []byte{255}, nil)
	requireError(t, err, ErrInvalidText)
	_, err = s.Update(context.Background(), path, d.Revision, make([]byte, 1025), nil)
	requireError(t, err, ErrLimit)
	restore := blockPublication(t, dir)
	_, err = s.Update(context.Background(), path, d.Revision, []byte("second"), nil)
	if err == nil {
		t.Fatal("publication unexpectedly succeeded")
	}
	restore()
	for _, store := range []*Store{s, restart(t, s, dir)} {
		current := must(t, func() (Document, error) { return store.Read(path) })
		if current.Revision != d.Revision || string(current.Draft) != "first" {
			t.Fatal("failed update changed state")
		}
	}
	statePath := filepath.Join(dir, stateName)
	blob := must(t, func() ([]byte, error) { return os.ReadFile(statePath) })
	blob[len(blob)-1] ^= 1
	requireError(t, os.WriteFile(statePath, blob, 0600), nil)
	if _, err := New(dir, s.limits); err == nil {
		t.Fatal("corrupt state accepted")
	}
	if got := must(t, func() ([]byte, error) { return os.ReadFile(statePath) }); !bytes.Equal(got, blob) {
		t.Fatal("corrupt state was overwritten")
	}
}

func blockPublication(t *testing.T, dir string) func() {
	t.Helper()
	statePath := filepath.Join(dir, stateName)
	backup := filepath.Join(dir, "backup")
	requireError(t, os.Rename(statePath, backup), nil)
	requireError(t, os.Mkdir(statePath, 0700), nil)
	return func() {
		requireError(t, os.Remove(statePath), nil)
		requireError(t, os.Rename(backup, statePath), nil)
	}
}

func TestContentConflictAndDigestConfirmedRevert(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "my draft", []byte{1})
	before := must(t, func() (os.FileInfo, error) { return os.Stat(path) })
	_, oldDigest, err := s.ReadDisk(path)
	requireError(t, err, nil)
	external := []byte("\xef\xbb\xbfedit\r\n")
	requireError(t, os.WriteFile(path, external, 0600), nil)
	requireError(t, os.Chtimes(path, before.ModTime(), before.ModTime()), nil)
	s = restart(t, s, dir)
	_, err = s.Save(context.Background(), path, d.Revision)
	requireError(t, err, ErrDiskChanged)
	_, err = s.Revert(context.Background(), path, d.Revision, oldDigest)
	requireError(t, err, ErrDiskChanged)
	data, digest, err := s.ReadDisk(path)
	requireError(t, err, nil)
	if !bytes.Equal(data, external) || string(open(t, s, path).Draft) != "my draft" {
		t.Fatal("conflict did not preserve both versions")
	}
	reverted := must(t, func() (Document, error) { return s.Revert(context.Background(), path, d.Revision, digest) })
	if reverted.Dirty || reverted.Checkpoint != nil || !bytes.Equal(reverted.Base, external) || !bytes.Equal(reverted.Draft, external) {
		t.Fatal("unexpected revert")
	}
	if paths := must(t, restart(t, s, dir).ListDirty); len(paths) != 0 {
		t.Fatal("revert did not clear persisted draft")
	}
}

func TestSameBytesReplacementAndDeletion(t *testing.T) {
	s, dir, path := fixture(t, 4096)
	d := update(t, s, open(t, s, path), "draft", nil)
	requireError(t, os.Rename(path, path+".original"), nil)
	requireError(t, os.WriteFile(path, d.Base, 0600), nil)
	s = restart(t, s, dir)
	_, err := s.Save(context.Background(), path, d.Revision)
	requireError(t, err, ErrDiskChanged)
	requireError(t, os.Remove(path), nil)
	_, err = s.Save(context.Background(), path, d.Revision)
	requireError(t, err, ErrDiskChanged)
	if got := open(t, s, path); got.Revision != d.Revision || string(got.Draft) != "draft" {
		t.Fatal("missing document lost its draft")
	}
	requireError(t, s.Discard(path, d.Revision), nil)
	_, err = os.Stat(path)
	requireError(t, err, os.ErrNotExist)
	requireError(t, os.WriteFile(path, []byte{0, 255}, 0600), nil)
	_, err = s.Open(path)
	requireError(t, err, ErrInvalidText)
	_, err = s.Open(filepath.Dir(path))
	requireError(t, err, ErrNotRegular)
}
