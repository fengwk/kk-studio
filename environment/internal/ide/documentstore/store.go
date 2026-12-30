// Package documentstore owns shared IDE drafts for one Daemon environment.
// The Daemon must exclusively own the private state directory and use one Store
// per environment. Callers authorize environment access before opening paths.
// No view, workspace or editor owns a draft.
//
// Content-changing saves use same-directory replacement on Linux, macOS and
// Windows (NTFS), only for writable, single-link regular files with preservable
// permissions. macOS rejects ACLs, flags and xattrs; Windows verifies owner,
// group, DACL and access-control labels on the staged file and rejects extra
// data streams and extended attributes. Windows does not promise to copy
// audit-only SACL entries. The Windows state directory must inherit a private
// DACL. Use a local filesystem with reliable file IDs and atomic replacement.
//
// The final disk check and rename are not an OS compare-and-swap. Uncoordinated
// processes can race checks and publication, including edits through already
// open handles. Callers needing stronger guarantees must coordinate all writers
// and directory changes. The Store is not a path authorization mechanism.
//
// Disk publication precedes draft cleanup. Interrupted saves can leave both
// the published disk bytes and the old draft; do not retry blindly. Inspect both
// versions and use Revert to confirm the disk bytes, or retain/export the draft.
// A process crash during staging can leave a .kk-document-* sibling;
// only clean these up after confirming no save is active.
package documentstore

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"unicode/utf8"
)

var (
	ErrRevision    = errors.New("document revision changed")
	ErrDiskChanged = errors.New("document changed on disk")
	ErrInvalidText = errors.New("document is not UTF-8 text")
	ErrNotRegular  = errors.New("document is not a regular file")
	ErrLimit       = errors.New("document store limit exceeded")
	ErrUnsafeSave  = errors.New("cannot safely replace document")
	ErrUncertain   = errors.New("publication could not be confirmed; inspect disk and reopen store")
)

// MaxTextBytes is the hard limit on raw document bytes, including any BOM.
const MaxTextBytes = 2 << 20

// Limits bounds an individual base/draft, and the encoded committed state
// (including checkpoints and metadata). Staging can temporarily use additional space.
type Limits struct {
	MaxTextBytes  int64
	MaxStateBytes int64
}

// Document is a detached snapshot. Use its Path, not the original alias, in
// subsequent calls. Revision is a compare-and-swap token, not a per-file count.
type Document struct {
	Path                    string
	Base, Draft, Checkpoint []byte
	Revision                uint64
	Dirty                   bool
}

// Digest identifies exact bytes, including any BOM and line endings.
type Digest [sha256.Size]byte

// Store serializes calls including disk checks and state publication. Release
// clean documents with Forget when no longer needed; dirty ones never expire.
type Store struct {
	mu        sync.Mutex
	dir       string
	private   []privateDir
	limits    Limits
	clock     uint64
	docs      map[string]record
	uncertain bool
}

type record struct {
	Document
	Identity fileID
	observed diskStamp // transient disk observation, not draft ownership
}

