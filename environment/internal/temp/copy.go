package temp

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"math"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	CopyComplete          = "COMPLETE"
	CopyDestinationExists = "DESTINATION_EXISTS"
	CopySizeMismatch      = "SIZE_MISMATCH"
	CopyDigestMismatch    = "DIGEST_MISMATCH"
	CopyFailed            = "FAILED"
	CopyPending           = "PENDING"
	CopyUnknown           = "UNKNOWN"
	CopyNotStarted        = "NOT_STARTED"
)

const CopyOperationTimeout = 30 * time.Minute

type copyReceipt struct {
	status    string
	expiresAt time.Time
}

func (m *Manager) pruneExpiredCopiesLocked(now time.Time) {
	for id, receipt := range m.copyOutcomes {
		if receipt.status != CopyPending && !now.Before(receipt.expiresAt) {
			delete(m.copyOutcomes, id)
		}
	}
}

// BeginCopy atomically claims one execution/turn/operation tuple. Existing
// terminal results and in-flight attempts are returned without starting again.
func (m *Manager) BeginCopy(executionID, controlID, operationID string) (string, bool) {
	key, ok := copyKey(executionID, controlID, operationID)
	if !ok {
		return CopyFailed, false
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.now()
	m.pruneExpiredCopiesLocked(now)
	if receipt, exists := m.copyOutcomes[key]; exists {
		return receipt.status, false
	}
	if m.copyAdmissions[key] > 0 {
		delete(m.copyAdmissions, key)
	}
	if _, previouslyAdmitted := m.copyHistory[key]; previouslyAdmitted {
		return CopyUnknown, false
	}
	if len(m.copyOutcomes)+len(m.copyAdmissions) >= copyOutcomeLimit {
		return CopyUnknown, false
	}
	m.rememberCopyReferenceLocked(key)
	m.copyOutcomes[key] = copyReceipt{status: CopyPending, expiresAt: now.Add(CopyOperationTimeout + 5*time.Minute)}
	return CopyPending, true
}

// MarkCopyAdmitted records the grant admission before the capability handler is scheduled.
func (m *Manager) MarkCopyAdmitted(executionID, controlID, operationID string) bool {
	key, ok := copyKey(executionID, controlID, operationID)
	if !ok {
		return false
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.pruneExpiredCopiesLocked(m.now())
	if _, exists := m.copyOutcomes[key]; exists {
		return true
	}
	if count := m.copyAdmissions[key]; count > 0 {
		m.copyAdmissions[key] = count + 1
		return true
	}
	if _, previouslyAdmitted := m.copyHistory[key]; previouslyAdmitted || len(m.copyOutcomes)+len(m.copyAdmissions) >= copyOutcomeLimit {
		return false
	}
	if m.copyAdmissions == nil {
		m.copyAdmissions = make(map[string]int)
	}
	m.copyAdmissions[key] = 1
	return true
}

// ReleaseCopyAdmitted reclaims one unconsumed pre-handler admission slot without
// disturbing concurrent admissions for the same key or already-started outcomes.
func (m *Manager) ReleaseCopyAdmitted(executionID, controlID, operationID string) {
	key, ok := copyKey(executionID, controlID, operationID)
	if !ok {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	count := m.copyAdmissions[key]
	if count <= 1 {
		delete(m.copyAdmissions, key)
		return
	}
	m.copyAdmissions[key] = count - 1
}

// ReconcileCopyAbsent records absence only when this process has never admitted the operation.
func (m *Manager) ReconcileCopyAbsent(executionID, controlID, operationID string) string {
	key, ok := copyKey(executionID, controlID, operationID)
	if !ok {
		return CopyUnknown
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.now()
	m.pruneExpiredCopiesLocked(now)
	if receipt, exists := m.copyOutcomes[key]; exists {
		if receipt.status == CopyPending || now.Before(receipt.expiresAt) {
			return receipt.status
		}
		return CopyUnknown
	}
	if m.copyAdmissions[key] > 0 {
		return CopyUnknown
	}
	if m.copyHistoryIncomplete {
		return CopyUnknown
	}
	if _, previouslyAdmitted := m.copyHistory[key]; previouslyAdmitted {
		return CopyUnknown
	}
	if len(m.copyOutcomes)+len(m.copyAdmissions) >= copyOutcomeLimit || !m.rememberCopyReferenceLocked(key) {
		return CopyUnknown
	}
	m.copyOutcomes[key] = copyReceipt{status: CopyNotStarted, expiresAt: now.Add(CopyOperationTimeout + 5*time.Minute)}
	return CopyNotStarted
}

// FinishCopy records the outcome before the transport acknowledges it.
func (m *Manager) FinishCopy(executionID, controlID, operationID, status string) {
	if !terminalCopyStatus(status) {
		return
	}
	key, ok := copyKey(executionID, controlID, operationID)
	if !ok {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if receipt, exists := m.copyOutcomes[key]; exists && receipt.status == CopyPending {
		receipt.status = status
		m.copyOutcomes[key] = receipt
	}
}

// CopyStatus returns UNKNOWN until an upload starts or has a terminal result.
func (m *Manager) CopyStatus(executionID, controlID, operationID string) string {
	key, ok := copyKey(executionID, controlID, operationID)
	if !ok {
		return CopyUnknown
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if receipt, exists := m.copyOutcomes[key]; exists && (receipt.status == CopyPending || m.now().Before(receipt.expiresAt)) {
		return receipt.status
	}
	return CopyUnknown
}

// rememberCopyReferenceLocked retains recent scoped keys in a bounded ring. Once
// it turns over, missing history cannot safely be called NOT_STARTED; a sufficiently
// old duplicate may no longer be detected.
func (m *Manager) rememberCopyReferenceLocked(key string) bool {
	if m.copyHistory == nil {
		m.copyHistory = make(map[string]struct{})
	}
	if _, exists := m.copyHistory[key]; exists {
		return true
	}
	if len(m.copyHistory) == copyOutcomeLimit {
		oldest := m.copyHistoryOrder[m.copyHistoryNext]
		delete(m.copyHistory, oldest)
		m.copyHistoryOrder[m.copyHistoryNext] = key
		m.copyHistoryNext = (m.copyHistoryNext + 1) % copyOutcomeLimit
		m.copyHistoryIncomplete = true
		m.copyHistory[key] = struct{}{}
		return false
	}
	m.copyHistory[key] = struct{}{}
	m.copyHistoryOrder = append(m.copyHistoryOrder, key)
	return true
}

func copyKey(executionID, controlID, operationID string) (string, bool) {
	if !uuid.Canonical(executionID) || !uuid.Canonical(controlID) || !uuid.Canonical(operationID) {
		return "", false
	}
	return executionID + "/" + controlID + "/" + operationID, true
}

func terminalCopyStatus(status string) bool {
	switch status {
	case CopyComplete, CopyDestinationExists, CopySizeMismatch, CopyDigestMismatch, CopyFailed, CopyUnknown, CopyNotStarted:
		return true
	default:
		return false
	}
}

// OpenCopyRead opens a regular file without following a final-component symlink
// and returns its byte size and lowercase SHA-256.
func OpenCopyRead(ctx context.Context, path string) (*os.File, int64, string, error) {
	if err := ctx.Err(); err != nil {
		return nil, 0, "", err
	}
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
	stop := context.AfterFunc(ctx, func() { _ = file.Close() })
	defer stop()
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
	if !stop() || ctx.Err() != nil {
		return nil, 0, "", errors.Join(ctx.Err(), file.Close())
	}
	return file, info.Size(), hex.EncodeToString(hash.Sum(nil)), nil
}

// PublishCopy stages bytes beside the destination and hard-links the verified
// file into place, so an existing destination is never overwritten.
func PublishCopy(path string, source io.Reader, size int64, digest string, permit func() bool) string {
	if size < 0 || size == math.MaxInt64 || source == nil || !validHex(digest) {
		return CopyFailed
	}
	root, name, err := openCopyParent(path)
	if err != nil {
		return CopyFailed
	}
	defer root.Close()
	file, part, err := createCopyStageFile(root, name)
	if err != nil {
		return CopyFailed
	}
	staged, err := file.Stat()
	if err != nil {
		_ = file.Close()
		_ = root.Remove(part)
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
	if !permit() {
		return CopyFailed
	}
	if err := root.Link(part, name); err != nil {
		if errors.Is(err, os.ErrExist) {
			return CopyDestinationExists
		}
		return CopyUnknown
	}
	final, err := regular(root, name)
	if err != nil || !os.SameFile(staged, final) {
		return CopyUnknown
	}
	return CopyComplete
}

func createCopyStageFile(root *os.Root, name string) (*os.File, string, error) {
	for range 4 {
		part := copyStageName(name, uuid.New())
		file, err := root.OpenFile(part, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
		if errors.Is(err, os.ErrExist) {
			continue
		}
		return file, part, err
	}
	return nil, "", os.ErrExist
}

func copyStageName(name, id string) string {
	suffix := ".part." + id
	prefix := name
	if !strings.HasPrefix(prefix, ".") {
		prefix = "." + prefix
	}
	const maxNameBytes = 255
	if maxPrefix := maxNameBytes - len(suffix); len(prefix) > maxPrefix {
		prefix = truncateUTF8Bytes(prefix, maxPrefix)
		if prefix == "" || prefix == "." || prefix == ".." {
			prefix = ".copy"
		}
	}
	return prefix + suffix
}

func truncateUTF8Bytes(value string, limit int) string {
	if len(value) <= limit {
		return value
	}
	end := 0
	for index, r := range value {
		size := utf8.RuneLen(r)
		if index+size > limit {
			break
		}
		end = index + size
	}
	return value[:end]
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
