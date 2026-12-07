package temp

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"image"
	_ "image/gif"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"os"
	"regexp"
	"strings"

	_ "golang.org/x/image/webp"
)

var (
	ErrUploadSize   = errors.New("temp: staged size mismatch")
	ErrUploadDigest = errors.New("temp: staged SHA-256 mismatch")
	ErrUploadMedia  = errors.New("temp: unsupported or mismatched media")
	ErrUploadInput  = errors.New("temp: invalid upload metadata")
)

// Upload identifies a single publication. Key is a SHA-256 hex key derived by
// the authorization authority from the operation ID and its trusted placement.
// Never use a browser-supplied key, even if it is syntactically valid.
type Upload struct {
	Key, SHA256, MediaType string
	Size                   int64
}

// Use the same media token alphabet as the authenticated control report.
var uploadMediaType = regexp.MustCompile(`^[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+$`)

func (u Upload) valid() bool {
	return validHex(u.Key) && validHex(u.SHA256) && u.Size >= 0 && len(u.MediaType) <= 128 &&
		uploadMediaType.MatchString(u.MediaType)
}

func validHex(s string) bool {
	b, err := hex.DecodeString(s)
	return err == nil && len(b) == sha256.Size && hex.EncodeToString(b) == s
}

func verifyStaged(file io.ReaderAt, size int64, digest string) error {
	if size < 0 || !validHex(digest) {
		return ErrUploadInput
	}
	hash := sha256.New()
	n, err := io.Copy(hash, io.NewSectionReader(file, 0, size+1))
	if err != nil {
		return err
	}
	if n != size {
		return ErrUploadSize
	}
	if hex.EncodeToString(hash.Sum(nil)) != digest {
		return ErrUploadDigest
	}
	return nil
}

// ReserveUpload returns either a staged writer or its existing publication.
// Closing a failed write releases the operation. A published operation is not
// reusable until its deletion tombstone is retired.
func (m *Manager) ReserveUpload(cwd, name string, upload Upload) (*Writer, *Receipt, error) {
	if !upload.valid() || !validName(name) || len(name) > 240 || strings.TrimSpace(name) == "" {
		return nil, nil, ErrUploadInput
	}
	return m.reserve(cwd, name, upload.Size, &upload)
}

// LookupUpload reconciles an interrupted publication without staging new data.
func (m *Manager) LookupUpload(key string) (Receipt, string, string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e := m.uploads[key]
	if e == nil {
		return Receipt{}, "", "", ErrNotPublished
	}
	r, err := m.uploadReceipt(e)
	if err != nil {
		return Receipt{}, "", "", err
	}
	return *r, e.Name, e.Upload.MediaType, nil
}

func (m *Manager) uploadReceipt(e *entry) (*Receipt, error) {
	if e.writing {
		return nil, ErrUploadBusy
	}
	if err := m.reconcile(e); err != nil {
		return nil, err
	}
	root, _, err := m.available(e, true)
	if err != nil {
		return nil, err
	}
	root.Close()
	r := *e.Receipt
	return &r, nil
}

// OpenRead opens an authorized managed entry and pins it until release. The
// path is resolved from the manifest, not from the caller. Close the file first.
func (m *Manager) OpenRead(id string) (*os.File, Receipt, func(), error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e := m.entries[id]
	file, err := m.openRead(e)
	if err != nil {
		return nil, Receipt{}, nil, err
	}
	return file, *e.Receipt, m.hold(e), nil
}

func (m *Manager) openRead(e *entry) (*os.File, error) {
	root, before, err := m.available(e, true)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	file, err := root.Open(e.Name)
	if err != nil {
		return nil, err
	}
	after, err := file.Stat()
	if err != nil || !os.SameFile(before, after) || after.Size() != e.Receipt.Size {
		return nil, errors.Join(ErrRemoved, err, file.Close())
	}
	return file, nil
}

// validateMedia probes actual staged bytes, without decoding pixels. Generic
// attachments are opaque; recognized images also obey the image pixel budget
// if the browser declares them as generic data.
func validateMedia(file io.ReaderAt, size int64, declared string) error {
	var prefix [512]byte
	n, err := file.ReadAt(prefix[:], 0)
	if err != nil && !errors.Is(err, io.EOF) {
		return err
	}
	sniffed := http.DetectContentType(prefix[:n])
	if !strings.HasPrefix(declared, "image/") && !strings.HasPrefix(sniffed, "image/") {
		return nil
	}
	config, format, err := image.DecodeConfig(io.NewSectionReader(file, 0, size))
	if err != nil || config.Width < 1 || config.Height < 1 ||
		int64(config.Width) > 40_000_000/int64(config.Height) ||
		(strings.HasPrefix(declared, "image/") && declared != "image/"+format) {
		return ErrUploadMedia
	}
	return nil
}
