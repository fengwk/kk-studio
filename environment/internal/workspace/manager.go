// Package workspace manages per-Session bare Git repositories, immutable Thread worktrees,
// content checkpoints and read-only comparison material on an Environment-local persistent root.
package workspace

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	DefaultMaxFileBytes     int64 = 8 << 20
	DefaultMaxTotalBytes    int64 = 256 << 20
	DefaultMaxMaterialBytes int64 = 4 << 20
)

var (
	ErrGitUnavailable     = errors.New("git is unavailable")
	ErrInvalidArgument    = errors.New("invalid workspace argument")
	ErrCommitUnavailable  = errors.New("workspace commit is unavailable")
	ErrUnsafeContent      = errors.New("workspace contains unsafe content")
	ErrNestedRepository   = errors.New("nested Git repository is not checkpointable")
	ErrSensitivePath      = errors.New("workspace path is sensitive")
	ErrUnsafeGitConfig    = errors.New("workspace Git configuration is untrusted")
	ErrWorkspaceUnhealthy = errors.New("managed workspace is unhealthy")
	ErrDirectoryConflict  = errors.New("workspace directory already exists and is not managed here")
	ErrMaterialTooLarge   = errors.New("workspace material exceeds read limit")
)

type Capability struct {
	GitAvailable bool
	GitVersion   string
	Reason       string
}

type Status struct {
	SessionID string
	ThreadID  string
	Directory string
	Commit    string
	Healthy   bool
	Reason    string
}

type SnapshotResult struct {
	Commit          string
	ReusedOperation bool
	ReusedTree      bool
}

type ChangeKind string

const (
	ChangeAdded       ChangeKind = "ADDED"
	ChangeModified    ChangeKind = "MODIFIED"
	ChangeDeleted     ChangeKind = "DELETED"
	ChangeTypeChanged ChangeKind = "TYPE_CHANGED"
)

type FileChange struct {
	Path string
	Kind ChangeKind
}

type Material struct {
	BaseCommit    string
	SourceCommit  string
	TargetCommit  string
	SourceChanges []FileChange
	TargetChanges []FileChange
}

type Option func(*Manager) error

func WithGitPath(path string) Option {
	return func(m *Manager) error {
		if strings.TrimSpace(path) == "" {
			return fmt.Errorf("%w: empty Git path", ErrInvalidArgument)
		}
		m.gitPath = path
		m.gitPathExplicit = true
		return nil
	}
}

func WithLimits(maxFileBytes, maxTotalBytes, maxMaterialBytes int64) Option {
	return func(m *Manager) error {
		if maxFileBytes <= 0 || maxTotalBytes <= 0 || maxMaterialBytes <= 0 {
			return fmt.Errorf("%w: limits must be positive", ErrInvalidArgument)
		}
		m.maxFileBytes = maxFileBytes
		m.maxTotalBytes = maxTotalBytes
		m.maxMaterialBytes = maxMaterialBytes
		return nil
	}
}

type Manager struct {
	root             string
	gitPath          string
	gitPathExplicit  bool
	maxFileBytes     int64
	maxTotalBytes    int64
	maxMaterialBytes int64
	mu               sync.Mutex
	sessionLocks     map[string]*sync.Mutex
}

func NewManager(root string, opts ...Option) (*Manager, error) {
	if root == "" || !filepath.IsAbs(root) || filepath.Clean(root) != root || filepath.Dir(root) == root {
		return nil, fmt.Errorf("%w: root must be a clean non-volume-root absolute path", ErrInvalidArgument)
	}
	m := &Manager{
		root:             root,
		maxFileBytes:     DefaultMaxFileBytes,
		maxTotalBytes:    DefaultMaxTotalBytes,
		maxMaterialBytes: DefaultMaxMaterialBytes,
		sessionLocks:     make(map[string]*sync.Mutex),
	}
	for _, opt := range opts {
		if opt == nil {
			return nil, fmt.Errorf("%w: nil option", ErrInvalidArgument)
		}
		if err := opt(m); err != nil {
			return nil, err
		}
	}
	if info, err := os.Lstat(root); err == nil {
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return nil, fmt.Errorf("%w: root must be a real directory", ErrInvalidArgument)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("inspect workspace root: %w", err)
	}
	return m, nil
}

