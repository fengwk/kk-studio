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
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"sync"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	metadataFile = "daemon.json"
	tokenFile    = "daemon.token"
	maxMetadata  = 16 << 10
	maxToken     = 4 << 10
)

var (
	ErrNotFound  = errors.New("environment card not found; bind it first")
	ErrAmbiguous = errors.New("environment card selector is ambiguous; use deploymentId.environmentId")
	ErrRunning   = errors.New("this environment card already has a running daemon")
)

// Metadata is the local card identity and its Studio trust anchor. It contains no token.
type Metadata struct {
	StudioOrigin    string `json:"studioOrigin"`
	EnvironmentID   int64  `json:"environmentId,string"`
	DeploymentID    string `json:"deploymentId"`
	EnvironmentName string `json:"environmentName"`
	StudioPublicKey string `json:"studioPublicKey"`
}

// Running holds a validated card and the lock for its entire Daemon lifetime.
type Running struct {
	Metadata Metadata
	DataDir  string
	token    string
	lock     native.DirectoryLock
	mu       sync.Mutex
	closed   bool
}

// Token returns the credential for the Studio handshake only.
func (r *Running) Token() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.token
}

func (r *Running) Close() error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return nil
	}
	r.closed = true
	return r.lock.Close()
}

type Store struct{ directory string }

// NewStore locates cards below the current user's absolute home directory.
func NewStore(home string) (Store, error) {
	if !filepath.IsAbs(home) {
		return Store{}, errors.New("an absolute user home directory is required")
	}
	return NewStoreAt(filepath.Join(home, ".kk-studio", "environments"))
}

// NewStoreAt uses an explicit card root whose parent must be private.
func NewStoreAt(root string) (Store, error) {
	if !filepath.IsAbs(root) || filepath.Dir(root) == filepath.Clean(root) {
		return Store{}, errors.New("an absolute card storage directory is required")
	}
	return Store{directory: filepath.Clean(root)}, nil
}