// New opens a dedicated private directory (creating its final component if
// absent). Its parent must already exist. Pass the private Daemon data directory
// as an additional protected root when it is broader than the state directory.
// Invalid state fails closed.
func New(dir string, limits Limits, privateRoots ...string) (*Store, error) {
	if limits.MaxTextBytes <= 0 || limits.MaxStateBytes < int64(minStateSize) || limits.MaxStateBytes == math.MaxInt64 {
		return nil, ErrLimit
	}
	dir, err := prepareStateDir(dir)
	if err != nil {
		return nil, err
	}
	limits.MaxTextBytes = min(limits.MaxTextBytes, MaxTextBytes)
	s := &Store{dir: dir, limits: limits, docs: make(map[string]record)}
	for _, root := range append([]string{dir}, privateRoots...) {
		p, err := filepath.EvalSymlinks(root)
		if err != nil {
			return nil, err
		}
		if !validPath(p) {
			return nil, os.ErrInvalid
		}
		info, err := os.Stat(p)
		if err != nil {
			return nil, err
		}
		if !info.IsDir() {
			return nil, os.ErrInvalid
		}
		s.private = append(s.private, privateDir{p, info})
	}
	if err = s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

// Open resolves aliases and loads a snapshot if one is not already tracked.
// Use Refresh to observe disk changes to a tracked document. A retained draft
// keeps its canonical Path even if its file was removed or replaced.
func (s *Store) Open(path string) (Document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.uncertain {
		return Document{}, ErrUncertain
	}
	if !validPath(path) || s.privatePath(path) {
		return Document{}, os.ErrInvalid
	}
	p, err := filepath.EvalSymlinks(path)
	if err != nil {
		if prior, ok := s.docs[path]; ok && errors.Is(err, os.ErrNotExist) {
			return clone(prior.Document), nil
		}
		return Document{}, err
	}
	if !validPath(p) || s.privatePath(p) {
		return Document{}, os.ErrInvalid
	}
	if prior, ok := s.docs[path]; ok && prior.Dirty {
		return clone(prior.Document), nil
	}
	if prior, ok := s.docs[p]; ok {
		return clone(prior.Document), nil
	}
	disk, err := s.disk(p)
	if err != nil {
		return Document{}, err
	}
	for _, prior := range s.docs {
		if prior.Identity == disk.id {
			if s.privatePath(prior.Path) {
				return Document{}, os.ErrInvalid
			}
			return clone(prior.Document), nil
		}
	}
	d := record{Document: Document{Path: p, Base: disk.data, Draft: disk.data}, Identity: disk.id}
	return s.commit(d, false)
}

// Read returns a snapshot by canonical Path without consulting disk.
func (s *Store) Read(path string) (Document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.uncertain {
		return Document{}, ErrUncertain
	}
	if d, ok := s.docs[path]; ok {
		return clone(d.Document), nil
	}
	return Document{}, os.ErrNotExist
}

// ListDirty returns canonical paths in lexical order, without loading copies of text.
func (s *Store) ListDirty() ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.uncertain {
		return nil, ErrUncertain
	}
	var paths []string
	for path, d := range s.docs {
		if d.Dirty {
			paths = append(paths, path)
		}
	}
	slices.Sort(paths)
	return paths, nil
}

// ReadDisk reads the current regular UTF-8 file by canonical Path. It neither
// updates the base nor drops a draft and can be used for conflict presentation.
func (s *Store) ReadDisk(path string) ([]byte, Digest, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, err := s.disk(path)
	if err != nil {
		return nil, Digest{}, err
	}
	return d.data, sha256.Sum256(d.data), nil
}

// Update atomically replaces the draft and optional opaque checkpoint.
func (s *Store) Update(path string, expectedRevision uint64, draft, checkpoint []byte) (Document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, err := s.expect(path, expectedRevision)
	if err != nil {
		return Document{}, err
	}
	if int64(len(draft)) > s.limits.MaxTextBytes || int64(len(checkpoint)) > s.limits.MaxStateBytes {
		return Document{}, ErrLimit
	}
	if !validText(draft) {
		return Document{}, ErrInvalidText
	}
	d.Draft, d.Checkpoint, d.Dirty = bytes.Clone(draft), bytes.Clone(checkpoint), true
	return s.commit(d, false)
}

// Save checks identity and exact base bytes before atomically replacing a
// writable single-link file. It never writes through an alias. A file already
// equal to the draft still has to match the base. See ErrUncertain for failures
// after disk publication; the draft can be recovered and compared explicitly.
func (s *Store) Save(path string, expectedRevision uint64) (Document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, err := s.expect(path, expectedRevision)
	if err != nil {
		return Document{}, err
	}
	if s.clock == math.MaxUint64 {
		return Document{}, ErrLimit
	}
	disk, err := s.disk(path)
	if err != nil {
		return Document{}, diskConflict(err)
	}
	if d.Identity != disk.id || !bytes.Equal(d.Base, disk.data) {
		return Document{}, ErrDiskChanged
	}
	if !d.Dirty {
		return clone(d.Document), nil
	}
	if !bytes.Equal(d.Base, d.Draft) {
		id, err := s.replace(d)
		if err != nil {
			return Document{}, err
		}
		d.Identity = id
	}
	changed := !bytes.Equal(d.Base, d.Draft)
	d.Base, d.Checkpoint, d.Dirty, d.observed = d.Draft, nil, false, diskStamp{}
	result, err := s.commit(d, false)
	if changed && err != nil {
		return Document{}, errors.Join(ErrUncertain, err)
	}
	return result, err
}

