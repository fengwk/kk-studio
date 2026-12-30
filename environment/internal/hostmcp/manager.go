// Package hostmcp owns Environment MCP sessions. Server settings, including
// credentials, live only in the generation that received them over control.
package hostmcp

import (
	"context"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/modelcontextprotocol/go-sdk/jsonrpc"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

const (
	requestTimeout      = 2 * time.Minute
	stdioGracefulWait   = time.Second
	stdioTerminateGrace = time.Second
	stdioShutdownBudget = 10 * time.Second
)

type Manager struct {
	httpTransport http.RoundTripper
	processes     native.Supervisor
	ctx           context.Context
	cancel        context.CancelFunc
	mu            sync.Mutex
	current       *generation
	retired       sync.WaitGroup
	closed        bool
	clock         authorityClock
	authority     func() AuthorityStatus
	loginEnv      []string
}

type generation struct {
	servers map[string]*server
	active  sync.WaitGroup // Add is serialized with retirement under Manager.mu.
}

type server struct {
	config        *protocol.McpServer
	httpTransport http.RoundTripper
	processes     native.Supervisor
	gate          chan struct{}
	session       *mcp.ClientSession
	done          chan struct{}
	broken        <-chan struct{}
	loginEnv      []string
}

func New(ctx context.Context, httpTransport http.RoundTripper, processes native.Supervisor) *Manager {
	ctx, cancel := context.WithCancel(ctx)
	return &Manager{ctx: ctx, cancel: cancel, clock: realAuthorityClock{}, httpTransport: httpTransport, processes: processes}
}

// SetAuthority installs the current Studio control status observed by future and in-flight MCP calls.
func (m *Manager) SetAuthority(authority func() AuthorityStatus) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.authority = authority
}

// SetLoginEnvironment installs the sampled Bash login environment used by subsequent generations.
func (m *Manager) SetLoginEnvironment(environment []string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if environment == nil {
		if m.loginEnv == nil {
			return
		}
		m.loginEnv = nil
	} else {
		if m.loginEnv != nil && slices.Equal(m.loginEnv, environment) {
			return
		}
		m.loginEnv = append([]string{}, environment...)
	}
	if m.closed || m.current == nil {
		return
	}
	hasStdio := false
	settings := make([]*protocol.McpServer, 0, len(m.current.servers))
	for _, server := range m.current.servers {
		if server.config.GetStdio() != nil {
			hasStdio = true
		}
		settings = append(settings, server.config)
	}
	if !hasStdio {
		return
	}
	m.publishLocked(settings)
}

// Publish atomically selects the new configuration for future requests. The
// supplied wire settings are immutable; no connection is started during publication.
func (m *Manager) Publish(settings []*protocol.McpServer) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed {
		return
	}
	m.publishLocked(settings)
}

func (m *Manager) publishLocked(settings []*protocol.McpServer) {
	m.retireLocked()
	g := &generation{servers: make(map[string]*server, len(settings))}
	for _, config := range settings {
		g.servers[config.GetId()] = &server{
			config:        config,
			gate:          make(chan struct{}, 1),
			httpTransport: m.httpTransport,
			processes:     m.processes,
			loginEnv:      m.loginEnv,
		}
	}
	m.current = g
}

func (m *Manager) retireLocked() {
	if g := m.current; g != nil {
		m.retired.Go(func() {
			g.active.Wait()
			var closed sync.WaitGroup
			for _, s := range g.servers {
				if s.session != nil {
					closed.Go(func() {
						_ = s.session.Close()
						<-s.done
					})
				}
			}
			closed.Wait()
		})
		m.current = nil
	}
}

func (m *Manager) Close() {
	m.mu.Lock()
	m.closed = true
	m.cancel()
	m.retireLocked()
	m.mu.Unlock()
	m.retired.Wait()
}

func (m *Manager) acquire() *generation {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.current != nil {
		m.current.active.Add(1)
	}
	return m.current
}

func (s *server) connect(ctx context.Context) (*mcp.ClientSession, bool, error) {
	return s.connectSession(ctx, nil)
}

