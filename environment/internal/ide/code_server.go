package ide

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const startupTimeout = 30 * time.Second

// IDEPaths names the private persistent paths owned by the IDE service.
type IDEPaths struct {
	IDEDir        string
	CodeServerDir string
	UserDataDir   string
	ExtensionsDir string
	RuntimeDir    string
	ConfigFile    string
	ViewsDir      string
}

// CodeServerSession identifies one ready, authenticated code-server generation.
type CodeServerSession struct {
	Host            string
	Port            int
	Cookie          string
	PID             int
	Generation      uint64
	ManagementToken string
}

// BridgeCredentials are passed only to the managed code-server launch. The
// documents credential is consumed by Node before spawning extension hosts.
type BridgeCredentials struct {
	URL            string
	Token          string
	DocumentsToken string
}

// CodeServerManager owns one private code-server process and its management API.
type CodeServerManager interface {
	EnsureStarted(context.Context) (*CodeServerSession, error)
	Session() *CodeServerSession
	Diagnostics() string
	Stop(context.Context) error
	Close(context.Context) error
	RegisterView(context.Context, string, int64, string) (*ManagedViewInspection, error)
	InspectView(context.Context, string, int64) (*ManagedViewInspection, error)
	CloseView(context.Context, string, int64, ManagedViewCloseMode) (*ManagedViewCloseResult, error)
	ListViews(context.Context) ([]ManagedViewInspection, error)
	OnUnexpectedExit(func(uint64))
	OnExitFailure(func(uint64, error))
}

// IDEPathsFor derives private IDE storage below the configured daemon data directory.
func IDEPathsFor(cfg config.DaemonConfig) IDEPaths {
	ideDir := filepath.Join(cfg.DataDir, "ide")
	codeServerDir := filepath.Join(ideDir, "code-server")
	return IDEPaths{
		IDEDir: ideDir, CodeServerDir: codeServerDir,
		UserDataDir:   filepath.Join(codeServerDir, "user-data"),
		ExtensionsDir: filepath.Join(codeServerDir, "extensions"),
		RuntimeDir:    filepath.Join(codeServerDir, "runtime"),
		ConfigFile:    filepath.Join(codeServerDir, "config.yaml"),
		ViewsDir:      filepath.Join(ideDir, "views"),
	}
}

type codeServerManager struct {
	cfg                        config.DaemonConfig
	paths                      IDEPaths
	processes                  native.Supervisor
	bridge                     BridgeCredentials
	client                     *http.Client
	mu                         sync.Mutex
	session                    *CodeServerSession
	process                    native.ManagedProcess
	processExit                chan struct{}
	processExitedDuringStartup bool
	starting                   chan struct{}
	startErr                   error
	startCancel                context.CancelFunc
	stopping                   chan struct{}
	stopErr                    error
	closed                     bool
	intentional                bool
	ipcDirectory               string
	generation                 uint64
	listeners                  []func(uint64)
	failureListeners           []func(uint64, error)
	activeWatchers             map[chan struct{}]struct{}
	diagnostics                diagnosticTail
}

// NewCodeServerManager creates a lazy, restartable manager backed by the native supervisor.
func NewCodeServerManager(cfg config.DaemonConfig, processes native.Supervisor, bridge BridgeCredentials) CodeServerManager {
	return &codeServerManager{
		cfg: cfg, paths: IDEPathsFor(cfg), processes: processes, bridge: bridge,
		activeWatchers: make(map[chan struct{}]struct{}),
		client:         &http.Client{Transport: &http.Transport{Proxy: nil, DialContext: (&net.Dialer{Timeout: 2 * time.Second}).DialContext}, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }},
	}
}

// EnsureStarted shares a startup attempt; canceling a waiter does not cancel the service-owned start.
func (m *codeServerManager) EnsureStarted(ctx context.Context) (*CodeServerSession, error) {
	for {
		if err := ctx.Err(); err != nil {
			return nil, ErrCancelled
		}
		m.mu.Lock()
		if m.closed {
			m.mu.Unlock()
			return nil, NewError("ide service is closed", "UNAVAILABLE")
		}
		if m.stopping != nil {
			done := m.stopping
			m.mu.Unlock()
			select {
			case <-ctx.Done():
				return nil, ErrCancelled
			case <-done:
				m.mu.Lock()
				err := m.stopErr
				m.mu.Unlock()
				if err != nil {
					return nil, err
				}
				continue
			}
		}
		if m.session != nil {
			session := cloneSession(m.session)
			m.mu.Unlock()
			return session, nil
		}
		if m.starting == nil {
			startCtx, cancel := context.WithTimeout(context.Background(), startupTimeout)
			m.intentional = false
			m.starting = make(chan struct{})
			m.startCancel = cancel
			m.startErr = nil
			go m.runStart(startCtx)
		}
		done := m.starting
		m.mu.Unlock()
		select {
		case <-ctx.Done():
			return nil, ErrCancelled
		case <-done:
			m.mu.Lock()
			if m.closed {
				m.mu.Unlock()
				return nil, NewError("ide service is closed", "UNAVAILABLE")
			}
			if m.intentional || m.stopping != nil {
				err := m.startErr
				m.mu.Unlock()
				if err != nil {
					return nil, err
				}
				return nil, ErrCancelled
			}
			err, session := m.startErr, cloneSession(m.session)
			m.mu.Unlock()
			if err != nil {
				return nil, err
			}
			if session != nil {
				return session, nil
			}
		}
	}
}

