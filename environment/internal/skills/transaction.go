package skills

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

type txnIntent struct {
	Version        int     `json:"version"`
	Operation      string  `json:"operation"`
	Directory      string  `json:"directory"`
	Before         *string `json:"before"`
	After          string  `json:"after"`
	HasOld         bool    `json:"hasOld"`
	HasNew         bool    `json:"hasNew"`
	OldContentHash string  `json:"oldContentHash,omitempty"`
	NewContentHash string  `json:"newContentHash,omitempty"`
}

// AcquireCardLock serializes skill publication, discovery and final Local turn
// admission across processes. A nil stopped channel means only ctx cancels.
func AcquireCardLock(ctx context.Context, root string, stopped <-chan struct{}) (native.DirectoryLock, error) {
	if !filepath.IsAbs(root) {
		return nil, errors.New("skills require an absolute card root")
	}
	deadline := time.NewTimer(lockWaitTimeout)
	defer deadline.Stop()
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		lock, err := native.AcquireDirectoryLock(root, native.SkillsLockFileName)
		if !errors.Is(err, native.ErrDirectoryLockBusy) {
			return lock, err
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-stopped:
			return nil, context.Canceled
		case <-deadline.C:
			return nil, native.ErrDirectoryLockTimeout
		case <-time.After(20 * time.Millisecond):
		}
	}
}

func withCardLock(ctx context.Context, card *cardRoot, fn func() error) error {
	lock, err := AcquireCardLock(ctx, card.path, nil)
	if err != nil {
		if ctx.Err() != nil {
			return contextError(ctx)
		}
		if errors.Is(err, native.ErrDirectoryLockTimeout) {
			return fail("LOCK_BUSY", 409, "another skill operation is in progress")
		}
		return internalError("could not acquire the card skills lock", err)
	}
	defer func() { _ = lock.Close() }()
	if err := recoverCard(card); err != nil {
		return err
	}
	return fn()
}

func txnPath(rel string) string {
	if rel == "" {
		return localPath(txnDirName)
	}
	return localPath(txnDirName + "/" + rel)
}

func txnDirExists(card *cardRoot, rel string) (bool, error) {
	info, err := card.root.Lstat(rel)
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return false, errors.New("unexpected non-directory transaction path")
	}
	return true, nil
}

func writeIntent(card *cardRoot, intent txnIntent) error {
	if err := ensureRealDir(card.root, txnPath(""), 0o700); err != nil {
		return err
	}
	data, err := json.Marshal(intent)
	if err != nil {
		return internalError("could not encode transaction intent", err)
	}
	tmp := txnPath("intent.tmp-" + newSkillDirectoryName())
	handle, err := card.root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return internalError("could not create transaction intent", err)
	}
	if _, err := handle.Write(data); err != nil {
		_ = handle.Close()
		_ = card.root.Remove(tmp)
		return internalError("could not write transaction intent", err)
	}
	if err := handle.Sync(); err != nil {
		_ = handle.Close()
		_ = card.root.Remove(tmp)
		return internalError("could not sync transaction intent", err)
	}
	if err := handle.Close(); err != nil {
		_ = card.root.Remove(tmp)
		return internalError("could not close transaction intent", err)
	}
	if err := card.root.Rename(tmp, txnPath(txnIntentFileName)); err != nil {
		_ = card.root.Remove(tmp)
		return internalError("could not publish transaction intent", err)
	}
	syncRoot(card.root)
	return nil
}

func cleanupTxnTemps(card *cardRoot) {
	dir, err := card.root.Open(txnPath(""))
	if err != nil {
		return
	}
	entries, _ := dir.ReadDir(maxSourceFiles + 1)
	_ = dir.Close()
	for _, entry := range entries {
		name := entry.Name()
		if strings.HasPrefix(name, "intent.tmp-") || strings.HasPrefix(name, "manifest.tmp-") {
			_ = card.root.Remove(txnPath(name))
		}
	}
}

