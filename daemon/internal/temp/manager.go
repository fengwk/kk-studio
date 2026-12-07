// Package temp manages host-local temporary files for one Environment. Open one
// Manager under the daemon's Environment data-directory lock and share it across callers.
package temp

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

const (
	Quota int64 = 2 << 30
	ttl         = 72 * time.Hour
	// tombstoneTTL retains upload deletion receipts long enough for delayed
	// retries and acknowledgements, while bounding manifest growth to one week.
	tombstoneTTL     = 7 * 24 * time.Hour
	CleanupInterval  = 30 * time.Minute
	copyOutcomeLimit = 4096
)

var (
	ErrQuota          = errors.New("temp: Environment quota exceeded")
	ErrExpired        = errors.New("temp: entry expired")
	ErrNotPublished   = errors.New("temp: entry is not published")
	ErrUploadBusy     = errors.New("temp: upload is in progress")
	ErrUploadConflict = errors.New("temp: upload metadata differs")
	ErrRemoved        = errors.New("temp: entry was removed")
)

// Receipt describes a published file. RelativePath is relative to the working
// directory supplied when reserving the entry. SHA256 is lowercase hex.
type Receipt struct {
	EntryID      string    `json:"entryId"`
	RelativePath string    `json:"relativePath"`
	Size         int64     `json:"size"`
	SHA256       string    `json:"sha256"`
	PublishedAt  time.Time `json:"publishedAt"`
	ExpiresAt    time.Time `json:"expiresAt"`
}

type entry struct {
	ID        string
	CWD       string
	Name      string
	Receipt   *Receipt // durable intent before linking; durable receipt after linking
	Published bool
	Upload    *Upload
	RemovedAt time.Time // Non-zero marks an upload tombstone and starts its bounded retention window.
	charge    int64
	writing   bool
	holds     int
}

// Manager serializes quota, publication, leases and eviction across all cwd values.
type Manager struct {
	mu                    sync.Mutex
	environment, manifest string
	entries               map[string]*entry
	byPath                map[string]*entry
	uploads               map[string]*entry
	used                  int64
	copyOutcomes          map[string]string
	copyTimeline          []string
	now                   func() time.Time
}

// Open loads the Environment manifest and reconciles any interrupted publication.
func Open(dataDir, environment string) (*Manager, error) {
	if !filepath.IsAbs(dataDir) || !uuid.Canonical(environment) {
		return nil, errors.New("temp: absolute data directory and canonical Environment ID are required")
	}
	m := &Manager{environment: environment, manifest: filepath.Join(dataDir, "temp-manifest-v2"), now: time.Now,
		entries: make(map[string]*entry), byPath: make(map[string]*entry), uploads: make(map[string]*entry), copyOutcomes: make(map[string]string)}
	if err := m.load(); err != nil {
		return nil, err
	}
	return m, nil
}

// Reserve creates a new entry with size bytes reserved before creating its .part.
// It accepts a single ordinary file name, not a path. The caller must close the
// writer to release an unpublished reservation.
func (m *Manager) Reserve(cwd, name string, size int64) (*Writer, error) {
	w, _, err := m.reserve(cwd, name, size, nil)
	return w, err
}

