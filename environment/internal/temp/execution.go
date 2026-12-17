package temp

import (
	"errors"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// ExecutionEntry identifies a hold by the publication identity, not a user path.
type ExecutionEntry struct {
	EntryID   string `json:"entryId"`
	Filename  string `json:"filename"`
	Workspace string `json:"workspace"`
}

func (e ExecutionEntry) Valid() bool {
	return uuid.Canonical(e.EntryID) && validExecutionName(e.Filename) && filepath.IsAbs(e.Workspace) &&
		!strings.ContainsRune(e.Workspace, 0) && filepath.Clean(e.Workspace) == e.Workspace
}

func validExecutionName(name string) bool {
	return validName(name) && utf8.ValidString(name) && strings.IndexFunc(name, unicode.IsControl) < 0
}

// ExecutionInput couples one verified native input path to its manifest hold.
type ExecutionInput struct {
	Entry   ExecutionEntry
	Path    string
	Release func()
}

func (m *Manager) AcquireExecutionInput(cwd, id, filename string) (ExecutionInput, error) {
	workspace, err := resolveWorkspace(cwd)
	if err != nil {
		return ExecutionInput{}, err
	}
	return m.acquireExecution(ExecutionEntry{id, filename, workspace})
}

// AcquireHandoff accepts only managed history.md under the logical or real cwd.
func (m *Manager) AcquireHandoff(cwd, path string) (ExecutionInput, error) {
	if !filepath.IsAbs(path) || strings.ContainsRune(path, 0) || filepath.Base(path) != "history.md" {
		return ExecutionInput{}, ErrNotPublished
	}
	workspace, err := resolveWorkspace(cwd)
	if err != nil {
		return ExecutionInput{}, err
	}
	for _, base := range []string{workspace, filepath.Clean(cwd)} {
		relative, err := filepath.Rel(base, path)
		if err != nil || !filepath.IsLocal(relative) {
			continue
		}
		id := filepath.Base(filepath.Dir(relative))
		if relative == m.relative(id, "history.md") {
			return m.acquireExecution(ExecutionEntry{id, "history.md", workspace})
		}
	}
	return ExecutionInput{}, ErrNotPublished
}

func (m *Manager) acquireExecution(key ExecutionEntry) (ExecutionInput, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e := m.matchExecution(key)
	root, _, err := m.available(e)
	if err != nil {
		return ExecutionInput{}, err
	}
	if err := root.Close(); err != nil {
		return ExecutionInput{}, err
	}
	return ExecutionInput{Entry: key, Path: m.path(e), Release: m.hold(e)}, nil
}

// RestoreExecutionHold re-counts a previously acquired pin. It consults only the
// manifest; an expired entry or an inaccessible user workspace is not probed.
func (m *Manager) RestoreExecutionHold(key ExecutionEntry) (func(), bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e := m.matchExecution(key)
	if e == nil || !e.Published || !e.RemovedAt.IsZero() {
		return nil, false
	}
	return m.hold(e), true
}

func (m *Manager) matchExecution(key ExecutionEntry) *entry {
	if e := m.entries[key.EntryID]; key.Valid() && e != nil && e.Name == key.Filename && e.CWD == key.Workspace {
		return e
	}
	return nil
}

func resolveWorkspace(cwd string) (string, error) {
	if !filepath.IsAbs(cwd) || strings.ContainsRune(cwd, 0) {
		return "", errors.New("temp: absolute workspace without NUL is required")
	}
	return filepath.EvalSymlinks(filepath.Clean(cwd))
}
