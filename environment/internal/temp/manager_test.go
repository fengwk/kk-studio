package temp

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"syscall"
	"testing"
	"time"
)

const testDeployment = "00000000-0000-4000-8000-000000000001"
const testEnvironment = 9007199254740993

func newTestManager(t *testing.T) (*Manager, string, string) {
	t.Helper()
	dataDir := t.TempDir()
	// Manifest lookups use the real workspace, even after an entry is replaced.
	cwd, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	m, err := Open(dataDir, testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	m.now = func() time.Time { return time.Date(2025, 1, 2, 3, 4, 5, 0, time.UTC) }
	return m, dataDir, cwd
}

func openReadReceipt(t *testing.T, m *Manager, id string) (Receipt, bool) {
	t.Helper()
	file, receipt, release, err := m.OpenRead(id)
	if err != nil {
		return Receipt{}, false
	}
	if err := file.Close(); err != nil {
		t.Fatal(err)
	}
	release()
	return receipt, true
}

func publishTest(t *testing.T, m *Manager, cwd, name string, content []byte) Receipt {
	t.Helper()
	w, err := m.Reserve(cwd, name, int64(len(content)))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(content); err != nil {
		t.Fatal(err)
	}
	receipt, err := w.Publish(int64(len(content)), sha256.Sum256(content))
	if err != nil {
		t.Fatal(err)
	}
	return receipt
}

// Check cwd-relative metadata, staging cleanup and durable publication together.
func TestPublishReceiptLookupAndPersistedRecovery(t *testing.T) {
	m, dataDir, cwd := newTestManager(t)
	content := []byte("published bytes")
	receipt := publishTest(t, m, cwd, "result.bin", content)
	wantPath := filepath.Join(".kk-studio", "temp", testDeployment, "9007199254740993", receipt.EntryID, "result.bin")
	if receipt.RelativePath != wantPath || receipt.Size != int64(len(content)) || receipt.SHA256 != digestHex(content) ||
		!receipt.PublishedAt.Equal(m.now()) || !receipt.ExpiresAt.Equal(m.now().Add(ttl)) {
		t.Fatalf("unexpected receipt: %+v", receipt)
	}
	if got, ok := openReadReceipt(t, m, receipt.EntryID); !ok || got != receipt {
		t.Fatalf("OpenRead = (%+v, %v), want persisted receipt %+v", got, ok, receipt)
	}
	if got, err := os.ReadFile(filepath.Join(cwd, receipt.RelativePath)); err != nil || string(got) != string(content) {
		t.Fatalf("published file = %q, %v", got, err)
	}

	if _, err := os.Stat(filepath.Join(cwd, wantPath+".part")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("published staging name still exists: %v", err)
	}
	if got, err := os.ReadFile(filepath.Join(cwd, ".kk-studio", "temp", ignoreName)); err != nil || string(got) != "*" {
		t.Fatalf("first-created ignore file = %q, %v", got, err)
	}

	orphan := filepath.Join(m.manifest, ".record-4294967295.part")
	if err := os.WriteFile(orphan, []byte("{"), 0600); err != nil {
		t.Fatal(err)
	}
	keep := []string{".record-note.part", ".record-01.part", ".record-4294967296.part", ".record-1.part.bak", "other-1.part"}
	for i, name := range keep {
		keep[i] = filepath.Join(m.manifest, name)
		if err := os.WriteFile(keep[i], content, 0600); err != nil {
			t.Fatal(err)
		}
	}
	dir := filepath.Join(m.manifest, ".record-2.part")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	restarted, err := Open(dataDir, testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(orphan); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("manifest staging file survived: %v", err)
	}
	if info, err := os.Lstat(dir); err != nil || !info.IsDir() {
		t.Errorf("directory changed: %v", err)
	}
	for _, name := range append(keep, filepath.Join(cwd, wantPath)) {
		if got, err := os.ReadFile(name); err != nil || string(got) != string(content) {
			t.Errorf("%s changed: %q, %v", name, got, err)
		}
	}
	restarted.now = m.now
	if got, ok := openReadReceipt(t, restarted, receipt.EntryID); !ok || got != receipt {
		t.Fatalf("recovered OpenRead = (%+v, %v), want %+v", got, ok, receipt)
	}
}

func digestHex(content []byte) string {
	return fmt.Sprintf("%x", sha256.Sum256(content))
}

func TestPublishRejectsWrongSizeDigestAndExistingDestination(t *testing.T) {
	for _, tc := range []struct {
		name    string
		publish func(*testing.T, *Writer, []byte) error
	}{
		{"size mismatch", func(t *testing.T, w *Writer, b []byte) error {
			_, err := w.Publish(int64(len(b)+1), sha256.Sum256(b))
			return err
		}},
		{"digest mismatch", func(t *testing.T, w *Writer, b []byte) error {
			wrong := sha256.Sum256([]byte("wrong"))
			_, err := w.Publish(int64(len(b)), wrong)
			return err
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m, _, cwd := newTestManager(t)
			b := []byte("data")
			w, err := m.Reserve(cwd, "out", int64(len(b)))
			if err != nil {
				t.Fatal(err)
			}
			if _, err := w.Write(b); err != nil {
				t.Fatal(err)
			}
			if err := tc.publish(t, w, b); err == nil {
				t.Fatal("Publish succeeded with invalid metadata")
			}
			if _, ok := openReadReceipt(t, m, w.ID()); ok {
				t.Fatal("invalid publication acquired a receipt")
			}
			if err := w.Close(); err != nil {
				t.Fatal(err)
			}
		})
	}

	t.Run("no overwrite", func(t *testing.T) {
		m, _, cwd := newTestManager(t)
		w, err := m.Reserve(cwd, "out", 4)
		if err != nil {
			t.Fatal(err)
		}
		b := []byte("data")
		if _, err := w.Write(b); err != nil {
			t.Fatal(err)
		}
		final := filepath.Join(cwd, ".kk-studio", "temp", testDeployment, "9007199254740993", w.ID(), "out")
		if err := os.WriteFile(final, []byte("keep"), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := w.Publish(4, sha256.Sum256(b)); err == nil {
			t.Fatal("Publish replaced an existing destination")
		}
		got, err := os.ReadFile(final)
		if err != nil || string(got) != "keep" {
			t.Fatalf("existing destination = %q, %v", got, err)
		}
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
	})
}

func TestExactLogicalQuotaAndConcurrentCwdReservations(t *testing.T) {
	m, _, cwd := newTestManager(t)
	w, err := m.Reserve(cwd, "full", Quota)
	if err != nil {
		t.Fatalf("exact quota reservation: %v", err)
	}
	if m.used != Quota {
		t.Fatalf("used = %d, want %d", m.used, Quota)
	}
	if _, err := m.Reserve(cwd, "over", 1); !errors.Is(err, ErrQuota) {
		t.Fatalf("over-quota Reserve error = %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}

	m, _, _ = newTestManager(t)
	cwds := []string{t.TempDir(), t.TempDir()}
	var wg sync.WaitGroup
	results := make(chan error, len(cwds))
	writers := make(chan *Writer, len(cwds))
	for i, dir := range cwds {
		wg.Add(1)
		go func(i int, dir string) {
			defer wg.Done()
			w, err := m.Reserve(dir, fmt.Sprintf("file-%d", i), Quota)
			if err != nil {
				results <- err
				return
			}
			writers <- w
			results <- nil
		}(i, dir)
	}
	wg.Wait()
	close(results)
	close(writers)
	successes, failures := 0, 0
	for err := range results {
		if err == nil {
			successes++
		} else if errors.Is(err, ErrQuota) {
			failures++
		} else {
			t.Errorf("Reserve failed unexpectedly: %v", err)
		}
	}
	if successes != 1 || failures != 1 {
		t.Fatalf("concurrent reservations: successes=%d quota failures=%d", successes, failures)
	}
	for w := range writers {
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
	}
}

func TestAbortReleasesChargeAndSweepOrder(t *testing.T) {
	m, _, cwd := newTestManager(t)
	w, err := m.Reserve(cwd, "aborted", 12)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write([]byte("abc")); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	if m.used != 0 {
		t.Fatalf("abort retained charge: %d", m.used)
	}

	expired := publishTest(t, m, cwd, "expired", []byte("e"))
	m.now = func() time.Time { return expired.ExpiresAt }
	old := publishTest(t, m, cwd, "old", []byte("o"))
	m.now = func() time.Time { return old.PublishedAt.Add(time.Second) }
	newer := publishTest(t, m, cwd, "new", []byte("n"))
	m.now = func() time.Time { return newer.PublishedAt }
	// Fill the quota with an in-flight reservation, then reclaim only two bytes.
	held, err := m.Reserve(cwd, "held", Quota-3)
	if err != nil {
		t.Fatal(err)
	}
	defer held.Close()
	pressure, err := m.Reserve(cwd, "pressure", 2)
	if err != nil {
		t.Fatal(err)
	}
	defer pressure.Close()
	for _, entry := range []Receipt{expired, old} {
		if _, ok := m.WorkspaceForPath(filepath.Join(cwd, entry.RelativePath)); ok {
			t.Fatalf("entry %s survived expected expiry/oldest eviction", entry.EntryID)
		}
	}
	if _, ok := openReadReceipt(t, m, newer.EntryID); !ok {
		t.Fatal("newest unexpired entry was evicted before older entry")
	}
}

func TestReservationAcrossCwdAndOnlyManifestEntriesAreCleared(t *testing.T) {
	m, _, cwd := newTestManager(t)
	ignored := filepath.Join(cwd, "unmanaged")
	if err := os.WriteFile(ignored, []byte("leave"), 0600); err != nil {
		t.Fatal(err)
	}
	tempRoot := filepath.Join(cwd, ".kk-studio", "temp")
	if err := os.MkdirAll(tempRoot, 0700); err != nil {
		t.Fatal(err)
	}
	ignore := filepath.Join(tempRoot, ignoreName)
	if err := os.WriteFile(ignore, []byte("custom"), 0600); err != nil {
		t.Fatal(err)
	}
	w, err := m.Reserve(cwd, "pending", 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(nil); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	if got, err := os.ReadFile(ignore); err != nil || string(got) != "custom" {
		t.Fatalf("existing ignore file changed: %q %v", got, err)
	}
	if got, err := os.ReadFile(ignored); err != nil || string(got) != "leave" {
		t.Fatalf("unmanaged cwd file changed: %q %v", got, err)
	}
}

func TestReadExecutionAndWriterHoldsProtectSweep(t *testing.T) {
	m, _, cwd := newTestManager(t)
	r := publishTest(t, m, cwd, "held", []byte("x"))
	input, err := m.AcquireExecutionInput(cwd, r.EntryID, "held")
	if err != nil {
		t.Fatal(err)
	}
	input.Release()
	releaseRead, err := m.AcquireRead(r.EntryID)
	if err != nil {
		t.Fatal(err)
	}
	m.now = func() time.Time { return r.ExpiresAt }
	if _, err := m.AcquireRead(r.EntryID); !errors.Is(err, ErrExpired) {
		t.Fatalf("expired read error = %v", err)
	}
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if _, ok := m.WorkspaceForPath(filepath.Join(cwd, r.RelativePath)); !ok {
		t.Fatal("active read did not protect entry")
	}
	releaseRead()

	if _, err := m.AcquireExecutionInput(cwd, r.EntryID, "held"); !errors.Is(err, ErrExpired) {
		t.Fatalf("expired input acquisition error = %v", err)
	}
	releaseExecution, ok := m.RestoreExecutionHold(input.Entry)
	if !ok {
		t.Fatal("could not restore execution hold")
	}
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if _, ok := m.WorkspaceForPath(filepath.Join(cwd, r.RelativePath)); !ok {
		t.Fatal("execution hold did not protect expired entry")
	}
	releaseExecution()
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if _, ok := m.WorkspaceForPath(filepath.Join(cwd, r.RelativePath)); ok {
		t.Fatal("released expired entry survived sweep")
	}

	pending, err := m.Reserve(cwd, "pending", 1)
	if err != nil {
		t.Fatal(err)
	}
	if err := m.Sweep(); err != nil {
		t.Fatal(err)
	}
	if m.entries[pending.ID()] == nil {
		t.Fatal("active writer reservation was swept")
	}
	if err := pending.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestReserveRejectsReadOnlyCwd(t *testing.T) {
	m, _, _ := newTestManager(t)
	readonly := t.TempDir()
	if err := os.Chmod(readonly, 0500); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := os.Chmod(readonly, 0700); err != nil {
			t.Error(err)
		}
	})
	if _, err := m.Reserve(readonly, "no", 1); !errors.Is(err, os.ErrPermission) {
		t.Fatalf("Reserve in read-only cwd = %v; want a permission error", err)
	}
}

func TestReserveRejectsSymlinkEscape(t *testing.T) {
	m, _, cwd := newTestManager(t)
	outside := t.TempDir()
	symlinkForTest(t, outside, filepath.Join(cwd, ".kk-studio"))
	if _, err := m.Reserve(cwd, "escape", 1); err == nil {
		t.Fatal("Reserve followed symlink escape")
	}
	if _, err := os.Stat(filepath.Join(outside, "temp", testDeployment, "9007199254740993")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("outside tree was modified: %v", err)
	}
}

// An expired entry replaced by a symlink must not authorize cleaning its target.
func TestSweepDoesNotFollowReplacedEntryDirectory(t *testing.T) {
	m, _, cwd := newTestManager(t)
	r := publishTest(t, m, cwd, "output.log", []byte("inside"))
	dir := filepath.Dir(filepath.Join(cwd, r.RelativePath))
	if err := os.Rename(dir, dir+"-moved"); err != nil {
		t.Fatal(err)
	}
	outside := t.TempDir()
	file := filepath.Join(outside, "output.log")
	if err := os.WriteFile(file, []byte("outside"), 0600); err != nil {
		t.Fatal(err)
	}
	symlinkForTest(t, outside, dir)
	m.now = func() time.Time { return r.ExpiresAt }
	if err := m.Sweep(); err == nil {
		t.Fatal("cleanup did not report the replaced directory")
	}
	if got, err := os.ReadFile(file); err != nil || string(got) != "outside" {
		t.Fatalf("outside target modified: %q, %v", got, err)
	}
	if _, ok := m.WorkspaceForPath(filepath.Join(cwd, r.RelativePath)); !ok {
		t.Fatal("unsafe entry was dropped from the manifest")
	}
}

func symlinkForTest(t *testing.T, target, link string) {
	t.Helper()
	if err := os.Symlink(target, link); err != nil {
		const privilegeNotHeld = syscall.Errno(1314) // Windows ERROR_PRIVILEGE_NOT_HELD.
		if runtime.GOOS == "windows" && (errors.Is(err, os.ErrPermission) || errors.Is(err, privilegeNotHeld)) {
			t.Skipf("symlink creation requires additional privileges: %v", err)
		}
		t.Fatal(err)
	}
}

func TestRecoveryOfInterruptedPartAndPreparedLink(t *testing.T) {
	m, dataDir, cwd := newTestManager(t)
	pending, err := m.Reserve(cwd, "interrupted", 9)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pending.Write([]byte("part")); err != nil {
		t.Fatal(err)
	}
	id := pending.ID()
	if err := pending.file.Close(); err != nil {
		t.Fatal(err)
	}
	pending.file = nil
	m2, err := Open(dataDir, testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	if m2.used != int64(len("part")) {
		t.Fatalf("recovered staged charge = %d", m2.used)
	}
	if err := m2.Sweep(); err != nil {
		t.Fatal(err)
	}
	if _, ok := openReadReceipt(t, m2, id); ok {
		t.Fatal("interrupted unpublished part became published")
	}

	m, dataDir, cwd = newTestManager(t)
	writer := prepareLinkedWriter(t, m, cwd)
	receipt := writer.entry.Receipt
	staged := m.path(writer.entry) + ".part"
	recovered, err := Open(dataDir, testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	recovered.now = m.now
	got, ok := openReadReceipt(t, recovered, writer.ID())
	if !ok || got != *receipt {
		t.Fatalf("prepared link recovery = (%+v, %v)", got, ok)
	}
	if _, err := os.Lstat(staged); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("staged link remained after recovery: %v", err)
	}
}

func prepareLinkedWriter(t *testing.T, m *Manager, cwd string) *Writer {
	t.Helper()
	content := []byte("prepared bytes")
	writer, err := m.Reserve(cwd, "recovered", int64(len(content)))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if writer.file != nil {
			if err := writer.Close(); err != nil {
				t.Error(err)
			}
		}
	})
	if _, err := writer.Write(content); err != nil {
		t.Fatal(err)
	}
	writer.sealed = true
	if err := writer.file.Sync(); err != nil {
		t.Fatal(err)
	}
	if err := writer.file.Close(); err != nil {
		t.Fatal(err)
	}
	writer.file = nil
	staged := filepath.Join(cwd, ".kk-studio", "temp", testDeployment, "9007199254740993", writer.ID(), "recovered.part")
	final := filepath.Join(cwd, ".kk-studio", "temp", testDeployment, "9007199254740993", writer.ID(), "recovered")
	if err := os.Link(staged, final); err != nil {
		t.Fatal(err)
	}
	now := m.now().UTC()
	receipt := &Receipt{EntryID: writer.ID(), RelativePath: m.relative(writer.ID(), "recovered"), Size: int64(len(content)), SHA256: digestHex(content), PublishedAt: now, ExpiresAt: now.Add(ttl)}
	writer.entry.Receipt = receipt
	if err := m.save(writer.entry); err != nil {
		t.Fatal(err)
	}
	return writer
}

func TestCloseAfterLinkedConfirmationFailure(t *testing.T) {
	for _, pending := range []bool{false, true} {
		t.Run(fmt.Sprintf("pending=%v", pending), func(t *testing.T) {
			m, _, cwd := newTestManager(t)
			w := prepareLinkedWriter(t, m, cwd)
			root, err := m.openEntry(w.entry)
			if err != nil {
				t.Fatal(err)
			}
			staged, err := root.Lstat(w.entry.Name + ".part")
			if err != nil {
				root.Close()
				t.Fatal(err)
			}
			manifest := m.manifest
			w.mu.Lock()
			m.mu.Lock()
			m.manifest = filepath.Join(manifest, "missing")
			_, err = w.confirmLinked(root, staged, pending)
			m.manifest = manifest
			m.mu.Unlock()
			w.mu.Unlock()
			if closeErr := root.Close(); closeErr != nil {
				t.Fatal(closeErr)
			}
			if !errors.Is(err, os.ErrNotExist) || w.entry.Published {
				t.Fatalf("confirmation err=%v published=%t", err, w.entry.Published)
			}
			if err := w.Close(); err != nil {
				t.Fatal(err)
			}
			if !pending {
				if got, ok := openReadReceipt(t, m, w.ID()); !ok || got != *w.entry.Receipt || m.used != got.Size {
					t.Fatalf("ordinary result=%+v ok=%v used=%d", got, ok, m.used)
				}
				return
			}
			if m.used != 0 || m.entries[w.ID()] != nil {
				t.Errorf("pending result retained: used=%d", m.used)
			}
			for _, path := range []string{m.recordPath(w.ID()), m.path(w.entry), m.path(w.entry) + ".part"} {
				if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
					t.Errorf("%s remained: %v", path, err)
				}
			}
		})
	}
}