func (m *Manager) lockSession(sessionID string) func() {
	m.mu.Lock()
	lock, ok := m.sessionLocks[sessionID]
	if !ok {
		lock = &sync.Mutex{}
		m.sessionLocks[sessionID] = lock
	}
	m.mu.Unlock()
	lock.Lock()
	return lock.Unlock
}

func (m *Manager) executable() (string, error) {
	if m.gitPathExplicit {
		return m.gitPath, nil
	}
	path, err := exec.LookPath("git")
	if err != nil {
		return "", ErrGitUnavailable
	}
	return path, nil
}

func (m *Manager) Probe(ctx context.Context) (Capability, error) {
	path, err := m.executable()
	if err != nil {
		return Capability{Reason: "GIT_NOT_FOUND"}, nil
	}
	cmd := exec.CommandContext(ctx, path, "--version")
	cmd.Env = cleanGitEnv(nil)
	var output bytes.Buffer
	cmd.Stdout = &output
	cmd.Stderr = io.Discard
	if err := cmd.Run(); err != nil {
		if ctx.Err() != nil {
			return Capability{}, ctx.Err()
		}
		return Capability{Reason: "GIT_VERSION_FAILED"}, nil
	}
	return Capability{GitAvailable: true, GitVersion: strings.TrimSpace(output.String())}, nil
}

// VerifyExistingDirectory verifies an existing user-selected absolute directory without
// creating files or running Git. It returns the resolved canonical directory path.
func (m *Manager) VerifyExistingDirectory(path string) (string, error) {
	if path == "" || !filepath.IsAbs(path) || filepath.Clean(path) != path {
		return "", fmt.Errorf("%w: directory must be an absolute clean path", ErrInvalidArgument)
	}
	info, err := os.Stat(path)
	if err != nil {
		return "", fmt.Errorf("verify existing directory: %w", err)
	}
	if !info.IsDir() {
		return "", fmt.Errorf("%w: path is not a directory", ErrInvalidArgument)
	}
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", fmt.Errorf("resolve existing directory: %w", err)
	}
	return resolved, nil
}

func (m *Manager) controlPaths() (hooksDir, templateDir string) {
	base := filepath.Join(m.root, ".kk-studio-git-control")
	return filepath.Join(base, "hooks"), filepath.Join(base, "templates")
}

func (m *Manager) ensureControlDirs() error {
	base := filepath.Join(m.root, ".kk-studio-git-control")
	for _, dir := range []string{m.root, base} {
		if err := ensureRealDir(dir, 0o700); err != nil {
			return err
		}
	}
	hooks, templates := m.controlPaths()
	for _, dir := range []string{hooks, templates} {
		if err := ensureRealDir(dir, 0o700); err != nil {
			return err
		}
	}
	return nil
}

func ensureRealDir(path string, perm os.FileMode) error {
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		if err := os.MkdirAll(path, perm); err != nil {
			return err
		}
		info, err = os.Lstat(path)
	}
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("%w: directory path is not a real directory: %s", ErrUnsafeContent, path)
	}
	return nil
}

type boundedBuffer struct {
	buf      bytes.Buffer
	limit    int
	overflow bool
}

func (b *boundedBuffer) Write(p []byte) (int, error) {
	original := len(p)
	remaining := b.limit - b.buf.Len()
	if remaining <= 0 {
		b.overflow = true
		return original, nil
	}
	if len(p) > remaining {
		_, _ = b.buf.Write(p[:remaining])
		b.overflow = true
		return original, nil
	}
	_, _ = b.buf.Write(p)
	return original, nil
}

type gitCommandError struct {
	err    error
	stderr string
}

