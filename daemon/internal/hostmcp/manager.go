// Package hostmcp owns Environment MCP sessions. Server settings, including
// credentials, live only in the generation that received them over control.
package hostmcp

import (
	"context"
	"net/http"
	"os"
	"os/exec"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/modelcontextprotocol/go-sdk/jsonrpc"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

const requestTimeout = 2 * time.Minute

type Manager struct {
	httpTransport http.RoundTripper
	ctx           context.Context
	cancel        context.CancelFunc
	mu            sync.Mutex
	current       *generation
	retired       sync.WaitGroup
	closed        bool
	clock         authorityClock
	authority     func() AuthorityStatus
}

type generation struct {
	servers map[string]*server
	active  sync.WaitGroup // Add is serialized with retirement under Manager.mu.
}

type server struct {
	config        *protocol.McpServer
	httpTransport http.RoundTripper
	gate          chan struct{}
	session       *mcp.ClientSession
	done          chan struct{}
}

func New(ctx context.Context, httpTransport http.RoundTripper) *Manager {
	ctx, cancel := context.WithCancel(ctx)
	return &Manager{ctx: ctx, cancel: cancel, clock: realAuthorityClock{}, httpTransport: httpTransport}
}

// SetAuthority installs the current Studio control status observed by future and in-flight MCP calls.
func (m *Manager) SetAuthority(authority func() AuthorityStatus) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.authority = authority
}

// Publish atomically selects the new configuration for future requests. The
// supplied wire settings are immutable; no connection is started during publication.
func (m *Manager) Publish(settings []*protocol.McpServer) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed {
		return
	}
	m.retireLocked()
	g := &generation{servers: make(map[string]*server, len(settings))}
	for _, config := range settings {
		g.servers[config.GetId()] = &server{config: config, gate: make(chan struct{}, 1), httpTransport: m.httpTransport}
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

func (s *server) connect(ctx context.Context) (*mcp.ClientSession, error) {
	select {
	case s.gate <- struct{}{}:
		defer func() { <-s.gate }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if s.session != nil {
		select {
		case <-s.done:
			s.session = nil
		default:
			return s.session, nil
		}
	}
	var transport mcp.Transport
	if stdio := s.config.GetStdio(); stdio != nil {
		// CommandTransport owns termination. Do not bind the process to one
		// request context: the initialized connection is reused by later calls.
		cmd := exec.Command(stdio.Command[0], stdio.Command[1:]...)
		cmd.Env = os.Environ()
		for key, value := range stdio.Env {
			cmd.Env = append(cmd.Env, key+"="+value)
		}
		transport = stdioTransport{&mcp.CommandTransport{Command: cmd}}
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
		return nil, err
	}
	done := make(chan struct{})
	s.session, s.done = session, done
	go func() {
		_ = session.Wait()
		close(done)
	}()
	return session, nil
}

// A stdio server that stops reading can block an OS pipe write even after its
// context expires. Close that connection to interrupt the write and reap it.
type stdioTransport struct{ *mcp.CommandTransport }

func (t stdioTransport) Connect(ctx context.Context) (mcp.Connection, error) {
	conn, err := t.CommandTransport.Connect(ctx)
	if err != nil {
		return nil, err
	}
	return stdioConnection{conn}, nil
}

type stdioConnection struct{ mcp.Connection }

func (c stdioConnection) Write(ctx context.Context, message jsonrpc.Message) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	stop := context.AfterFunc(ctx, func() { _ = c.Close() })
	defer stop()
	return c.Connection.Write(ctx, message)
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