// Revert explicitly abandons the draft in favor of the exact disk bytes the
// caller confirmed. Unlike Save it may accept a replaced regular file.
func (s *Store) Revert(path string, expectedRevision uint64, expectedDiskDigest Digest) (Document, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, err := s.expect(path, expectedRevision)
	if err != nil {
		return Document{}, err
	}
	disk, err := s.disk(path)
	if err != nil {
		return Document{}, diskConflict(err)
	}
	if sha256.Sum256(disk.data) != expectedDiskDigest || s.claimed(path, disk.id) {
		return Document{}, ErrDiskChanged
	}
	d.Base, d.Draft, d.Checkpoint, d.Dirty, d.Identity, d.observed = disk.data, disk.data, nil, false, disk.id, diskStamp{}
	return s.commit(d, false)
}

// Discard explicitly drops a snapshot, including drafts for missing or invalid
// files, without modifying disk. Use Revert when accepting observed disk text.
func (s *Store) Discard(path string, expectedRevision uint64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, err := s.expect(path, expectedRevision)
	if err != nil {
		return err
	}
	if !d.Dirty {
		delete(s.docs, path)
		return nil
	}
	_, err = s.commit(d, true)
	return err
}

// Forget releases a clean snapshot if it is still at the given revision.
func (s *Store) Forget(path string, expectedRevision uint64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	d, ok := s.docs[path]
	if !ok || d.Revision != expectedRevision {
		return ErrRevision
	}
	if !d.Dirty {
		delete(s.docs, path)
	}
	return nil
}

func (s *Store) expect(path string, rev uint64) (record, error) {
	if s.uncertain {
		return record{}, ErrUncertain
	}
	if d, ok := s.docs[path]; ok && d.Revision == rev {
		return d, nil
	}
	return record{}, ErrRevision
}

type privateDir struct {
	path string
	info os.FileInfo
}

func (s *Store) privateName(path string) bool {
	for _, dir := range s.private {
		if rel, err := filepath.Rel(dir.path, path); err == nil && filepath.IsLocal(rel) {
			return true
		}
	}
	return false
}

func (s *Store) privatePath(path string) bool {
	if s.privateName(path) {
		return true
	}
	// File identity also catches alternate directory spellings on case-insensitive volumes.
	for p := filepath.Dir(path); p != filepath.Dir(p); p = filepath.Dir(p) {
		if info, err := os.Stat(p); err == nil {
			for _, dir := range s.private {
				if os.SameFile(dir.info, info) {
					return true
				}
			}
		}
	}
	return false
}

func validPath(p string) bool {
	return filepath.IsAbs(p) && filepath.Clean(p) == p && utf8.ValidString(p) && !strings.ContainsRune(p, 0) &&
		(runtime.GOOS != "windows" || !strings.ContainsRune(p[len(filepath.VolumeName(p)):], ':'))
}

func validText(b []byte) bool { return utf8.Valid(b) && bytes.IndexByte(b, 0) < 0 }

func clone(d Document) Document {
	d.Base, d.Draft, d.Checkpoint = bytes.Clone(d.Base), bytes.Clone(d.Draft), bytes.Clone(d.Checkpoint)
	return d
}

func diskConflict(err error) error {
	if errors.Is(err, os.ErrNotExist) || errors.Is(err, ErrNotRegular) || errors.Is(err, ErrInvalidText) || errors.Is(err, ErrLimit) || errors.Is(err, os.ErrInvalid) {
		return fmt.Errorf("%w: %w", ErrDiskChanged, err)
	}
	return err
}
