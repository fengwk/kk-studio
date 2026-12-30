// Package skillstore owns <card>/skills/<skill id>/, the single installed copy of each
// Studio-managed skill. One daemon process owns a card, so in-process locks are sufficient.
package skillstore

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skillset"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	// MaxArchiveBytes bounds a complete ZIP including headers.
	MaxArchiveBytes = 144 << 20

	directoryName = "skills"
	recordName    = ".kk-studio-skill.json"
	stagePrefix   = ".tmp-"
	maxRecord     = 8 << 10
)

// Error codes reported to Studio. They never carry a path or an argument.
const (
	CodeDigestMismatch  = "DIGEST_MISMATCH"
	CodeInvalidPackage  = "INVALID_PACKAGE"
	CodePackageTooLarge = "PACKAGE_TOO_LARGE"
	CodeInvalidSkill    = "INVALID_SKILL"
	CodeNameMismatch    = "NAME_MISMATCH"
	CodeInstallFailed   = "INSTALL_FAILED"
	CodeRemoveFailed    = "REMOVE_FAILED"
)

type codedError struct {
	code string
	err  error
}

func (e *codedError) Error() string { return e.err.Error() }
func (e *codedError) Unwrap() error { return e.err }

func coded(code, message string) error { return &codedError{code, errors.New(message)} }

// Code returns the safe error code of a failed Install.
func Code(err error) string {
	if failure := (*codedError)(nil); errors.As(err, &failure) {
		return failure.code
	}
	return CodeInstallFailed
}

// record is written into every installed skill directory.
type record struct {
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
	Name   string `json:"name"`
}

// Store reads and replaces the installed skills of one Environment card.
type Store struct {
	card    string
	sync    chan struct{} // held by one synchronization
	builtin Item
	swap    sync.RWMutex // keeps readers away from the moment between two renames
}

// Open removes staging directories left by an interrupted daemon. The caller holds the card.
// A directory that cannot be removed is never reported as installed, so it does not stop the daemon.
func Open(card string) (*Store, error) {
	if !filepath.IsAbs(card) || strings.ContainsRune(card, 0) {
		return nil, errors.New("environment card root must be an absolute path")
	}
	s := &Store{card: filepath.Clean(card), sync: make(chan struct{}, 1)}
	if err := s.installBuiltin(); err != nil {
		return nil, err
	}
	root, entries, err := s.list()
	if err != nil {
		slog.Error("skill directory could not be read", "error", err)
		return s, nil
	}
	if root == nil {
		return s, nil
	}
	defer root.Close()
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), stagePrefix) {
			if err := root.RemoveAll(entry.Name()); err != nil {
				slog.Warn("interrupted skill installation could not be deleted", "error", err)
			}
		}
	}
	return s, nil
}