func (s *server) reconnect(ctx context.Context, dead *mcp.ClientSession) (*mcp.ClientSession, error) {
	session, _, err := s.connectSession(ctx, dead)
	return session, err
}

func (s *server) connectSession(ctx context.Context, replace *mcp.ClientSession) (*mcp.ClientSession, bool, error) {
	select {
	case s.gate <- struct{}{}:
		defer func() { <-s.gate }()
	case <-ctx.Done():
		return nil, false, ctx.Err()
	}
	if err := ctx.Err(); err != nil {
		return nil, false, err
	}
	if s.session != nil {
		needReset := replace != nil && s.session == replace
		if !needReset {
			select {
			case <-s.done:
				s.session = nil
				s.broken = nil
			case <-s.broken:
				needReset = true
			default:
				return s.session, true, nil
			}
		}
		if needReset && s.session != nil {
			_ = s.session.Close()
			select {
			case <-s.done:
			case <-ctx.Done():
				return nil, false, ctx.Err()
			}
			s.session = nil
			s.broken = nil
		}
	}
	var transport mcp.Transport
	var broken <-chan struct{}
	if stdio := s.config.GetStdio(); stdio != nil {
		// supervisedStdioTransport owns termination through native.Supervisor.
		// Do not bind the process to one request context: the initialized
		// connection is reused by later calls.
		if s.processes == nil {
			return nil, false, errors.New("process supervisor is unavailable for stdio MCP server")
		}
		if s.loginEnv == nil {
			return nil, false, errors.New("configured MCP executable is unavailable in the login environment")
		}
		environment := s.loginEnv
		options := lsp.ResolverOptionsForEnvironment(environment)
		resolver := lsp.NewExecutableResolver(options)
		resolved, ok := resolver.Resolve(stdio.Command[0])
		if !ok {
			return nil, false, errors.New("configured MCP executable is unavailable in the login environment")
		}
		env := append([]string{}, environment...)
		envKeys := make([]string, 0, len(stdio.Env))
		for key := range stdio.Env {
			envKeys = append(envKeys, key)
		}
		slices.Sort(envKeys)
		for _, key := range envKeys {
			env = append(env, key+"="+stdio.Env[key])
		}
		cwd := ""
		if configuredCwd := stdio.GetCwd(); configuredCwd != "" {
			cwd = resolveWorkingDirectory(configuredCwd, options.Home)
			if cwd == "" {
				return nil, false, errors.New("configured MCP working directory cannot be resolved")
			}
		}
		brokenCh := make(chan struct{})
		broken = brokenCh
		transport = supervisedStdioTransport{
			processes: s.processes,
			spec: native.ProcessSpec{
				Executable: resolved,
				Args:       append([]string(nil), stdio.Command[1:]...),
				Directory:  cwd,
				Env:        env,
			},
			broken: brokenCh,
		}
	} else {
		settings := s.config.GetHttp()
		transport = &mcp.StreamableClientTransport{
			Endpoint: settings.Url, MaxRetries: -1, DisableStandaloneSSE: true,
			HTTPClient: &http.Client{
				Transport: configuredHeaders{headers: settings.Headers, next: s.httpTransport},
				CheckRedirect: func(*http.Request, []*http.Request) error {
					return http.ErrUseLastResponse
				},
			},
		}
	}
	// The SDK uses a discard logger by default. Do not log server responses,
	// protocol errors, or stderr: any of them can carry credentials.
	client := mcp.NewClient(&mcp.Implementation{Name: "kk-cli", Version: "1"}, nil)
	session, err := client.Connect(ctx, transport, nil)
	if err != nil {
		return nil, false, err
	}
	done := make(chan struct{})
	s.session, s.done, s.broken = session, done, broken
	go func() {
		_ = session.Wait()
		close(done)
	}()
	return session, false, nil
}

func resolveWorkingDirectory(path, home string) string {
	if suffix, ok := config.HomePathSuffix(path); ok {
		if home == "" {
			return ""
		}
		path = filepath.Join(home, suffix)
	}
	if !filepath.IsAbs(path) {
		return ""
	}
	return path
}

type nopCloserWriter struct{ io.Writer }

func (nopCloserWriter) Close() error { return nil }