func (m *codeServerManager) runStart(ctx context.Context) {
	session, err := m.start(ctx)
	for {
		m.mu.Lock()
		if err == nil && m.processExitedDuringStartup {
			err = NewError("code-server exited during startup", "UNAVAILABLE")
		}
		if err == nil && m.closed {
			err = NewError("ide service is closed", "UNAVAILABLE")
		} else if err == nil && m.intentional {
			err = ErrCancelled
		}
		if err == nil && session != nil && (m.process == nil || m.generation != session.Generation) {
			err = NewError("code-server exited during startup", "UNAVAILABLE")
		}
		if err != nil && session != nil && m.process != nil && m.generation == session.Generation {
			abandon := m.process
			session = nil
			m.mu.Unlock()
			err = m.abandonStart(abandon, err)
			continue
		}
		if err == nil && session != nil {
			m.session = session
		}
		m.startErr = err
		cancel := m.startCancel
		m.startCancel = nil
		done := m.starting
		m.starting = nil
		close(done)
		m.mu.Unlock()
		if cancel != nil {
			cancel()
		}
		return
	}
}

func (m *codeServerManager) start(ctx context.Context) (*CodeServerSession, error) {
	if err := m.terminatePrevious(ctx); err != nil {
		return nil, err
	}
	start, err := prepareStart(m.cfg.DistributionDir, m.paths)
	if err != nil {
		return nil, err
	}
	process, generation, processExit, err := m.launchProcess(ctx, start)
	if err != nil {
		return nil, err
	}
	if err := start.waitForHealth(ctx, m.client, processExit); err != nil {
		return nil, m.abandonStart(process, err)
	}
	cookie, err := start.login(ctx, m.client)
	if err != nil {
		return nil, m.abandonStart(process, err)
	}
	return &CodeServerSession{Host: "127.0.0.1", Port: start.port, Cookie: cookie, PID: process.PID(), Generation: generation, ManagementToken: start.managementToken}, nil
}

// terminatePrevious converges the process left over from an earlier generation.
func (m *codeServerManager) terminatePrevious(ctx context.Context) error {
	m.mu.Lock()
	previous := m.process
	m.mu.Unlock()
	if previous == nil {
		return nil
	}
	if err := previous.Terminate(ctx, 5*time.Second); err != nil {
		return NewError("code-server process scope did not converge", "UNAVAILABLE")
	}
	m.mu.Lock()
	if m.process == previous {
		m.process = nil
	}
	m.mu.Unlock()
	return nil
}

// launchProcess starts the supervised process and records it as the current generation.
func (m *codeServerManager) launchProcess(ctx context.Context, start *preparedStart) (native.ManagedProcess, uint64, chan struct{}, error) {
	m.mu.Lock()
	closed, intentional := m.closed, m.intentional
	m.mu.Unlock()
	if closed {
		return nil, 0, nil, NewError("ide service is closed", "UNAVAILABLE")
	}
	if intentional || ctx.Err() != nil {
		return nil, 0, nil, ErrCancelled
	}
	var ipcDirectory string
	if runtime.GOOS != "windows" {
		var err error
		ipcDirectory, err = m.ensureIPCDirectory()
		if err != nil {
			return nil, 0, nil, err
		}
	}
	process, err := m.processes.Start(ctx, start.processSpec(m.paths, m.bridge, ipcDirectory))
	if err != nil {
		if errors.Is(err, native.ErrScopeNotConverged) {
			// Leave the unproven attempt's directory on disk, outside future starts and stops.
			m.mu.Lock()
			m.ipcDirectory = ""
			m.mu.Unlock()
		} else {
			_ = m.removeIPCDirectory() // A cleanup failure is logged and the path retained for Close.
		}
		return nil, 0, nil, NewError("code-server could not be started", "UNAVAILABLE")
	}
	processExit := make(chan struct{})
	watcherDone := make(chan struct{})
	m.mu.Lock()
	m.process = process
	m.processExit = processExit
	m.processExitedDuringStartup = false
	m.generation++
	generation := m.generation
	if m.activeWatchers == nil {
		m.activeWatchers = make(map[chan struct{}]struct{})
	}
	m.activeWatchers[watcherDone] = struct{}{}
	closed = m.closed
	aborted := closed || m.intentional
	m.mu.Unlock()
	go m.drain(process.Stdout())
	go m.drain(process.Stderr())
	go m.watchExit(process, generation, watcherDone)
	if aborted {
		cause := ErrCancelled
		if closed {
			cause = NewError("ide service is closed", "UNAVAILABLE")
		}
		return nil, 0, nil, m.abandonStart(process, cause)
	}
	return process, generation, processExit, nil
}

