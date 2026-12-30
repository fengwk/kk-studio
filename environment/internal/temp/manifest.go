package temp

import (
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// Go's CreateTemp substitutes a decimal uint32 for the star in .record-*.part.
func stagedRecord(name string) bool {
	number, ok := strings.CutPrefix(name, ".record-")
	if !ok {
		return false
	}
	number, ok = strings.CutSuffix(number, ".part")
	n, err := strconv.ParseUint(number, 10, 32)
	return ok && err == nil && strconv.FormatUint(n, 10) == number
}

func (m *Manager) load() error {
	if err := os.Mkdir(m.manifest, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	info, err := os.Lstat(m.manifest)
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return fmt.Errorf("temp: manifest is not a real directory")
	}
	files, err := os.ReadDir(m.manifest)
	if err != nil {
		return err
	}
	for _, f := range files {
		if f.Type().IsRegular() && stagedRecord(f.Name()) {
			if err := os.Remove(filepath.Join(m.manifest, f.Name())); err != nil {
				return err
			}
			continue
		}
		id, ok := strings.CutSuffix(f.Name(), ".json")
		if !ok || !uuid.Canonical(id) {
			continue
		}
		if !f.Type().IsRegular() {
			return fmt.Errorf("temp: manifest record %s is not a regular file", id)
		}
		data, err := os.ReadFile(m.recordPath(id))
		if err != nil {
			return err
		}
		e := new(entry)
		if err := json.Unmarshal(data, e); err != nil {
			return fmt.Errorf("temp: decode manifest record %s: %w", id, err)
		}
		if e.ID != id || !filepath.IsAbs(e.CWD) || filepath.Clean(e.CWD) != e.CWD || !validName(e.Name) || !m.validReceipt(e) {
			return fmt.Errorf("temp: invalid manifest record %s", id)
		}
		if e.Upload != nil {
			if !e.Upload.valid() || m.uploads[e.Upload.Key] != nil ||
				(e.Receipt != nil && (e.Receipt.Size != e.Upload.Size || e.Receipt.SHA256 != e.Upload.SHA256)) {
				return fmt.Errorf("temp: invalid upload manifest record %s", id)
			}
			m.uploads[e.Upload.Key] = e
		}
		if !e.RemovedAt.IsZero() {
			if !e.Published || e.Upload == nil {
				return fmt.Errorf("temp: invalid removed manifest record %s", id)
			}
			m.entries[id] = e
			continue
		}
		if e.Published {
			e.charge = e.Receipt.Size
		} else {
			// A crashed writer has no remaining reservation, but its .part still counts.
			e.charge = m.stagedCharge(e)
		}
		m.entries[id] = e
		m.byPath[m.path(e)] = e
		m.used += e.charge
		if err := m.reconcile(e); err != nil {
			slog.Warn("Temp publication recovery deferred", "entryId", id, "error", err)
		}
	}
	return nil
}

func (m *Manager) validReceipt(e *entry) bool {
	r := e.Receipt
	if r == nil {
		return !e.Published
	}
	sum, err := hex.DecodeString(r.SHA256)
	return err == nil && len(sum) == 32 && r.EntryID == e.ID && r.RelativePath == m.relative(e.ID, e.Name) &&
		r.Size >= 0 && r.Size <= Quota && !r.PublishedAt.IsZero() && r.PublishedAt.Add(ttl).Equal(r.ExpiresAt)
}

func (m *Manager) stagedCharge(e *entry) int64 {
	root, err := m.openEntry(e)
	if err == nil {
		defer root.Close()
		var info os.FileInfo
		info, err = regular(root, e.Name+".part")
		if err == nil {
			return min(Quota, info.Size())
		}
	}
	if errors.Is(err, os.ErrNotExist) {
		return 0
	}
	// An inaccessible or replaced path cannot be measured or safely reclaimed.
	return Quota
}

func (m *Manager) recordPath(id string) string { return filepath.Join(m.manifest, id+".json") }

func (m *Manager) save(e *entry) error {
	file, err := os.CreateTemp(m.manifest, ".record-*.part")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	err = json.NewEncoder(file).Encode(e)
	if err == nil {
		err = file.Sync()
	}
	if err = errors.Join(err, file.Close()); err != nil {
		return err
	}
	return os.Rename(file.Name(), m.recordPath(e.ID))
}

// reconcile recognizes an interrupted publish only if the final name and .part
// refer to the same file. A conflicting final file is never adopted or removed.
func (m *Manager) reconcile(e *entry) error {
	if e.Published || e.Receipt == nil {
		return nil
	}
	root, err := m.openEntry(e)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	part, err := regular(root, e.Name+".part")
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	final, err := root.Lstat(e.Name)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if !os.SameFile(part, final) {
		return nil
	}
	if err := m.confirm(e); err != nil {
		return err
	}
	return removeFile(root, e.Name+".part")
}

func (m *Manager) confirm(e *entry) error {
	e.Published = true
	if err := m.save(e); err != nil {
		e.Published = false
		return err
	}
	m.used += e.Receipt.Size - e.charge
	e.charge = e.Receipt.Size
	return nil
}

func (m *Manager) remove(e *entry) error {
	parent, err := m.openEnvironment(e.CWD, false)
	if err == nil {
		defer parent.Close()
		err = m.removeEntry(parent, e)
	}
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if e.Published && e.Upload != nil {
		e.RemovedAt = m.now()
		if err := m.save(e); err != nil {
			e.RemovedAt = time.Time{}
			return err
		}
		delete(m.byPath, m.path(e))
		m.used -= e.charge
		e.charge = 0
		return nil
	}
	return m.forget(e)
}

func (m *Manager) forget(e *entry) error {
	if err := os.Remove(m.recordPath(e.ID)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	delete(m.entries, e.ID)
	if e.Upload != nil {
		delete(m.uploads, e.Upload.Key)
	}
	delete(m.byPath, m.path(e))
	m.used -= e.charge
	return nil
}

func (m *Manager) removeEntry(parent *os.Root, e *entry) error {
	root, _, err := openDirectory(parent, e.ID, false)
	if err != nil {
		return err
	}
	defer root.Close()
	if e.Published {
		// A committed entry normally has no .part. Only remove a leftover
		// staging name when it still refers to the same published file.
		part, partErr := root.Lstat(e.Name + ".part")
		final, finalErr := regular(root, e.Name)
		if finalErr != nil && !errors.Is(finalErr, os.ErrNotExist) {
			return finalErr
		}
		if partErr != nil && !errors.Is(partErr, os.ErrNotExist) {
			return partErr
		}
		if finalErr == nil && partErr == nil && os.SameFile(part, final) {
			if err := removeFile(root, e.Name+".part"); err != nil {
				return err
			}
		}
		if err := removeFile(root, e.Name); err != nil {
			return err
		}
	} else if err := removeFile(root, e.Name+".part"); err != nil {
		return err
	}
	dir, err := root.Open(".")
	if err != nil {
		return err
	}
	_, readErr := dir.Readdirnames(1)
	if err := dir.Close(); err != nil {
		return err
	}
	if readErr == nil {
		return nil
	} // leave any unregistered neighbors alone
	if !errors.Is(readErr, io.EOF) {
		return readErr
	}
	return parent.Remove(e.ID)
}