type watchedReadCloser struct {
	io.ReadCloser
	onEOF func()
}

func (w watchedReadCloser) Read(p []byte) (int, error) {
	n, err := w.ReadCloser.Read(p)
	if err != nil && w.onEOF != nil {
		w.onEOF()
	}
	return n, err
}

// supervisedStdioTransport launches each stdio MCP server through native.Supervisor
// so it runs in an isolated process scope and converges cleanly on close, update
// suspension, or daemon exit.
type supervisedStdioTransport struct {
	processes native.Supervisor
	spec      native.ProcessSpec
	broken    chan struct{}
}

func (t supervisedStdioTransport) Connect(ctx context.Context) (mcp.Connection, error) {
	process, err := t.processes.Start(ctx, t.spec)
	if err != nil {
		return nil, err
	}
	var brokenOnce sync.Once
	markBroken := func() {
		if t.broken != nil {
			brokenOnce.Do(func() { close(t.broken) })
		}
	}
	stderrDone := make(chan struct{})
	go func() {
		defer close(stderrDone)
		// Stderr is diagnostic only; its EOF does not close the RPC streams.
		_, _ = io.Copy(io.Discard, process.Stderr())
	}()
	conn, err := (&mcp.IOTransport{
		Reader: watchedReadCloser{ReadCloser: io.NopCloser(process.Stdout()), onEOF: markBroken},
		Writer: nopCloserWriter{process.Stdin()},
	}).Connect(ctx)
	if err != nil {
		markBroken()
		termCtx, cancel := context.WithTimeout(context.Background(), stdioShutdownBudget)
		_ = process.Terminate(termCtx, 0)
		cancel()
		_ = process.Stderr().Close()
		<-stderrDone
		return nil, err
	}
	return &supervisedStdioConnection{
		Connection: conn,
		process:    process,
		stderrDone: stderrDone,
		markBroken: markBroken,
	}, nil
}

// A stdio server that stops reading can block an OS pipe write even after its
// context expires. Close that connection to interrupt the write and reap its scope.
type supervisedStdioConnection struct {
	mcp.Connection
	process    native.ManagedProcess
	stderrDone <-chan struct{}
	markBroken func()
	closeOnce  sync.Once
	closeErr   error
}

func (c *supervisedStdioConnection) Write(ctx context.Context, message jsonrpc.Message) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	stop := context.AfterFunc(ctx, func() { _ = c.Close() })
	defer stop()
	return c.Connection.Write(ctx, message)
}

func (c *supervisedStdioConnection) Close() error {
	c.closeOnce.Do(func() {
		if c.markBroken != nil {
			c.markBroken()
		}
		_ = c.Connection.Close()
		stdinErr := c.process.Stdin().Close()
		if errors.Is(stdinErr, os.ErrClosed) {
			stdinErr = nil
		}
		waitCtx, cancelWait := context.WithTimeout(context.Background(), stdioGracefulWait)
		_, waitErr := c.process.Wait(waitCtx)
		cancelWait()
		var termErr error
		if waitErr != nil {
			termCtx, cancelTerm := context.WithTimeout(context.Background(), stdioShutdownBudget)
			termErr = c.process.Terminate(termCtx, stdioTerminateGrace)
			cancelTerm()
		}
		_ = c.process.Stdout().Close()
		_ = c.process.Stderr().Close()
		<-c.stderrDone
		c.closeErr = errors.Join(stdinErr, termErr)
	})
	return c.closeErr
}

type configuredHeaders struct {
	headers map[string]string
	next    http.RoundTripper
}

func (h configuredHeaders) RoundTrip(req *http.Request) (*http.Response, error) {
	req = req.Clone(req.Context())
	for key, value := range h.headers {
		// Protocol-owned headers take precedence over user settings.
		if req.Header.Get(key) == "" {
			req.Header.Set(key, value)
		}
	}
	// Never let a configured HTTP header opt a tool POST into net/http's
	// automatic idempotent retry path after an indeterminate write.
	req.Header.Del("Idempotency-Key")
	req.Header.Del("X-Idempotency-Key")
	return h.next.RoundTrip(req)
}