// Lock waits for exclusive ownership of the synchronization and returns its release function.
func (s *Store) Lock(ctx context.Context) (func(), error) {
	select {
	case s.sync <- struct{}{}:
		return func() { <-s.sync }, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// Installed lists the complete installations ordered by ID.
func (s *Store) Installed() ([]*protocol.SkillPackage, error) {
	s.swap.RLock()
	defer s.swap.RUnlock()
	root, entries, err := s.list()
	if err != nil || root == nil {
		return nil, err
	}
	defer root.Close()
	var installed []*protocol.SkillPackage
	for _, entry := range entries {
		skillID, err := id.Parse(entry.Name())
		if err != nil {
			continue
		}
		installation, _, err := read(root, skillID)
		if err != nil {
			slog.Warn("incomplete skill ignored", "skillId", entry.Name(), "error", err)
			continue
		}
		installed = append(installed, installation)
	}
	sort.Slice(installed, func(i, j int) bool { return installed[i].GetId() < installed[j].GetId() })
	return installed, nil
}

// Read returns the metadata of one installed skill, or os.ErrNotExist.
func (s *Store) Read(skillID int64) (Package, error) {
	if skillID <= 0 {
		return Package{}, errors.New("skill ID must be positive")
	}
	s.swap.RLock()
	defer s.swap.RUnlock()
	root, err := s.open(false)
	if err != nil {
		return Package{}, err
	}
	if root == nil {
		return Package{}, os.ErrNotExist
	}
	defer root.Close()
	_, file, err := read(root, skillID)
	return file, err
}

// Retain deletes everything under skills/ whose name is not in keep. It attempts every entry and
// returns the ID of the first skill that could not be deleted.
func (s *Store) Retain(keep map[int64]struct{}) (failedID int64, failure error) {
	root, entries, err := s.list()
	if err != nil || root == nil {
		return 0, err
	}
	defer root.Close()
	for _, entry := range entries {
		name := entry.Name()
		skillID, parseErr := id.Parse(name)
		if _, retained := keep[skillID]; parseErr == nil && retained {
			continue
		}
		if err := s.remove(root, name); err != nil && failure == nil {
			failure = err
			if parseErr == nil {
				failedID = skillID
			}
		}
	}
	return failedID, failure
}

// Install verifies archive against the package and replaces the whole skill directory. On error
// the previous installation is unchanged.
func (s *Store) Install(ctx context.Context, pkg *protocol.SkillPackage, archive []byte) (err error) {
	if !ValidPackage(pkg) {
		return coded(CodeInvalidPackage, "invalid skill package metadata")
	}
	files, err := inspect(pkg, archive)
	if err != nil {
		return err
	}
	root, err := s.open(true)
	if err != nil {
		return err
	}
	defer root.Close()
	stage := stagePrefix + uuid.New()
	if err := root.Mkdir(stage, 0o700); err != nil {
		return err
	}
	defer func() { err = errors.Join(err, root.RemoveAll(stage)) }()
	if err := extract(ctx, root, stage, files); err != nil {
		return err
	}
	manifest, err := readManifest(root, stage, pkg.GetName())
	if err != nil {
		return err
	}
	for _, f := range files {
		if f.Name != manifestName {
			_, rest, _ := strings.Cut(f.Name, "/")
			number, _, _ := strings.Cut(rest, "/")
			index, _ := strconv.Atoi(number) // canonical index checked by inspect
			if index >= len(manifest.Skills) {
				return coded(CodeInvalidPackage, "undeclared skill directory")
			}
		}
	}
	body, err := json.Marshal(record{SHA256: pkg.GetSha256(), Size: pkg.GetSize(), Name: pkg.GetName()})
	if err != nil {
		return err
	}
	if err := writeFile(root, filepath.Join(stage, recordName), 0o600, strings.NewReader(string(body))); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	return s.replace(root, stage, strconv.FormatInt(pkg.GetId(), 10))
}

// ValidPackage checks the metadata Studio declares for one package.
func ValidPackage(pkg *protocol.SkillPackage) bool {
	return pkg.GetId() > 0 && validDigest(pkg.GetSha256()) &&
		pkg.GetSize() > 0 && pkg.GetSize() <= MaxArchiveBytes && skillset.ValidName(pkg.GetName()) && pkg.GetName() != "builtin"
}

func (s *Store) replace(root *os.Root, stage, id string) error {
	old := stagePrefix + uuid.New()
	s.swap.Lock()
	err := root.Rename(id, old)
	replaced := err == nil
	if replaced || errors.Is(err, os.ErrNotExist) {
		err = root.Rename(stage, id)
		if err != nil && replaced {
			err = errors.Join(err, root.Rename(old, id))
		}
	}
	s.swap.Unlock()
	if err != nil || !replaced {
		return err
	}
	if err := root.RemoveAll(old); err != nil {
		// The new version is complete; the next synchronization or start deletes the rest.
		slog.Warn("replaced skill could not be deleted yet", "skillId", id, "error", err)
	}
	return nil
}

// remove hides the entry before deleting it, so a partial deletion is never seen as installed.
func (s *Store) remove(root *os.Root, name string) error {
	hidden := name
	if !strings.HasPrefix(name, stagePrefix) {
		hidden = stagePrefix + uuid.New()
		s.swap.Lock()
		err := root.Rename(name, hidden)
		s.swap.Unlock()
		if err != nil {
			return err
		}
	}
	return root.RemoveAll(hidden)
}

// open returns the confined skills directory, or nil when it is absent and create is false.
func (s *Store) open(create bool) (*os.Root, error) {
	card, err := os.OpenRoot(s.card)
	if err != nil {
		return nil, fmt.Errorf("open environment card root: %w", err)
	}
	defer card.Close()
	info, err := card.Lstat(directoryName)
	if errors.Is(err, os.ErrNotExist) {
		if !create {
			return nil, nil
		}
		if err := card.Mkdir(directoryName, 0o700); err != nil {
			return nil, err
		}
		info, err = card.Lstat(directoryName)
	}
	if err != nil {
		return nil, err
	}
	if !info.IsDir() {
		return nil, errors.New("environment skill directory is not a real directory")
	}
	return card.OpenRoot(directoryName)
}

func (s *Store) list() (*os.Root, []os.DirEntry, error) {
	root, err := s.open(false)
	if err != nil || root == nil {
		return nil, nil, err
	}
	directory, err := root.Open(".")
	if err != nil {
		return nil, nil, errors.Join(err, root.Close())
	}
	entries, err := directory.ReadDir(-1)
	if err := errors.Join(err, directory.Close()); err != nil {
		return nil, nil, errors.Join(err, root.Close())
	}
	return root, sortEntries(entries), nil
}

func read(root *os.Root, skillID int64) (*protocol.SkillPackage, Package, error) {
	id := strconv.FormatInt(skillID, 10)
	info, err := root.Lstat(id)
	if err != nil {
		return nil, Package{}, err
	}
	if !info.IsDir() {
		return nil, Package{}, errors.New("skill is not a real directory")
	}
	body, _, err := skillset.ReadFile(root, filepath.Join(id, recordName), maxRecord, false)
	if err != nil {
		return nil, Package{}, err
	}
	var saved record
	if err := json.Unmarshal(body, &saved); err != nil {
		return nil, Package{}, errors.New("invalid skill installation record")
	}
	installation := &protocol.SkillPackage{Id: skillID, Sha256: saved.SHA256, Size: saved.Size, Name: saved.Name}
	if !ValidPackage(installation) {
		return nil, Package{}, errors.New("invalid skill installation record")
	}
	file, err := readManifest(root, id, saved.Name)
	if err != nil {
		return nil, Package{}, err
	}
	return installation, file, nil
}

func writeFile(root *os.Root, path string, mode os.FileMode, content io.Reader) error {
	file, err := root.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, mode)
	if err != nil {
		return err
	}
	_, err = io.Copy(file, content)
	if err == nil {
		err = file.Sync()
	}
	return errors.Join(err, file.Close())
}

func validDigest(value string) bool {
	decoded, err := hex.DecodeString(value)
	return err == nil && len(decoded) == 32 && strings.ToLower(value) == value
}
