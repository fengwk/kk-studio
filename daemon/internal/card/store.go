// Package card owns the host's bound Environment credentials and per-card startup lock.
package card

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

const (
	metadataFile = "daemon.json"
	tokenFile    = "daemon.token"
	maxMetadata  = 16 << 10
	maxToken     = 4 << 10
)

var (
	ErrNotFound     = errors.New("environment card not found; bind it first")
	ErrAmbiguous    = errors.New("environment card name is ambiguous; use its UUID")
	ErrAlreadyBound = errors.New("environment card already exists")
	ErrRunning      = errors.New("this environment card already has a running daemon")
)

// Metadata is the local card identity and its Studio trust anchor. It contains no token.
type Metadata struct {
	StudioOrigin    string `json:"studioOrigin"`
	EnvironmentID   string `json:"environmentId"`
	EnvironmentName string `json:"environmentName"`
	StudioPublicKey string `json:"studioPublicKey"`
}

// Running holds a validated card and the lock for its entire Daemon lifetime.
type Running struct {
	Metadata Metadata
	DataDir  string
	token    string
	lock     native.DirectoryLock
}

// Token returns the credential for the Studio handshake only.
func (r *Running) Token() string { return r.token }
func (r *Running) Close() error  { return r.lock.Close() }

type Store struct{ home string }

// NewStore locates cards below the current user's absolute home directory.
func NewStore(home string) (Store, error) {
	if !filepath.IsAbs(home) {
		return Store{}, errors.New("an absolute user home directory is required")
	}
	return Store{home: filepath.Clean(home)}, nil
}

func (s Store) root(create bool) (string, error) {
	state := filepath.Join(s.home, ".kk-studio")
	root := filepath.Join(state, "environments")
	for _, path := range []string{state, root} {
		err := verifyPrivate(path, true)
		if errors.Is(err, os.ErrNotExist) {
			if !create {
				return "", ErrNotFound
			}
			err = makePrivateDirectory(path)
			if err == nil || errors.Is(err, os.ErrExist) {
				err = verifyPrivate(path, true)
			}
		}
		if err != nil {
			return "", fmt.Errorf("card storage: %w", err)
		}
	}
	return root, nil
}

// Open resolves an exact name or canonical UUID and locks the card before reading its token.
func (s Store) Open(selector string) (*Running, error) {
	root, err := s.root(false)
	if err != nil {
		return nil, err
	}
	id, err := resolve(root, selector)
	if err != nil {
		return nil, err
	}
	dir := filepath.Join(root, id)
	if err := verifyPrivate(dir, true); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, ErrNotFound
		}
		return nil, fmt.Errorf("card directory: %w", err)
	}
	lock, err := native.AcquireDirectoryLock(dir, native.DaemonLockFileName)
	if errors.Is(err, native.ErrDirectoryLockBusy) {
		return nil, ErrRunning
	}
	if err != nil {
		return nil, fmt.Errorf("card daemon.lock: %w", err)
	}
	running, err := openLocked(dir, id, lock)
	if err != nil {
		return nil, errors.Join(err, lock.Close())
	}
	return running, nil
}

func resolve(root, selector string) (string, error) {
	if id := strings.ToLower(selector); uuid.Canonical(id) {
		return id, nil
	}
	entries, err := os.ReadDir(root)
	if err != nil {
		return "", fmt.Errorf("list environment cards: %w", err)
	}
	var match string
	for _, entry := range entries {
		id := entry.Name()
		if !uuid.Canonical(id) {
			continue
		}
		dir := filepath.Join(root, id)
		if err := verifyPrivate(dir, true); err != nil {
			return "", fmt.Errorf("card directory: %w", err)
		}
		metadata, err := readMetadata(dir, id)
		if err != nil {
			return "", err
		}
		if metadata.EnvironmentName == selector {
			if match != "" {
				return "", ErrAmbiguous
			}
			match = id
		}
	}
	if match == "" {
		return "", ErrNotFound
	}
	return match, nil
}

func openLocked(dir, id string, lock native.DirectoryLock) (*Running, error) {
	metadata, err := readMetadata(dir, id)
	if err != nil {
		return nil, err
	}
	token, err := readPrivateFile(dir, tokenFile, maxToken)
	if err != nil {
		return nil, err
	}
	if !validToken(string(token)) {
		return nil, errors.New("daemon.token: invalid token format")
	}
	return &Running{Metadata: metadata, DataDir: dir, token: string(token), lock: lock}, nil
}

func readMetadata(dir, id string) (Metadata, error) {
	data, err := readPrivateFile(dir, metadataFile, maxMetadata)
	if err != nil {
		return Metadata{}, err
	}
	var out Metadata
	if !decodeFields(data, map[string]*string{
		"studioOrigin": &out.StudioOrigin, "environmentId": &out.EnvironmentID,
		"environmentName": &out.EnvironmentName, "studioPublicKey": &out.StudioPublicKey,
	}) {
		return Metadata{}, errors.New("daemon.json: invalid card metadata JSON")
	}
	if err := out.validate(id); err != nil {
		return Metadata{}, fmt.Errorf("daemon.json: %w", err)
	}
	return out, nil
}

func (m Metadata) validate(id string) error {
	if m.EnvironmentID != id {
		return errors.New("environmentId does not match the card directory")
	}
	if origin, err := trustedOrigin(m.StudioOrigin); err != nil || origin.String() != m.StudioOrigin {
		return errors.New("invalid Studio origin; a trusted channel is required")
	}
	if m.EnvironmentName == "" || strings.TrimSpace(m.EnvironmentName) != m.EnvironmentName ||
		strings.ContainsFunc(m.EnvironmentName, unicode.IsControl) {
		return errors.New("invalid environment name")
	}
	key, err := base64.StdEncoding.Strict().DecodeString(m.StudioPublicKey)
	if err != nil || len(key) != 32 || base64.StdEncoding.EncodeToString(key) != m.StudioPublicKey {
		return errors.New("Studio public key must be a base64-encoded 32-byte X25519 key")
	}
	return nil
}

func validToken(value string) bool {
	return value != "" && len(value) <= maxToken && utf8.ValidString(value) &&
		!strings.ContainsFunc(value, func(r rune) bool { return unicode.IsControl(r) || unicode.IsSpace(r) })
}

func readPrivateFile(dir, name string, limit int64) ([]byte, error) {
	path := filepath.Join(dir, name)
	if err := verifyPrivate(path, false); err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	file, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	defer file.Close()
	data, err := readBounded(file, limit)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	return data, nil
}

func readBounded(input io.Reader, limit int64) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(input, limit+1))
	if err != nil {
		return nil, errors.New("could not read data")
	}
	if int64(len(data)) > limit {
		return nil, errors.New("data exceeds size limit")
	}
	return data, nil
}

// Decode only the expected string fields, with exact key spelling and no duplicates.
// Decoder diagnostics are deliberately not propagated: values may contain credentials.
func decodeFields(data []byte, fields map[string]*string) bool {
	if !utf8.Valid(data) {
		return false
	}
	d := json.NewDecoder(bytes.NewReader(data))
	if token, err := d.Token(); err != nil || token != json.Delim('{') {
		return false
	}
	for d.More() {
		key, err := d.Token()
		name, ok := key.(string)
		if err != nil || !ok || fields[name] == nil {
			return false
		}
		value, err := d.Token()
		text, ok := value.(string)
		if err != nil || !ok {
			return false
		}
		*fields[name] = text
		delete(fields, name)
	}
	if token, err := d.Token(); err != nil || token != json.Delim('}') || len(fields) != 0 {
		return false
	}
	_, err := d.Token()
	return err == io.EOF
}