func (e *gitCommandError) Error() string {
	if e.stderr == "" {
		return e.err.Error()
	}
	return e.err.Error() + ": " + e.stderr
}

func (e *gitCommandError) Unwrap() error { return e.err }

func cleanGitEnv(extra []string) []string {
	base := os.Environ()
	env := make([]string, 0, len(base)+len(extra)+12)
	for _, item := range base {
		if strings.HasPrefix(item, "GIT_") {
			continue
		}
		env = append(env, item)
	}
	env = append(env,
		"GIT_CONFIG_NOSYSTEM=1",
		"GIT_CONFIG_SYSTEM="+os.DevNull,
		"GIT_CONFIG_GLOBAL="+os.DevNull,
		"GIT_TERMINAL_PROMPT=0",
		"GIT_NO_REPLACE_OBJECTS=1",
		"GIT_LITERAL_PATHSPECS=1",
		"LC_ALL=C",
	)
	merged := append(env, extra...)
	lastIndex := make(map[string]int, len(merged))
	for index, item := range merged {
		key, _, _ := strings.Cut(item, "=")
		lastIndex[key] = index
	}
	result := make([]string, 0, len(merged))
	for index, item := range merged {
		key, _, _ := strings.Cut(item, "=")
		if lastIndex[key] == index {
			result = append(result, item)
		}
	}
	return result
}

func (m *Manager) runGit(ctx context.Context, workDir string, extraEnv []string, stdin io.Reader, maxOutput int, args ...string) ([]byte, error) {
	exe, err := m.executable()
	if err != nil {
		return nil, err
	}
	if err := m.ensureControlDirs(); err != nil {
		return nil, err
	}
	hooks, templates := m.controlPaths()
	fixed := []string{
		"--no-pager",
		"-c", "core.hooksPath=" + hooks,
		"-c", "init.templateDir=" + templates,
		"-c", "commit.gpgsign=false",
		"-c", "tag.gpgsign=false",
		"-c", "core.fsmonitor=false",
		"-c", "protocol.ext.allow=never",
	}
	cmd := exec.CommandContext(ctx, exe, append(fixed, args...)...)
	if workDir != "" {
		cmd.Dir = workDir
	} else {
		cmd.Dir = m.root
	}
	cmd.Env = cleanGitEnv(extraEnv)
	cmd.Stdin = stdin
	stdout := &boundedBuffer{limit: maxOutput}
	if maxOutput <= 0 {
		stdout.limit = 64 << 20
	}
	stderr := &boundedBuffer{limit: 2048}
	cmd.Stdout = stdout
	cmd.Stderr = stderr
	err = cmd.Run()
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, &gitCommandError{err: err, stderr: strings.TrimSpace(stderr.buf.String())}
	}
	if stdout.overflow {
		return nil, fmt.Errorf("git output exceeds limit")
	}
	return stdout.buf.Bytes(), nil
}

func validateIDs(sessionID, threadID string) error {
	if !uuid.Canonical(sessionID) || !uuid.Canonical(threadID) {
		return fmt.Errorf("%w: session and thread IDs must be canonical UUIDs", ErrInvalidArgument)
	}
	return nil
}

func (m *Manager) sessionDir(sessionID string) string {
	return filepath.Join(m.root, "sessions", sessionID)
}

func (m *Manager) repoDir(sessionID string) string {
	return filepath.Join(m.sessionDir(sessionID), "repository.git")
}

func (m *Manager) threadDir(sessionID, threadID string) string {
	return filepath.Join(m.sessionDir(sessionID), "threads", threadID)
}

func branchName(threadID string) string   { return "threads/" + threadID }
func branchRef(threadID string) string    { return "refs/heads/" + branchName(threadID) }
func shortCommitRev(commit string) string { return commit + "^{commit}" }

func (m *Manager) bareArgs(sessionID string, args ...string) []string {
	return append([]string{"--git-dir=" + m.repoDir(sessionID)}, args...)
}
