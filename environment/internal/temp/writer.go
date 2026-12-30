package temp

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"sync"
)

// Writer owns one live reservation. Writes may not exceed the reserved size.
// The entry remains protected until Close or successful publication.
type Writer struct {
	mu              sync.Mutex
	manager         *Manager
	entry           *entry
	file            *os.File
	size            int64
	sealed          bool
	pendingDelivery bool
}

// ID can be retained before publication to look up a lost receipt.
func (w *Writer) ID() string { return w.entry.ID }

// Grow reserves additional bytes for a stream whose size is not known in advance.
func (w *Writer) Grow(bytes int64) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.sealed || w.file == nil {
		return os.ErrClosed
	}
	if bytes < 0 {
		return errors.New("temp: negative reservation growth")
	}
	m := w.manager
	m.mu.Lock()
	defer m.mu.Unlock()
	if err := m.makeSpace(bytes); err != nil {
		return err
	}
	w.entry.charge += bytes
	m.used += bytes
	return nil
}

func (w *Writer) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.sealed || w.file == nil {
		return 0, os.ErrClosed
	}
	if int64(len(p)) > w.entry.charge-w.size {
		return 0, ErrQuota
	}
	n, err := w.file.Write(p)
	w.size += int64(n)
	return n, err
}

// Publish verifies the actual staged bytes, then installs the final name without
// replacing an existing file. The receipt is committed before .part is removed.
func (w *Writer) Publish(size int64, digest [sha256.Size]byte) (Receipt, error) {
	return w.publish(size, digest, false)
}

// PublishPending holds a non-upload result against eviction until the caller
// finishes the batch. Call finish(false) if no paths will be delivered.
func (w *Writer) PublishPending(size int64, digest [sha256.Size]byte) (Receipt, func(bool) error, error) {
	m, e := w.manager, w.entry
	if e.Upload != nil {
		return Receipt{}, nil, errors.New("temp: uploads cannot be published pending delivery")
	}
	r, err := w.publish(size, digest, true)
	if err != nil {
		return Receipt{}, nil, err
	}
	var once sync.Once
	var finishErr error
	return r, func(delivered bool) error {
		once.Do(func() {
			m.mu.Lock()
			defer m.mu.Unlock()
			e.holds--
			if !delivered {
				if e.holds != 0 {
					finishErr = errors.New("temp: undelivered result is in use")
					return
				}
				finishErr = m.remove(e)
			}
		})
		return finishErr
	}, nil
}

func (w *Writer) publish(size int64, digest [sha256.Size]byte, pending bool) (Receipt, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.sealed || w.file == nil {
		return Receipt{}, os.ErrClosed
	}
	w.sealed = true
	if size != w.size {
		return Receipt{}, ErrUploadSize
	}
	if err := w.file.Sync(); err != nil {
		return Receipt{}, err
	}
	if err := verifyStaged(w.file, size, fmt.Sprintf("%x", digest)); err != nil {
		return Receipt{}, err
	}
	if upload := w.entry.Upload; upload != nil {
		if size != upload.Size || fmt.Sprintf("%x", digest) != upload.SHA256 {
			return Receipt{}, ErrUploadConflict
		}
		if err := validateMedia(w.file, size, upload.MediaType); err != nil {
			return Receipt{}, err
		}
	}
	staged, err := w.file.Stat()
	if err != nil {
		return Receipt{}, err
	}
	if err := w.file.Close(); err != nil {
		w.file = nil
		return Receipt{}, err
	}
	w.file = nil
	m, e := w.manager, w.entry
	m.mu.Lock()
	defer m.mu.Unlock()
	root, err := m.openEntry(e)
	if err != nil {
		return Receipt{}, err
	}
	defer root.Close()
	part := e.Name + ".part"
	current, err := regular(root, part)
	if err != nil {
		return Receipt{}, err
	}
	if !os.SameFile(staged, current) {
		return Receipt{}, errors.New("temp: staged file was replaced")
	}
	now := m.now().UTC()
	receipt := Receipt{EntryID: e.ID, RelativePath: m.relative(e.ID, e.Name), Size: size, SHA256: fmt.Sprintf("%x", digest), PublishedAt: now, ExpiresAt: now.Add(ttl)}
	e.Receipt = &receipt
	if err := m.save(e); err != nil {
		e.Receipt = nil
		return Receipt{}, err
	}
	if err := root.Link(part, e.Name); err != nil {
		e.Receipt = nil
		return Receipt{}, errors.Join(err, m.save(e))
	}
	return w.confirmLinked(root, staged, pending)
}

// confirmLinked runs with both writer and manager locked after the final link is installed.
func (w *Writer) confirmLinked(root *os.Root, staged os.FileInfo, pending bool) (Receipt, error) {
	m, e := w.manager, w.entry
	w.pendingDelivery = pending
	final, err := regular(root, e.Name)
	if err != nil {
		return Receipt{}, err
	}
	if !os.SameFile(staged, final) {
		e.Receipt = nil
		return Receipt{}, errors.Join(errors.New("temp: published file was replaced"), m.save(e))
	}
	if err := m.confirm(e); err != nil {
		return Receipt{}, err
	}
	e.writing = false
	if pending {
		e.holds++
	}
	if err := removeFile(root, e.Name+".part"); err != nil {
		slog.Warn("Published Temp staging name could not be removed", "entryId", e.ID, "error", err)
	}
	return *e.Receipt, nil
}

// Close aborts an unpublished write. If the final link was installed before
// an error committing the receipt, reconcile first. Only ordinary publications
// can be delivered by recovering their receipt without a batch callback.
func (w *Writer) Close() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	var err error
	if w.file != nil {
		err = w.file.Close()
		w.file = nil
	}
	m, e := w.manager, w.entry
	m.mu.Lock()
	defer m.mu.Unlock()
	if !e.writing {
		return err
	}
	e.writing = false
	if recoveryErr := m.reconcile(e); recoveryErr != nil {
		return errors.Join(err, recoveryErr)
	}
	if !e.Published || w.pendingDelivery {
		return errors.Join(err, m.remove(e))
	}
	return err
}