// ensureIPCDirectory allocates a private session-socket directory if none is owned.
func (m *codeServerManager) ensureIPCDirectory() (string, error) {
	m.mu.Lock()
	ipcDirectory := m.ipcDirectory
	m.mu.Unlock()
	if ipcDirectory != "" {
		return ipcDirectory, nil
	}
	ipcDirectory, err := os.MkdirTemp(ipcParentDirectory, ipcPrefix(m.cfg))
	if err != nil {
		return "", NewError("code-server IPC storage is unavailable", "UNAVAILABLE")
	}
	if err := os.Chmod(ipcDirectory, 0o700); err != nil {
		_ = os.RemoveAll(ipcDirectory)
		return "", NewError("code-server IPC storage is unavailable", "UNAVAILABLE")
	}
	m.mu.Lock()
	m.ipcDirectory = ipcDirectory
	m.mu.Unlock()
	return ipcDirectory, nil
}

// removeIPCDirectory removes only the owned path, after the caller has established
// there is no live process scope using it. Startup and stop serialize access to it.
func (m *codeServerManager) removeIPCDirectory() error {
	m.mu.Lock()
	directory := m.ipcDirectory
	m.mu.Unlock()
	if directory == "" {
		return nil
	}
	if err := os.RemoveAll(directory); err != nil {
		failure := NewError("code-server IPC storage could not be removed", "UNAVAILABLE")
		slog.Warn(failure.Message)
		return failure
	}
	m.mu.Lock()
	m.ipcDirectory = ""
	m.mu.Unlock()
	return nil
}

// abandonStart terminates a process that failed health or login and reports the original cause.
func (m *codeServerManager) abandonStart(process native.ManagedProcess, cause error) error {
	termCtx, cancel := context.WithTimeout(context.Background(), closeOperationTimeout)
	defer cancel()
	if terminateErr := process.Terminate(termCtx, 5*time.Second); terminateErr != nil {
		return NewError(fmt.Sprintf("code-server startup failed (%s) and could not be terminated", SafeMessage(cause)), "UNAVAILABLE")
	}
	m.mu.Lock()
	if m.process == process {
		m.process = nil
	}
	m.mu.Unlock()
	_ = m.removeIPCDirectory() // A cleanup failure is logged and the path retained for Close.
	return cause
}

func (m *codeServerManager) watchExit(process native.ManagedProcess, generation uint64, done chan struct{}) {
	defer func() {
		m.mu.Lock()
		delete(m.activeWatchers, done)
		m.mu.Unlock()
		close(done)
	}()
	_, err := process.Wait(context.Background())
	m.mu.Lock()
	if m.process != process || m.generation != generation {
		m.mu.Unlock()
		return
	}
	if m.processExit != nil {
		close(m.processExit)
		m.processExit = nil
	}
	m.session = nil
	if m.starting != nil {
		m.processExitedDuringStartup = true
	}
	unexpected := !m.intentional && m.starting == nil && !m.closed
	exitListeners := append([]func(uint64){}, m.listeners...)
	failureListeners := append([]func(uint64, error){}, m.failureListeners...)
	m.mu.Unlock()
	if !unexpected {
		return
	}
	if err == nil {
		for _, listener := range exitListeners {
			func() {
				defer func() { _ = recover() }()
				listener(generation)
			}()
		}
		return
	}
	for _, listener := range failureListeners {
		func() {
			defer func() { _ = recover() }()
			listener(generation, err)
		}()
	}
}

func (m *codeServerManager) Session() *CodeServerSession {
	m.mu.Lock()
	defer m.mu.Unlock()
	return cloneSession(m.session)
}

