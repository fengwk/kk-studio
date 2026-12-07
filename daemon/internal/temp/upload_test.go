package temp

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// Only a verified publication survives replacement of the connection or Manager.
func TestUploadOperationReplayAndReadLease(t *testing.T) {
	m, dataDir, cwd := newTestManager(t)
	content := []byte("attachment bytes")
	u := Upload{Key: digestHex([]byte("trusted operation scope")), SHA256: digestHex(content), MediaType: "text/plain", Size: int64(len(content))}
	w, _, err := m.ReserveUpload(cwd, "file.txt", u)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := m.ReserveUpload(cwd, "file.txt", u); !errors.Is(err, ErrUploadBusy) {
		t.Fatalf("concurrent reserve: %v", err)
	}
	if _, err := w.Write(content); err != nil {
		t.Fatal(err)
	}
	final := filepath.Join(cwd, m.relative(w.ID(), "file.txt"))
	if _, err := os.Stat(final); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("final name before publication: %v", err)
	}
	if got, err := os.ReadFile(final + ".part"); err != nil || string(got) != string(content) {
		t.Fatalf("staged bytes = %q, %v", got, err)
	}
	r, err := w.Publish(u.Size, sha256.Sum256(content))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(final + ".part"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("staging name after publication: %v", err)
	}
	clock := m.now
	m, err = Open(dataDir, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	m.now = clock
	if w, replay, err := m.ReserveUpload(cwd, "file.txt", u); err != nil || w != nil || *replay != r {
		t.Fatalf("replay = %v, %v, %v", w, replay, err)
	}
	if _, _, err := m.ReserveUpload(cwd, "different.txt", u); !errors.Is(err, ErrUploadConflict) {
		t.Fatalf("replay with different metadata: %v", err)
	}
	f, _, release, err := m.OpenRead(r.EntryID)
	if err != nil {
		t.Fatal(err)
	}
	m.now = func() time.Time { return r.ExpiresAt }
	if _, _, _, err := m.OpenRead(r.EntryID); !errors.Is(err, ErrExpired) {
		t.Fatalf("new lease at expiry: %v", err)
	}
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if got, err := os.Stat(final); err != nil || got.Size() != u.Size {
		t.Fatalf("existing lease did not protect expired file: %v, %v", got, err)
	}
	if got, err := io.ReadAll(f); err != nil || string(got) != string(content) {
		t.Fatalf("leased read = %q, %v", got, err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
	release()
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(final); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expired file survived cleanup: %v", err)
	}
	m, err = Open(dataDir, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	m.now = clock
	if _, _, _, err := m.OpenRead(r.EntryID); !errors.Is(err, ErrRemoved) {
		t.Fatalf("removed entry should be unavailable even before expiry: %v", err)
	}
	m.now = func() time.Time { return r.ExpiresAt }
	if w, _, err := m.ReserveUpload(cwd, "file.txt", u); w != nil || !errors.Is(err, ErrExpired) {
		t.Fatalf("replay republished after cleanup: %v, %v", w, err)
	}
}

// A removed upload is protected from retries for one bounded window, then forgotten across restart.
func TestRemovedUploadTombstoneExpiresAtBoundedWindow(t *testing.T) {
	m, dataDir, cwd := newTestManager(t)
	currentTime := time.Date(2025, 1, 2, 3, 4, 5, 0, time.UTC)
	m.now = func() time.Time { return currentTime }
	content := []byte("attachment bytes")
	u := Upload{Key: digestHex([]byte("bounded tombstone operation")), SHA256: digestHex(content), MediaType: "text/plain", Size: int64(len(content))}
	w, _, err := m.ReserveUpload(cwd, "file.txt", u)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(content); err != nil {
		t.Fatal(err)
	}
	r, err := w.Publish(u.Size, sha256.Sum256(content))
	if err != nil {
		t.Fatal(err)
	}

	currentTime = r.ExpiresAt
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	currentTime = currentTime.Add(tombstoneTTL - time.Nanosecond)
	m, err = Open(dataDir, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	m.now = func() time.Time { return currentTime }
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if w, _, err := m.ReserveUpload(cwd, "file.txt", u); w != nil || !errors.Is(err, ErrExpired) {
		t.Fatalf("replay before forgetting window = %v, %v; want ErrExpired", w, err)
	}

	currentTime = currentTime.Add(time.Nanosecond)
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	m, err = Open(dataDir, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	m.now = func() time.Time { return currentTime }
	if _, _, _, err := m.LookupUpload(u.Key); !errors.Is(err, ErrNotPublished) {
		t.Fatalf("upload status after forgetting window = %v, want ErrNotPublished", err)
	}
	w, _, err = m.ReserveUpload(cwd, "file.txt", u)
	if err != nil || w == nil {
		t.Fatalf("replay after forgetting window = %v, %v; want a new staged writer", w, err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
}

// A pre-timestamp deletion record still denies access even if its old path has been recreated.
func TestLoadLegacyRemovedUploadUsesTimestampState(t *testing.T) {
	m, dataDir, cwd := newTestManager(t)
	m.now = time.Now
	content := []byte("attachment bytes")
	u := Upload{Key: digestHex([]byte("legacy tombstone operation")), SHA256: digestHex(content), MediaType: "text/plain", Size: int64(len(content))}
	w, _, err := m.ReserveUpload(cwd, "file.txt", u)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(content); err != nil {
		t.Fatal(err)
	}
	r, err := w.Publish(u.Size, sha256.Sum256(content))
	if err != nil {
		t.Fatal(err)
	}

	manifestPath := m.recordPath(r.EntryID)
	data, err := os.ReadFile(manifestPath)
	if err != nil {
		t.Fatal(err)
	}
	var record map[string]json.RawMessage
	if err := json.Unmarshal(data, &record); err != nil {
		t.Fatal(err)
	}
	delete(record, "RemovedAt")
	record["Removed"] = json.RawMessage("true")
	data, err = json.Marshal(record)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(manifestPath, data, 0600); err != nil {
		t.Fatal(err)
	}
	restarted, err := Open(dataDir, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	if file, _, release, err := restarted.OpenRead(r.EntryID); !errors.Is(err, ErrRemoved) {
		if file != nil {
			file.Close()
			release()
		}
		t.Fatalf("read of removed upload = %v, want ErrRemoved", err)
	}
	if _, _, err := restarted.ReserveUpload(cwd, "file.txt", u); !errors.Is(err, ErrRemoved) {
		t.Fatalf("replay of removed upload = %v, want ErrRemoved", err)
	}
}

// Digest and media are checked on disk before exposing the final filename.
func TestUploadValidationAbortsStaging(t *testing.T) {
	for _, tc := range []struct {
		media            string
		declared, actual []byte
		want             error
	}{
		{"text/plain", []byte("xyz"), []byte("abc"), ErrUploadDigest},
		{"image/png", []byte("abc"), []byte("abc"), ErrUploadMedia},
	} {
		t.Run(tc.media, func(t *testing.T) {
			m, _, cwd := newTestManager(t)
			u := Upload{Key: digestHex([]byte("trusted scope")), SHA256: digestHex(tc.declared), MediaType: tc.media, Size: int64(len(tc.declared))}
			w, _, err := m.ReserveUpload(cwd, "file", u)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := w.Write(tc.actual); err != nil {
				t.Fatal(err)
			}
			if _, err := w.Publish(u.Size, sha256.Sum256(tc.declared)); !errors.Is(err, tc.want) {
				t.Fatalf("publish = %v, want %v", err, tc.want)
			}
			if err := w.Close(); err != nil {
				t.Fatal(err)
			}
			if _, err := os.Stat(filepath.Dir(filepath.Join(cwd, m.relative(w.ID(), "file")))); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("aborted entry still exists: %v", err)
			}
			if _, _, _, err := m.LookupUpload(u.Key); !errors.Is(err, ErrNotPublished) {
				t.Fatalf("invalid upload status: %v", err)
			}
		})
	}
}
