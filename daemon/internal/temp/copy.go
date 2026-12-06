package temp

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"math"
	"os"
	"path/filepath"
	"strings"

	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

const (
	CopyComplete          = "COMPLETE"
	CopyDestinationExists = "DESTINATION_EXISTS"
	CopySizeMismatch      = "SIZE_MISMATCH"
	CopyDigestMismatch    = "DIGEST_MISMATCH"
	CopyFailed            = "FAILED"
	CopyPending           = "PENDING"
	CopyUnknown           = "UNKNOWN"
)

// BeginCopy atomically claims one execution/turn/operation tuple. Existing
// terminal results and in-flight attempts are returned without starting again.
func (m *Manager) BeginCopy(executionID, turnID, operationID string) (string, bool) {
	key, ok := copyKey(executionID, turnID, operationID)
	if !ok {
		return CopyFailed, false
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if status, exists := m.copyOutcomes[key]; exists {
		return status, false
	}
	m.copyOutcomes[key] = CopyPending
	m.copyTimeline = append(m.copyTimeline, key)
	m.trimCopyOutcomes()
	return CopyPending, true
}

// FinishCopy records the outcome before the transport acknowledges it.
func (m *Manager) FinishCopy(executionID, turnID, operationID, status string) {
	if !terminalCopyStatus(status) {
		return
	}
	key, ok := copyKey(executionID, turnID, operationID)
	if !ok {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if _, exists := m.copyOutcomes[key]; !exists {
		m.copyTimeline = append(m.copyTimeline, key)
	}
	m.copyOutcomes[key] = status
	m.trimCopyOutcomes()
}

// CopyStatus returns UNKNOWN until an upload starts or has a terminal result.
func (m *Manager) CopyStatus(executionID, turnID, operationID string) string {
	key, ok := copyKey(executionID, turnID, operationID)
	if !ok {
		return CopyUnknown
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if status, exists := m.copyOutcomes[key]; exists {
		return status
	}
	return CopyUnknown
}

func copyKey(executionID, turnID, operationID string) (string, bool) {
	if !uuid.Canonical(executionID) || !uuid.Canonical(turnID) || !uuid.Canonical(operationID) {
		return "", false
	}
	return executionID + "/" + turnID + "/" + operationID, true
}

func terminalCopyStatus(status string) bool {
	switch status {
	case CopyComplete, CopyDestinationExists, CopySizeMismatch, CopyDigestMismatch, CopyFailed:
		return true
	default:
		return false
	}
}

func (m *Manager) trimCopyOutcomes() {
	for len(m.copyTimeline) > copyOutcomeLimit {
		oldest := m.copyTimeline[0]
		m.copyTimeline = m.copyTimeline[1:]
		if _, exists := m.copyOutcomes[oldest]; exists {
			delete(m.copyOutcomes, oldest)
		}
	}
}

// OpenCopyRead opens a regular file without following a final-component symlink
// and returns its byte size and lowercase SHA-256.
func OpenCopyRead(path string) (*os.File, int64, string, error) {
	root, name, err := openCopyParent(path)
	if err != nil {
		return nil, 0, "", err
	}
	defer root.Close()
	before, err := regular(root, name)
	if err != nil {
		return nil, 0, "", err
	}
	file, err := root.Open(name)
	if err != nil {
		return nil, 0, "", err
	}
	info, err := file.Stat()
	if err != nil || !os.SameFile(before, info) || !info.Mode().IsRegular() {
		return nil, 0, "", errors.Join(err, file.Close(), errors.New("temp: copy source changed while opening"))
	}
	hash := sha256.New()
	if _, err := io.CopyN(hash, file, info.Size()); err != nil {
		return nil, 0, "", errors.Join(err, file.Close())
	}
	var extra [1]byte
	if n, err := file.Read(extra[:]); n != 0 || err != io.EOF {
		return nil, 0, "", errors.Join(err, file.Close(), errors.New("temp: copy source size changed while hashing"))
	}
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		return nil, 0, "", errors.Join(err, file.Close())
	}
	return file, info.Size(), hex.EncodeToString(hash.Sum(nil)), nil
}

// PublishCopy stages bytes beside the destination and hard-links the verified
// file into place, so an existing destination is never overwritten.
func PublishCopy(path string, source io.Reader, size int64, digest string) string {
	if size < 0 || size == math.MaxInt64 || source == nil || !validHex(digest) {
		return CopyFailed
	}
	root, name, err := openCopyParent(path)
	if err != nil {
		return CopyFailed
	}
	defer root.Close()
	part := name + ".part"
	file, err := root.OpenFile(part, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if errors.Is(err, os.ErrExist) {
		return CopyFailed
	}
	if err != nil {
		return CopyFailed
	}
	staged, err := file.Stat()
	if err != nil {
		_ = file.Close()
		return CopyFailed
	}
	cleanup := func() {
		if current, statErr := regular(root, part); statErr == nil && os.SameFile(staged, current) {
			_ = root.Remove(part)
		}
	}
	defer cleanup()

	written, err := io.Copy(file, io.LimitReader(source, size))
	if err != nil {
		_ = file.Close()
		return CopyFailed
	}
	if written != size {
		_ = file.Close()
		return CopySizeMismatch
	}
	var extra [1]byte
	n, readErr := io.ReadFull(source, extra[:])
	if n != 0 || readErr == nil {
		_ = file.Close()
		return CopySizeMismatch
	}
	if readErr != io.EOF {
		_ = file.Close()
		return CopyFailed
	}
	if err := file.Sync(); err != nil {
		_ = file.Close()
		return CopyFailed
	}
	if err := verifyStaged(file, size, digest); err != nil {
		_ = file.Close()
		switch {
		case errors.Is(err, ErrUploadSize):
			return CopySizeMismatch
		case errors.Is(err, ErrUploadDigest):
			return CopyDigestMismatch
		default:
			return CopyFailed
		}
	}
	if err := file.Close(); err != nil {
		return CopyFailed
	}
	current, err := regular(root, part)
	if err != nil || !os.SameFile(staged, current) {
		return CopyFailed
	}
	if _, err := root.Lstat(name); err == nil {
		return CopyDestinationExists
	} else if !errors.Is(err, os.ErrNotExist) {
		return CopyFailed
	}
	if err := root.Link(part, name); err != nil {
		if errors.Is(err, os.ErrExist) {
			return CopyDestinationExists
		}
		return CopyFailed
	}
	final, err := regular(root, name)
	if err != nil || !os.SameFile(staged, final) {
		return CopyFailed
	}
	return CopyComplete
}

func openCopyParent(path string) (*os.Root, string, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path || strings.IndexByte(path, 0) >= 0 {
		return nil, "", errors.New("temp: copy path must be absolute and clean")
	}
	name := filepath.Base(path)
	if name == "." || name == string(filepath.Separator) || name == "" {
		return nil, "", errors.New("temp: copy path must name a file")
	}
	root, err := os.OpenRoot(filepath.Dir(path))
	return root, name, err
}
