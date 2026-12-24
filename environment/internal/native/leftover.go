package native

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	// A helper whose Daemon died still converges its process scope before it exits.
	leftoverScopeBudget = 5 * time.Second
	leftoverScopePoll   = 100 * time.Millisecond
)

// EnvironmentTempPrefix names temporary directories of one Environment. The data directory
// digest separates copies of the same Environment, because daemon.lock only excludes Daemons
// that share a data directory.
func EnvironmentTempPrefix(kind, environmentID, dataDir string) string {
	digest := sha256.Sum256([]byte(filepath.Clean(dataDir)))
	return kind + environmentID + "-" + hex.EncodeToString(digest[:4]) + "-"
}

// RemoveLeftoverDirectories removes directories that os.MkdirTemp created directly below root
// with prefix, except those inUse reports as busy. It never follows links or touches entries of
// another user. An inUse failure keeps the directory. The caller must hold the lock that
// excludes the process creating these directories. A nil inUse means that lock is sufficient.
func RemoveLeftoverDirectories(root *os.Root, prefix string, inUse func(string) (bool, error)) (busy int, err error) {
	directory, err := root.Open(".")
	if err != nil {
		return 0, err
	}
	names, err := directory.Readdirnames(-1)
	if err := errors.Join(err, directory.Close()); err != nil {
		return 0, err
	}
	var failures []error
	for _, name := range names {
		suffix, ok := strings.CutPrefix(name, prefix)
		if !ok || suffix == "" || strings.Trim(suffix, "0123456789") != "" {
			continue
		}
		info, err := root.Lstat(name)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			failures = append(failures, err)
			continue
		}
		if !info.IsDir() || !isOwnLeftover(info) {
			continue
		}
		path := filepath.Join(root.Name(), name)
		if inUse != nil {
			used, err := inUse(path)
			if err != nil {
				failures = append(failures, fmt.Errorf("cannot inspect leftover directory %s: %w", path, err))
				continue
			}
			if used {
				busy++
				continue
			}
		}
		if err := root.RemoveAll(name); err != nil {
			failures = append(failures, err)
		}
	}
	return busy, errors.Join(failures...)
}

// CleanupProcessState removes process state left by an interrupted Daemon. The caller holds
// daemon.lock and has not started a supervisor. Scopes that are still converging get a bounded
// wait; one that remains alive is kept for the next startup.
func CleanupProcessState(ctx context.Context, environmentID, dataDir string) error {
	return cleanupProcessState(ctx, EnvironmentTempPrefix(stateDirPrefix, environmentID, dataDir), leftoverScopeBudget, processScopeInUse)
}

func cleanupProcessState(ctx context.Context, prefix string, budget time.Duration, inUse func(string) (bool, error)) error {
	root, err := os.OpenRoot(os.TempDir())
	if err != nil {
		return err
	}
	defer root.Close()
	deadline := time.Now().Add(budget)
	for {
		busy, err := RemoveLeftoverDirectories(root, prefix, inUse)
		if busy == 0 {
			return err
		}
		if !time.Now().Before(deadline) {
			slog.Warn("Process state of a live scope retained", "count", busy)
			return err
		}
		select {
		case <-ctx.Done():
			return err
		case <-time.After(leftoverScopePoll):
		}
	}
}