func (m *Manager) reserve(cwd, name string, size int64, upload *Upload) (*Writer, *Receipt, error) {
	if !filepath.IsAbs(cwd) || !validName(name) || size < 0 {
		return nil, nil, errors.New("temp: absolute cwd, plain file name and non-negative size are required")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if upload != nil {
		if e := m.uploads[upload.Key]; e != nil {
			if *e.Upload != *upload || e.Name != name {
				return nil, nil, ErrUploadConflict
			}
			receipt, err := m.uploadReceipt(e)
			if !errors.Is(err, ErrNotPublished) {
				return nil, receipt, err
			}
			if err := m.remove(e); err != nil {
				return nil, nil, err
			}
		}
	}
	cwd, err := filepath.EvalSymlinks(filepath.Clean(cwd))
	if err != nil {
		return nil, nil, err
	}
	parent, err := m.openEnvironment(cwd, true)
	if err != nil {
		return nil, nil, fmt.Errorf("temp: prepare workspace: %w", err)
	}
	defer parent.Close()
	if err := writable(parent); err != nil {
		return nil, nil, err
	}
	if err := m.makeSpace(size); err != nil {
		return nil, nil, err
	}
	e := &entry{ID: uuid.New(), CWD: cwd, Name: name, charge: size, writing: true, Upload: upload}
	if err := parent.Mkdir(e.ID, 0700); err != nil {
		return nil, nil, err
	}
	if err := m.save(e); err != nil {
		return nil, nil, errors.Join(err, parent.Remove(e.ID))
	}
	if upload != nil {
		m.uploads[upload.Key] = e
	}
	m.entries[e.ID] = e
	m.byPath[m.path(e)] = e
	m.used += size
	root, _, err := openDirectory(parent, e.ID, false)
	if err != nil {
		return nil, nil, errors.Join(err, parent.Remove(e.ID), m.forget(e))
	}
	defer root.Close()
	file, err := root.OpenFile(e.Name+".part", os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return nil, nil, errors.Join(err, parent.Remove(e.ID), m.forget(e))
	}
	return &Writer{manager: m, entry: e, file: file}, nil, nil
}

func (m *Manager) path(e *entry) string { return filepath.Join(e.CWD, m.relative(e.ID, e.Name)) }

// Lookup returns the durable receipt of a published entry still in the manifest.
// A false result means there is no confirmed publication for the ID.
func (m *Manager) Lookup(id string) (Receipt, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if e := m.entries[id]; e != nil && e.Published && e.RemovedAt.IsZero() {
		return *e.Receipt, true
	}
	return Receipt{}, false
}

// AcquireRead pins a published, unexpired entry. Release is idempotent.
func (m *Manager) AcquireRead(id string) (release func(), err error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.acquire(m.entries[id], true)
}

// HoldExecution pins a published entry for the lifetime of an execution scope.
// Unlike a new read, an execution hold may protect an already-expired entry
// that has not been removed. The caller releases only after execution exits.
func (m *Manager) HoldExecution(id string) (release func(), err error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.acquire(m.entries[id], false)
}

// AcquirePath pins a known published file for a path-based host read. It returns
// a no-op release for unrelated paths; paths belonging to pending entries fail.
func (m *Manager) AcquirePath(path string) (func(), error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	path = filepath.Clean(path)
	e := m.byPath[path]
	if e == nil {
		if final, part := strings.CutSuffix(path, ".part"); part && m.byPath[final] != nil {
			return nil, ErrNotPublished
		}
		return func() {}, nil
	}
	return m.acquire(e, true)
}

// WorkspaceForPath reports the original cwd for a managed output path.
func (m *Manager) WorkspaceForPath(path string) (string, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if e := m.byPath[filepath.Clean(path)]; e != nil {
		return e.CWD, true
	}
	return "", false
}

func (m *Manager) acquire(e *entry, read bool) (func(), error) {
	root, _, err := m.available(e, read)
	if err != nil {
		return nil, err
	}
	root.Close()
	return m.hold(e), nil
}

func (m *Manager) available(e *entry, read bool) (*os.Root, os.FileInfo, error) {
	if e == nil || !e.Published {
		return nil, nil, ErrNotPublished
	}
	if read && !m.now().Before(e.Receipt.ExpiresAt) {
		return nil, nil, ErrExpired
	}
	if !e.RemovedAt.IsZero() {
		return nil, nil, ErrRemoved
	}
	root, err := m.openEntry(e)
	if err != nil {
		return nil, nil, err
	}
	info, err := regular(root, e.Name)
	if err != nil {
		root.Close()
		return nil, nil, err
	}
	return root, info, nil
}

func (m *Manager) hold(e *entry) func() {
	e.holds++
	return sync.OnceFunc(func() { m.mu.Lock(); e.holds--; m.mu.Unlock() })
}

// RunCleanup performs host-local cleanup at startup and every thirty minutes,
// including while disconnected from Studio. The caller owns its lifetime.
func (m *Manager) RunCleanup(ctx context.Context) {
	ticker := time.NewTicker(CleanupInterval)
	defer ticker.Stop()
	for {
		if err := m.Sweep(); err != nil {
			slog.Error("Temp cleanup failed", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// Sweep removes abandoned writes and expired entries, never active entries.
func (m *Manager) Sweep() error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.sweep(0)
}

func (m *Manager) makeSpace(needed int64) error {
	if needed > Quota {
		return ErrQuota
	}
	if needed <= Quota-m.used {
		return nil
	}
	err := m.sweep(needed)
	if needed > Quota-m.used {
		return errors.Join(ErrQuota, err)
	}
	if err != nil {
		slog.Warn("Some Temp entries could not be evicted", "error", err)
	}
	return nil
}

func (m *Manager) sweep(needed int64) error {
	var candidates []*entry
	var err error
	now := m.now()
	for _, e := range m.entries {
		if !e.RemovedAt.IsZero() {
			if !now.Before(e.RemovedAt.Add(tombstoneTTL)) {
				err = errors.Join(err, m.forget(e))
			}
			continue
		}
		if e.writing || e.holds != 0 {
			continue
		}
		if reconcileErr := m.reconcile(e); reconcileErr != nil {
			err = errors.Join(err, reconcileErr)
			continue
		}
		candidates = append(candidates, e)
	}
	sort.Slice(candidates, func(i, j int) bool {
		a, b := candidates[i], candidates[j]
		if a.Published != b.Published {
			return !a.Published
		}
		if a.Published {
			aExpired, bExpired := !now.Before(a.Receipt.ExpiresAt), !now.Before(b.Receipt.ExpiresAt)
			if aExpired != bExpired {
				return aExpired
			}
			if !a.Receipt.PublishedAt.Equal(b.Receipt.PublishedAt) {
				return a.Receipt.PublishedAt.Before(b.Receipt.PublishedAt)
			}
		}
		return a.ID < b.ID
	})
	for _, e := range candidates {
		if e.Published && now.Before(e.Receipt.ExpiresAt) && (needed == 0 || needed <= Quota-m.used) {
			break
		}
		err = errors.Join(err, m.remove(e))
	}
	return err
}