func validateManifestData(data []byte) bool {
	if len(data) == 0 || len(data) > maxManifestBytes || !json.Valid(data) {
		return false
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	var top struct {
		Skills *[]json.RawMessage `json:"skills"`
	}
	if err := decoder.Decode(&top); err != nil || top.Skills == nil {
		return false
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return false
	}
	if len(*top.Skills) > maxSkills {
		return false
	}
	for _, raw := range *top.Skills {
		if _, ok := decodeManifestEntry(raw); !ok {
			return false
		}
	}
	return true
}

func validateIntent(intent txnIntent) error {
	if intent.Version != txnVersion || validateDirectoryName(intent.Directory) != nil {
		return errors.New("invalid transaction intent")
	}
	switch intent.Operation {
	case "add":
		if intent.HasOld || !intent.HasNew || intent.OldContentHash != "" || !validContentHash(intent.NewContentHash) {
			return errors.New("invalid add transaction intent")
		}
	case "remove":
		if intent.HasNew || intent.NewContentHash != "" || !validContentHash(intent.OldContentHash) {
			return errors.New("invalid remove transaction intent")
		}
	case "update":
		if intent.HasOld != intent.HasNew {
			return errors.New("invalid update transaction intent")
		}
		if intent.HasNew && (!validContentHash(intent.OldContentHash) || !validContentHash(intent.NewContentHash)) {
			return errors.New("invalid update transaction intent")
		}
	default:
		return errors.New("invalid transaction operation")
	}
	if !validateManifestData([]byte(intent.After)) {
		return errors.New("invalid transaction manifest")
	}
	if intent.Before != nil && !validateManifestData([]byte(*intent.Before)) {
		return errors.New("invalid transaction previous manifest")
	}
	return nil
}

func readIntent(card *cardRoot) (*txnIntent, bool, error) {
	path := txnPath(txnIntentFileName)
	info, err := card.root.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	if !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 || info.Size() > 4*maxManifestBytes {
		return nil, false, errors.New("invalid transaction intent file")
	}
	handle, err := card.root.OpenFile(path, os.O_RDONLY, 0)
	if err != nil {
		return nil, false, err
	}
	defer handle.Close()
	data, err := io.ReadAll(io.LimitReader(handle, 4*maxManifestBytes+1))
	if err != nil || len(data) > 4*maxManifestBytes {
		return nil, false, errors.New("invalid transaction intent file")
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	var intent txnIntent
	if err := decoder.Decode(&intent); err != nil {
		return nil, false, err
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return nil, false, errors.New("invalid transaction intent file")
	}
	if err := validateIntent(intent); err != nil {
		return nil, false, err
	}
	return &intent, true, nil
}

func ambiguousRecovery() error {
	return fail("RECOVERY_AMBIGUOUS", 409, "an unfinished skill transaction cannot be resolved; the card was left untouched")
}

func verifyDirHash(card *cardRoot, rel, expected string) bool {
	abs := filepath.Join(card.path, rel)
	hash, _, err := hashDirectoryPath(abs)
	return err == nil && hash == expected
}

func removeVerifiedDir(card *cardRoot, rel, expected string) error {
	exists, err := txnDirExists(card, rel)
	if err != nil {
		return ambiguousRecovery()
	}
	if !exists {
		return nil
	}
	if expected == "" || !verifyDirHash(card, rel, expected) {
		return ambiguousRecovery()
	}
	if err := card.root.RemoveAll(rel); err != nil {
		return internalError("could not remove verified transaction directory", err)
	}
	return nil
}

func recoverCard(card *cardRoot) error {
	txnDir := txnPath("")
	exists, err := txnDirExists(card, txnDir)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return ambiguousRecovery()
	}
	if !exists {
		return nil
	}
	intent, present, err := readIntent(card)
	if err != nil {
		return ambiguousRecovery()
	}
	if !present {
		entries, readErr := readDirNames(card, txnDir)
		if readErr != nil {
			return ambiguousRecovery()
		}
		for _, name := range entries {
			if strings.HasPrefix(name, "new-") || strings.HasPrefix(name, "old-") {
				return ambiguousRecovery()
			}
		}
		cleanupTxnTemps(card)
		return nil
	}
	currentRaw, currentExists, err := readManifestRaw(card)
	if err != nil {
		return ambiguousRecovery()
	}
	matchesAfter := currentExists && string(currentRaw) == intent.After
	matchesBefore := (!currentExists && intent.Before == nil) ||
		(currentExists && intent.Before != nil && string(currentRaw) == *intent.Before)
	if matchesAfter && matchesBefore {
		return ambiguousRecovery()
	}
	if !matchesAfter && !matchesBefore {
		return ambiguousRecovery()
	}
	targetRel := localPath(skillsDirName + "/" + intent.Directory)
	backupRel := txnPath("old-" + intent.Directory)
	newRel := txnPath("new-" + intent.Directory)
	if matchesAfter {
		if intent.HasNew {
			targetExists, err := txnDirExists(card, targetRel)
			if err != nil || !targetExists || !verifyDirHash(card, targetRel, intent.NewContentHash) {
				return ambiguousRecovery()
			}
		}
		if intent.Operation == "remove" {
			if targetExists, err := txnDirExists(card, targetRel); err != nil || targetExists {
				return ambiguousRecovery()
			}
		}
		if intent.HasOld {
			if err := removeVerifiedDir(card, backupRel, intent.OldContentHash); err != nil {
				return err
			}
		}
		if err := removeVerifiedDir(card, newRel, intent.NewContentHash); err != nil {
			return err
		}
	} else {
		if intent.HasNew {
			if err := removeVerifiedDir(card, newRel, intent.NewContentHash); err != nil {
				return err
			}
		}
		if intent.HasOld {
			backupExists, err := txnDirExists(card, backupRel)
			if err != nil {
				return ambiguousRecovery()
			}
			targetExists, targetErr := txnDirExists(card, targetRel)
			if targetErr != nil {
				return ambiguousRecovery()
			}
			if backupExists {
				if !verifyDirHash(card, backupRel, intent.OldContentHash) {
					return ambiguousRecovery()
				}
				if targetExists {
					if !intent.HasNew || !verifyDirHash(card, targetRel, intent.NewContentHash) {
						return ambiguousRecovery()
					}
					if err := card.root.RemoveAll(targetRel); err != nil {
						return internalError("could not remove staged skill during recovery", err)
					}
				}
				if err := card.root.Rename(backupRel, targetRel); err != nil {
					return ambiguousRecovery()
				}
			} else {
				if !targetExists || !verifyDirHash(card, targetRel, intent.OldContentHash) {
					return ambiguousRecovery()
				}
			}
		} else if intent.HasNew {
			targetExists, err := txnDirExists(card, targetRel)
			if err != nil {
				return ambiguousRecovery()
			}
			if targetExists {
				if !verifyDirHash(card, targetRel, intent.NewContentHash) {
					return ambiguousRecovery()
				}
				if err := card.root.RemoveAll(targetRel); err != nil {
					return internalError("could not remove uncommitted skill", err)
				}
			}
		}
	}
	if err := card.root.Remove(txnPath(txnIntentFileName)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return internalError("could not finish skill transaction recovery", err)
	}
	cleanupTxnTemps(card)
	syncRoot(card.root)
	return nil
}

// requireLocalTurnsIdle runs under the card skills lock so a Local turn cannot
// be admitted between this check and the skill mutation.
func requireLocalTurnsIdle(card *cardRoot) error {
	inUse, err := localjournal.InUse(card.path)
	if err != nil {
		return fail("SKILL_IN_USE", 409, "Local turn usage could not be confirmed")
	}
	if inUse {
		return fail("SKILL_IN_USE", 409, "a Local turn is active or has an unconfirmed exit")
	}
	return nil
}

func readDirNames(card *cardRoot, rel string) ([]string, error) {
	dir, err := card.root.Open(rel)
	if err != nil {
		return nil, err
	}
	entries, err := dir.ReadDir(maxSourceFiles + 1)
	closeErr := dir.Close()
	if err != nil && !errors.Is(err, io.EOF) {
		return nil, err
	}
	if closeErr != nil {
		return nil, closeErr
	}
	names := make([]string, 0, len(entries))
	for _, entry := range entries {
		names = append(names, entry.Name())
	}
	return names, nil
}

type commitRequest struct {
	operation   string
	directory   string
	stageRel    string
	hasOld      bool
	oldHash     string
	hasNew      bool
	newHash     string
	after       []ManifestEntry
	beforeRaw   []byte
	beforeExist bool
}

func commitSkill(card *cardRoot, request commitRequest) error {
	if request.operation == "update" || request.operation == "remove" {
		if err := requireLocalTurnsIdle(card); err != nil {
			return err
		}
	}
	afterData, err := encodeManifest(request.after)
	if err != nil {
		return internalError("could not encode skills.json", err)
	}
	if request.beforeExist && bytes.Equal(request.beforeRaw, afterData) {
		return nil
	}
	intent := txnIntent{
		Version:        txnVersion,
		Operation:      request.operation,
		Directory:      request.directory,
		After:          string(afterData),
		HasOld:         request.hasOld,
		HasNew:         request.hasNew,
		OldContentHash: request.oldHash,
		NewContentHash: request.newHash,
	}
	if request.beforeExist {
		before := string(request.beforeRaw)
		intent.Before = &before
	}
	if err := validateIntent(intent); err != nil {
		return internalError("could not validate skill transaction", err)
	}
	if err := writeIntent(card, intent); err != nil {
		return err
	}
	rollback := func(err error) error {
		if recoverErr := recoverCard(card); recoverErr != nil {
			return errors.Join(err, recoverErr)
		}
		return err
	}
	if err := ensureRealDir(card.root, localPath(skillsDirName), 0o700); err != nil {
		return rollback(err)
	}
	newRel := txnPath("new-" + request.directory)
	backupRel := txnPath("old-" + request.directory)
	targetRel := localPath(skillsDirName + "/" + request.directory)
	if request.hasNew {
		if exists, err := txnDirExists(card, newRel); err != nil || exists {
			return rollback(ambiguousRecovery())
		}
		if err := card.root.Rename(localPath(request.stageRel), newRel); err != nil {
			return rollback(internalError("could not stage skill directory", err))
		}
	}
	if request.hasOld {
		if exists, err := txnDirExists(card, backupRel); err != nil || exists {
			return rollback(ambiguousRecovery())
		}
		if err := card.root.Rename(targetRel, backupRel); err != nil {
			return rollback(internalError("could not preserve existing skill directory", err))
		}
	}
	if request.hasNew {
		if err := card.root.Rename(newRel, targetRel); err != nil {
			return rollback(internalError("could not publish skill directory", err))
		}
	}
	if err := writeManifestAtomic(card, afterData); err != nil {
		return rollback(err)
	}
	if request.hasOld {
		if err := removeVerifiedDir(card, backupRel, request.oldHash); err != nil {
			// The manifest is committed; keep the intent so the next recovery pass can retry cleanup.
			syncRoot(card.root)
			return nil
		}
	}
	if err := card.root.Remove(txnPath(txnIntentFileName)); err != nil && !errors.Is(err, os.ErrNotExist) {
		// The manifest is already committed; leave the intent for the next recovery pass.
		syncRoot(card.root)
		return nil
	}
	cleanupTxnTemps(card)
	syncRoot(card.root)
	return nil
}