func (s Store) root(create bool) (string, error) {
	root := s.directory
	for _, path := range []string{filepath.Dir(root), root} {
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

// Open resolves an exact name, numeric ID, or deployment-qualified ID and locks the card before reading its token.
func (s Store) Open(selector string) (*Running, error) {
	root, err := s.root(false)
	if err != nil {
		return nil, err
	}
	id, err := resolve(root, selector)
	if err != nil {
		return nil, err
	}
	return s.openID(root, id)
}

func (s Store) openID(root, id string) (*Running, error) {
	dir := filepath.Join(root, id)
	if err := verifyCardDirectory(dir); err != nil {
		return nil, err
	}
	lock, err := native.AcquireDirectoryLock(dir, native.DaemonLockFileName)
	if errors.Is(err, native.ErrDirectoryLockBusy) {
		return nil, ErrRunning
	}
	if err != nil {
		return nil, fmt.Errorf("card daemon.lock: %w", err)
	}
	if err := recoverReplacement(dir); err != nil {
		return nil, errors.Join(err, lock.Close())
	}
	running, err := openLocked(dir, id, lock)
	if err != nil {
		return nil, errors.Join(err, lock.Close())
	}
	return running, nil
}

// Replace publishes a new credential pair under the run lock. The metadata rename
// is the commit point; an interrupted replacement is recovered on the next open.
func (s Store) Replace(existing *Running, replacement Metadata, token string) (err error) {
	if existing == nil {
		return errors.New("an open, locked environment card is required")
	}
	existing.mu.Lock()
	defer existing.mu.Unlock()
	if existing.closed || existing.lock == nil {
		return errors.New("an open, locked environment card is required")
	}
	id := existing.Metadata.Selector()
	if existing.Metadata.EnvironmentID <= 0 || !uuid.Canonical(existing.Metadata.DeploymentID) {
		return errors.New("invalid existing environment card")
	}
	root, err := s.root(false)
	if err != nil {
		return err
	}
	dir := filepath.Join(root, id)
	if filepath.Clean(existing.DataDir) != dir {
		return errors.New("environment card belongs to a different store")
	}
	if err := verifyPrivate(dir, true); err != nil {
		return fmt.Errorf("card directory: %w", err)
	}
	if err := replacement.validate(id); err != nil {
		return fmt.Errorf("replacement metadata: %w", err)
	}
	if !validToken(token) {
		return errors.New("replacement token has invalid format")
	}
	current, err := readMetadata(dir, id)
	if err != nil {
		return err
	}
	currentToken, err := readPrivateFile(dir, tokenFile, maxToken)
	if err != nil {
		return err
	}
	if current != existing.Metadata || string(currentToken) != existing.token {
		return errors.New("environment card changed since it was opened")
	}

	stage := filepath.Join(dir, ".replace-"+uuid.New())
	if err := makePrivateDirectory(stage); err != nil {
		return fmt.Errorf("stage environment card replacement: %w", err)
	}
	defer func() { err = errors.Join(err, os.RemoveAll(stage)) }()
	data, err := json.Marshal(replacement)
	if err != nil {
		return errors.New("cannot encode replacement card metadata")
	}
	if err := native.WritePrivateFile(filepath.Join(stage, metadataFile), append(data, '\n')); err != nil {
		return fmt.Errorf("stage daemon.json: %w", err)
	}
	if err := native.WritePrivateFile(filepath.Join(stage, tokenFile), []byte(token)); err != nil {
		return fmt.Errorf("stage daemon.token: %w", err)
	}
	if err := native.WritePrivateFile(filepath.Join(stage, "previous.token"), currentToken); err != nil {
		return fmt.Errorf("stage previous daemon.token: %w", err)
	}
	pending := filepath.Join(dir, pendingReplacement)
	if err := publishDirectory(stage, pending); err != nil {
		return fmt.Errorf("stage replacement journal: %w", err)
	}
	if err := os.Rename(filepath.Join(pending, tokenFile), filepath.Join(dir, tokenFile)); err != nil {
		return errors.Join(fmt.Errorf("publish daemon.token: %w", err), recoverReplacement(dir))
	}
	if err := os.Rename(filepath.Join(pending, metadataFile), filepath.Join(dir, metadataFile)); err != nil {
		return errors.Join(fmt.Errorf("publish daemon.json: %w", err), recoverReplacement(dir))
	}
	if err := os.RemoveAll(pending); err != nil {
		return fmt.Errorf("clean up committed replacement journal: %w", err)
	}
	existing.Metadata = replacement
	existing.token = token
	return nil
}

const pendingReplacement = ".rebind"

func recoverReplacement(dir string) error {
	pending := filepath.Join(dir, pendingReplacement)
	if err := verifyPrivate(pending, true); errors.Is(err, os.ErrNotExist) {
		return nil
	} else if err != nil {
		return fmt.Errorf("read replacement journal: %w", err)
	}
	if _, err := os.Lstat(filepath.Join(pending, metadataFile)); err == nil {
		previous, err := readPrivateFile(pending, "previous.token", maxToken)
		if err != nil {
			return err
		}
		if err := native.WritePrivateFile(filepath.Join(dir, tokenFile), previous); err != nil {
			return fmt.Errorf("restore previous daemon.token: %w", err)
		}
		// Once the old token is restored, removing the staged metadata makes cleanup restartable.
		if err := os.Remove(filepath.Join(pending, metadataFile)); err != nil {
			return fmt.Errorf("finish restoring previous credentials: %w", err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("inspect replacement journal: %w", err)
	}
	return os.RemoveAll(pending)
}

// Check validates credentials and returns the card location without creating locks or recovering a rebind.
func (s Store) Check(selector string) (Metadata, string, error) {
	root, err := s.root(false)
	if err != nil {
		return Metadata{}, "", err
	}
	id, err := resolve(root, selector)
	if err != nil {
		return Metadata{}, "", err
	}
	dir := filepath.Join(root, id)
	if err := verifyCardDirectory(dir); err != nil {
		return Metadata{}, "", err
	}
	if err := checkReplacement(dir); err != nil {
		return Metadata{}, "", err
	}
	metadata, _, err := readCredentials(dir, id, true)
	if err != nil {
		return Metadata{}, "", err
	}
	if metadata.Selector() != selector && strconv.FormatInt(metadata.EnvironmentID, 10) != selector && metadata.EnvironmentName != selector {
		return Metadata{}, "", ErrNotFound
	}
	return metadata, dir, nil
}

func checkReplacement(dir string) error {
	_, err := os.Lstat(filepath.Join(dir, pendingReplacement))
	switch {
	case err == nil:
		return errors.New("environment card rebind is pending; finish the rebind or start the daemon to recover it")
	case errors.Is(err, os.ErrNotExist):
		return nil
	default:
		return fmt.Errorf("inspect replacement journal: %w", err)
	}
}

func verifyCardDirectory(dir string) error {
	if err := verifyPrivate(dir, true); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return ErrNotFound
		}
		return fmt.Errorf("card directory: %w", err)
	}
	return nil
}

// Selector identifies the card even when multiple deployments use the same number.
func (m Metadata) Selector() string {
	return Selector(m.DeploymentID, m.EnvironmentID)
}

// Selector scopes local resources by the authenticated deployment and environment.
func Selector(deployment string, environment int64) string {
	return deployment + "." + strconv.FormatInt(environment, 10)
}

func validSelector(selector string) bool {
	deployment, number, ok := strings.Cut(selector, ".")
	return ok && uuid.Canonical(deployment) && id.Valid(number)
}

func resolve(root, selector string) (string, error) {
	if validSelector(selector) {
		return selector, nil
	}
	number, parseErr := id.Parse(selector)
	return findCard(root, func(m Metadata) bool {
		if parseErr == nil {
			return m.EnvironmentID == number
		}
		return m.EnvironmentName == selector
	})
}

func findCard(root string, matches func(Metadata) bool) (string, error) {
	entries, err := os.ReadDir(root)
	if err != nil {
		return "", fmt.Errorf("list environment cards: %w", err)
	}
	var match string
	for _, entry := range entries {
		key := entry.Name()
		if !validSelector(key) {
			continue
		}
		dir := filepath.Join(root, key)
		if err := verifyPrivate(dir, true); err != nil {
			return "", fmt.Errorf("card directory: %w", err)
		}
		metadata, err := readMetadata(dir, key)
		if err != nil {
			return "", err
		}
		if matches(metadata) {
			if match != "" {
				return "", ErrAmbiguous
			}
			match = key
		}
	}
	if match == "" {
		return "", ErrNotFound
	}
	return match, nil
}

func openLocked(dir, id string, lock native.DirectoryLock) (*Running, error) {
	metadata, token, err := readCredentials(dir, id, false)
	if err != nil {
		return nil, err
	}
	return &Running{Metadata: metadata, DataDir: dir, token: token, lock: lock}, nil
}

func readCredentials(dir, id string, readOnly bool) (Metadata, string, error) {
	metadataHandle, err := openPrivateFile(dir, metadataFile)
	if err != nil {
		return Metadata{}, "", err
	}
	defer metadataHandle.Close()
	tokenHandle, err := openPrivateFile(dir, tokenFile)
	if err != nil {
		return Metadata{}, "", err
	}
	defer tokenHandle.Close()

	if readOnly {
		// Rebind publishes fresh files by rename. Keep both files open to pin their identities,
		// then prove they were both current at the journal-free observation below. This also
		// catches a replacement or rollback that finished after either file was opened.
		if err := checkReplacement(dir); err != nil {
			return Metadata{}, "", err
		}
		for _, file := range []*os.File{metadataHandle, tokenHandle} {
			opened, err := file.Stat()
			if err != nil {
				return Metadata{}, "", err
			}
			current, err := os.Lstat(file.Name())
			if err != nil {
				return Metadata{}, "", err
			}
			if !os.SameFile(opened, current) {
				return Metadata{}, "", errors.New("environment card changed during check; run the check again")
			}
		}
	}
	data, err := readCardFile(metadataHandle, maxMetadata)
	if err != nil {
		return Metadata{}, "", err
	}
	metadata, err := decodeMetadata(data, id)
	if err != nil {
		return Metadata{}, "", err
	}
	token, err := readCardFile(tokenHandle, maxToken)
	if err != nil {
		return Metadata{}, "", err
	}
	if !validToken(string(token)) {
		return Metadata{}, "", errors.New("daemon.token: invalid token format")
	}
	return metadata, string(token), nil
}

func readMetadata(dir, id string) (Metadata, error) {
	data, err := readPrivateFile(dir, metadataFile, maxMetadata)
	if err != nil {
		return Metadata{}, err
	}
	return decodeMetadata(data, id)
}

func decodeMetadata(data []byte, id string) (Metadata, error) {
	var out Metadata
	var number string
	if !decodeFields(data, map[string]*string{
		"studioOrigin": &out.StudioOrigin, "environmentId": &number, "deploymentId": &out.DeploymentID,
		"environmentName": &out.EnvironmentName, "studioPublicKey": &out.StudioPublicKey,
	}) {
		return Metadata{}, errors.New("daemon.json: invalid card metadata JSON")
	}
	if !out.parseEnvironmentID(number) {
		return Metadata{}, errors.New("daemon.json: invalid environmentId")
	}
	if err := out.validate(id); err != nil {
		return Metadata{}, fmt.Errorf("daemon.json: %w", err)
	}
	return out, nil
}

func (m *Metadata) parseEnvironmentID(value string) bool {
	number, err := id.Parse(value)
	if err != nil {
		return false
	}
	m.EnvironmentID = number
	return true
}

func (m Metadata) validate(id string) error {
	if m.EnvironmentID <= 0 || !uuid.Canonical(m.DeploymentID) || m.Selector() != id {
		return errors.New("card scope does not match the card directory")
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
		return errors.New("the Studio public key must be a base64-encoded 32-byte X25519 key")
	}
	return nil
}

func validToken(value string) bool {
	return value != "" && len(value) <= maxToken && utf8.ValidString(value) &&
		!strings.ContainsFunc(value, func(r rune) bool { return unicode.IsControl(r) || unicode.IsSpace(r) })
}

func readPrivateFile(dir, name string, limit int64) ([]byte, error) {
	file, err := openPrivateFile(dir, name)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	return readCardFile(file, limit)
}

func openPrivateFile(dir, name string) (*os.File, error) {
	path := filepath.Join(dir, name)
	if err := verifyPrivate(path, false); err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	file, err := openCardFileForRead(path)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	return file, nil
}

func readCardFile(file *os.File, limit int64) ([]byte, error) {
	data, err := readBounded(file, limit)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", filepath.Base(file.Name()), err)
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
