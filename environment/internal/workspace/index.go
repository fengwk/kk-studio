package workspace

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

type indexLock struct {
	indexPath string
	lockPath  string
	file      *os.File
	info      os.FileInfo
	active    bool
}

// acquireIndexLock takes Git's standard <index>.lock via O_EXCL. Existing locks are never removed.
func acquireIndexLock(indexPath string) (*indexLock, error) {
	lockPath := indexPath + ".lock"
	file, err := os.OpenFile(lockPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return nil, fmt.Errorf("acquire worktree index.lock: %w", err)
	}
	info, err := file.Stat()
	if err != nil {
		_ = file.Close()
		_ = os.Remove(lockPath)
		return nil, err
	}
	return &indexLock{indexPath: indexPath, lockPath: lockPath, file: file, info: info, active: true}, nil
}

func (l *indexLock) release() {
	if l == nil || !l.active {
		return
	}
	if l.file != nil {
		_ = l.file.Close()
		l.file = nil
	}
	// Only remove the exact lock inode this guard created, never a replacement or user lock.
	if current, err := os.Lstat(l.lockPath); err == nil && os.SameFile(current, l.info) {
		_ = os.Remove(l.lockPath)
	}
	l.active = false
}

func (l *indexLock) prepare(resultPath string) error {
	result, err := os.Open(resultPath)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(l.file, result)
	if copyErr == nil {
		copyErr = l.file.Sync()
	}
	closeErr := errors.Join(result.Close(), l.file.Close())
	l.file = nil
	if err := errors.Join(copyErr, closeErr); err != nil {
		return err
	}
	current, err := os.Lstat(l.lockPath)
	if err != nil || !os.SameFile(current, l.info) {
		return fmt.Errorf("index.lock identity changed before install")
	}
	return nil
}

// Publish without overwriting a concurrent creation. Keep the lock until the gitfile is published.
func (l *indexLock) installMissing(resultPath string) error {
	if err := l.prepare(resultPath); err != nil {
		return err
	}
	return os.Link(l.lockPath, l.indexPath)
}

func (l *indexLock) replaceWith(resultPath string) error {
	if err := l.prepare(resultPath); err != nil {
		return err
	}
	if err := os.Rename(l.lockPath, l.indexPath); err != nil {
		return fmt.Errorf("atomically replace worktree index: %w", err)
	}
	l.active = false
	return nil
}

type treeEntry struct {
	mode string
	oid  string
}

func (m *Manager) treeEntries(ctx context.Context, sessionID int64, commit string) (map[string]treeEntry, error) {
	entries := make(map[string]treeEntry)
	if commit == "" {
		return entries, nil
	}
	out, err := m.runGit(ctx, m.root, nil, nil, 32<<20, m.bareArgs(sessionID, "ls-tree", "-r", "-z", "--full-tree", commit)...)
	if err != nil {
		return nil, err
	}
	for _, raw := range bytes.Split(out, []byte{0}) {
		if len(raw) == 0 {
			continue
		}
		header, name, ok := strings.Cut(string(raw), "\t")
		fields := strings.Fields(header)
		if !ok || len(fields) != 3 {
			return nil, fmt.Errorf("unexpected git ls-tree entry")
		}
		entries[name] = treeEntry{mode: fields[0], oid: fields[2]}
	}
	return entries, nil
}

// prepareSyncedIndex runs on a private index copy while the caller holds the real index.lock.
// Clean entries are advanced from oldCommit to newCommit; staged/conflict entries stay unchanged.
func (m *Manager) prepareSyncedIndex(ctx context.Context, sessionID int64, adminDir, wt, oldCommit, newCommit string) (resultPath string, changed bool, resultErr error) {
	if oldCommit != "" && oldCommit == newCommit {
		return "", false, nil
	}
	workCopy, err := os.CreateTemp(adminDir, ".index-sync-")
	if err != nil {
		return "", false, err
	}
	workCopyPath := workCopy.Name()
	_ = workCopy.Close()
	_ = os.Remove(workCopyPath)
	defer func() {
		if resultErr != nil || !changed {
			_ = os.Remove(workCopyPath)
			_ = os.Remove(workCopyPath + ".lock")
		}
	}()

	indexPath := filepath.Join(adminDir, "index")
	if info, err := os.Lstat(indexPath); err == nil {
		if !info.Mode().IsRegular() {
			return "", false, fmt.Errorf("%w: worktree index is not a regular file", ErrUnsafeContent)
		}
		source, err := os.Open(indexPath)
		if err != nil {
			return "", false, err
		}
		target, err := os.OpenFile(workCopyPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if err != nil {
			_ = source.Close()
			return "", false, err
		}
		_, copyErr := io.Copy(target, source)
		if err := errors.Join(copyErr, source.Close(), target.Close()); err != nil {
			return "", false, err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", false, err
	}

	oldTree, err := m.treeEntries(ctx, sessionID, oldCommit)
	if err != nil {
		return "", false, err
	}
	newTree, err := m.treeEntries(ctx, sessionID, newCommit)
	if err != nil {
		return "", false, err
	}
	gitArgs := func(args ...string) []string {
		return append([]string{"--git-dir=" + adminDir, "--work-tree=" + wt}, args...)
	}
	env := []string{"GIT_INDEX_FILE=" + workCopyPath}
	indexOut, err := m.runGit(ctx, wt, env, nil, 32<<20, gitArgs("ls-files", "--stage", "-z")...)
	if err != nil {
		return "", false, fmt.Errorf("read index copy: %w", err)
	}
	type indexState struct {
		count, nonZero int
		mode, oid      string
	}
	index := make(map[string]indexState)
	for _, raw := range bytes.Split(indexOut, []byte{0}) {
		if len(raw) == 0 {
			continue
		}
		header, name, ok := strings.Cut(string(raw), "\t")
		fields := strings.Fields(header)
		if !ok || len(fields) != 3 {
			return "", false, fmt.Errorf("unexpected index entry")
		}
		state := index[name]
		state.count++
		if fields[2] != "0" {
			state.nonZero++
		} else {
			state.mode, state.oid = fields[0], fields[1]
		}
		index[name] = state
	}

	seen := make(map[string]bool, len(oldTree)+len(newTree))
	var records []string
	for name, oldEntry := range oldTree {
		seen[name] = true
		newEntry, existsInNew := newTree[name]
		if existsInNew && newEntry.mode == oldEntry.mode && newEntry.oid == oldEntry.oid {
			continue
		}
		state, exists := index[name]
		if exists && state.count == 1 && state.nonZero == 0 && state.mode == oldEntry.mode && state.oid == oldEntry.oid {
			if newEntry.oid != "" {
				records = append(records, newEntry.mode+" "+newEntry.oid+"\t"+name+"\x00")
			} else {
				records = append(records, "0 "+strings.Repeat("0", len(oldEntry.oid))+"\t"+name+"\x00")
			}
		}
	}
	for name, newEntry := range newTree {
		if seen[name] {
			continue
		}
		if _, exists := index[name]; !exists {
			records = append(records, newEntry.mode+" "+newEntry.oid+"\t"+name+"\x00")
		}
	}
	if len(records) == 0 {
		return "", false, nil
	}
	if _, err := m.runGit(ctx, wt, env, strings.NewReader(strings.Join(records, "")), 4096,
		gitArgs("update-index", "-z", "--index-info")...); err != nil {
		return "", false, fmt.Errorf("update private index copy: %w", err)
	}
	return workCopyPath, true, nil
}