func (m *codeServerManager) Diagnostics() string {
	m.diagnostics.mu.Lock()
	defer m.diagnostics.mu.Unlock()
	return m.diagnostics.value.String()
}

func (m *codeServerManager) Stop(ctx context.Context) error  { return m.stop(ctx, false) }
func (m *codeServerManager) Close(ctx context.Context) error { return m.stop(ctx, true) }

func (m *codeServerManager) stop(ctx context.Context, closeManager bool) error {
	m.mu.Lock()
	if closeManager {
		m.closed = true
	}
	if m.stopping != nil {
		done := m.stopping
		m.mu.Unlock()
		select {
		case <-ctx.Done():
			return ErrCancelled
		case <-done:
			m.mu.Lock()
			err := m.stopErr
			m.mu.Unlock()
			return err
		}
	}
	done := make(chan struct{})
	m.stopping = done
	m.stopErr = nil
	m.intentional = true
	cancelStart := m.startCancel
	starting := m.starting
	m.mu.Unlock()
	if cancelStart != nil {
		cancelStart()
	}
	if starting != nil {
		select {
		case <-ctx.Done():
			m.finishStop(done, ErrCancelled)
			return ErrCancelled
		case <-starting:
		}
	}
	m.mu.Lock()
	process := m.process
	m.session = nil
	m.mu.Unlock()
	var err error
	if process != nil {
		err = process.Terminate(ctx, 5*time.Second)
		if err == nil {
			m.mu.Lock()
			if m.process == process {
				m.process = nil
			}
			m.mu.Unlock()
		}
	}
	if err == nil {
		err = m.removeIPCDirectory()
	}
	if err == nil {
		err = m.joinWatchers(ctx)
	}
	if closeManager && m.client != nil {
		m.client.CloseIdleConnections()
	}
	m.finishStop(done, err)
	return err
}

func (m *codeServerManager) joinWatchers(ctx context.Context) error {
	m.mu.Lock()
	watchers := make([]chan struct{}, 0, len(m.activeWatchers))
	for ch := range m.activeWatchers {
		watchers = append(watchers, ch)
	}
	m.mu.Unlock()
	for _, ch := range watchers {
		select {
		case <-ch:
		case <-ctx.Done():
			return ErrCancelled
		}
	}
	return nil
}

func (m *codeServerManager) finishStop(done chan struct{}, err error) {
	m.mu.Lock()
	m.stopErr = err
	if m.stopping == done {
		m.stopping = nil
	}
	close(done)
	m.mu.Unlock()
}

func (m *codeServerManager) OnUnexpectedExit(listener func(uint64)) {
	m.mu.Lock()
	m.listeners = append(m.listeners, listener)
	m.mu.Unlock()
}

func (m *codeServerManager) OnExitFailure(listener func(uint64, error)) {
	m.mu.Lock()
	m.failureListeners = append(m.failureListeners, listener)
	m.mu.Unlock()
}

func (m *codeServerManager) drain(reader io.Reader) {
	if reader == nil {
		return
	}
	buffer := make([]byte, 1024)
	secret := m.bridge.DocumentsToken
	var partial string
	for {
		n, err := reader.Read(buffer)
		text := partial + string(buffer[:n])
		partial = ""
		if secret != "" {
			text = strings.ReplaceAll(text, secret, "[REDACTED]")
			if err == nil {
				// Redact before bounding the diagnostic tail, even when a read
				// boundary splits the credential.
				for i := min(len(text), len(secret)-1); i > 0; i-- {
					if strings.HasSuffix(text, secret[:i]) {
						text, partial = text[:len(text)-i], text[len(text)-i:]
						break
					}
				}
			}
		}
		if text != "" {
			m.diagnostics.push(text)
		}
		if err != nil {
			return
		}
	}
}

type diagnosticTail struct {
	mu    sync.Mutex
	value strings.Builder
}

func (d *diagnosticTail) push(value string) {
	d.mu.Lock()
	defer d.mu.Unlock()
	current := d.value.String() + value
	d.value.Reset()
	d.value.WriteString(diagnosticUTF16Tail(current, 4*1024))
}

func diagnosticUTF16Tail(value string, limit int) string {
	units := 0
	start := len(value)
	for start > 0 {
		r, size := utf8.DecodeLastRuneInString(value[:start])
		runeUnits := 1
		if r > 0xffff {
			runeUnits = 2
		}
		if units+runeUnits > limit {
			break
		}
		units += runeUnits
		start -= size
	}
	return value[start:]
}

func cloneSession(session *CodeServerSession) *CodeServerSession {
	if session == nil {
		return nil
	}
	clone := *session
	return &clone
}
