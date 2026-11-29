package transport

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	_ "github.com/fengwk/kk-studio/daemon/internal/h2xconnect"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"google.golang.org/protobuf/proto"
)

// DialConfig contains the applied card snapshot and daemon identity needed for a session.
type DialConfig struct {
	Applied              config.DaemonConfig
	InstanceID, Platform string
	Observer             runtimeapi.ControlObserver
	Resolver             ViewResolver
}

// Dial opens the configured WSS channel and serves its multiplexed HTTP/2 routes.
func Dial(ctx context.Context, c DialConfig) (*ControlConnection, error) {
	token, err := readRegistrationToken(c.Applied.TokenPath)
	if err != nil {
		return nil, err
	}
	wsURL, err := daemonWebSocketURL(c.Applied.StudioURL)
	if err != nil {
		return nil, err
	}
	proxyText := ""
	if c.Applied.ProxyURL != nil {
		proxyText = *c.Applied.ProxyURL
	}
	policy, err := NewProxyPolicy(proxyText)
	if err != nil {
		return nil, err
	}
	client := policy.HTTPClient()
	options := &websocket.DialOptions{HTTPHeader: registrationHeaders(c, token), CompressionMode: websocket.CompressionDisabled, HTTPClient: client}
	ws, resp, err := websocket.Dial(ctx, wsURL, options)
	if err != nil {
		client.CloseIdleConnections()
		return nil, handshakeFailure(c.Observer, resp, err)
	}
	conn := websocket.NetConn(ctx, ws, websocket.MessageBinary)
	ws.SetReadLimit(1 << 20)
	return newControlConnection(conn, c.Resolver, c.Observer, client), nil
}

// daemonWebSocketURL derives the control endpoint from the applied Studio URL.
func daemonWebSocketURL(studioURL string) (string, error) {
	studio, err := url.Parse(studioURL)
	if err != nil || studio.Host == "" || studio.Opaque != "" {
		return "", fmt.Errorf("invalid studio URL")
	}
	scheme := "ws"
	switch strings.ToLower(studio.Scheme) {
	case "https":
		scheme = "wss"
	case "http":
	default:
		return "", fmt.Errorf("invalid studio URL")
	}
	return scheme + "://" + studio.Host + "/ws/daemon", nil
}

// registrationHeaders carries the registration token and the daemon identity the platform
// authenticates the control channel with.
func registrationHeaders(c DialConfig, token string) http.Header {
	hdr := make(http.Header)
	hdr.Set("Authorization", "Bearer "+token)
	hdr.Set("KK-Daemon-Protocol", strconv.Itoa(protocol.ControlProtocolVersion))
	hdr.Set("KK-Daemon-Instance", c.InstanceID)
	hdr.Set("KK-Daemon-Platform", c.Platform)
	hdr.Set("KK-Environment-Id", c.Applied.EnvironmentID)
	return hdr
}

// handshakeFailure reports a rejected handshake to the attempt observer and classifies it for the
// runtime's retry policy.
func handshakeFailure(observer runtimeapi.ControlObserver, resp *http.Response, dialErr error) error {
	if resp == nil {
		return fmt.Errorf("daemon websocket handshake failed: %w", dialErr)
	}
	if observer != nil {
		observer.NotifyUpgradeFailed(resp.StatusCode, upgradeRequiredBody(resp))
	}
	if resp.StatusCode == http.StatusUnauthorized {
		return runtimeapi.ErrRegistrationRejected
	}
	return fmt.Errorf("daemon websocket handshake failed with status %d", resp.StatusCode)
}

// upgradeRequiredBody reads the optional upgrade instruction a 426 response carries.
func upgradeRequiredBody(resp *http.Response) *protocol.UpgradeRequired {
	if resp.StatusCode != http.StatusUpgradeRequired || resp.Body == nil {
		return nil
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, (1<<20)+1))
	if err != nil || len(body) == 0 || len(body) > 1<<20 {
		return nil
	}
	candidate := new(protocol.UpgradeRequired)
	if proto.Unmarshal(body, candidate) != nil || protocol.ValidateUpgrade(candidate) != nil {
		return nil
	}
	return candidate
}

func readRegistrationToken(path string) (string, error) {
	token, err := config.ReadRegistrationTokenFile(path)
	if err != nil {
		return "", fmt.Errorf("cannot read registration token: %w", err)
	}
	return token, nil
}

const (
	controlStreamTimeout = 10 * time.Second
	inboundIdleTimeout   = 45 * time.Second
)

var _ runtimeapi.Connection = (*ControlConnection)(nil)

type ControlConnection struct {
	conn           net.Conn
	server         *http.Server
	httpClient     *http.Client
	listener       *singleConnListener
	mu             sync.Mutex
	readMu         sync.Mutex
	pendingReceive *controlReceive // guarded by readMu
	writeMu        sync.Mutex
	sendStateMu    sync.Mutex
	sendStateCond  *sync.Cond
	sendClosed     bool
	activeSends    int
	activeReceives int
	closed         chan struct{}
	stopControl    chan struct{}
	closeOnce      sync.Once
	controlReady   chan struct{}
	controlStream  io.ReadWriteCloser
	resolver       ViewResolver
	goaway         chan uint32
	observer       runtimeapi.ControlObserver
}

func newControlConnection(conn net.Conn, resolver ViewResolver, observer runtimeapi.ControlObserver, client *http.Client) *ControlConnection {
	cc := &ControlConnection{httpClient: client, closed: make(chan struct{}), stopControl: make(chan struct{}), controlReady: make(chan struct{}), resolver: resolver, observer: observer}
	cc.conn = &idleConn{Conn: conn, timeout: inboundIdleTimeout, observer: &h2FrameObserver{}, onGoaway: cc.signalGoaway}
	if observer != nil {
		cc.goaway = make(chan uint32, 1)
		go cc.forwardGoaway()
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/control", cc.handleControl)
	mux.HandleFunc("/ide/", cc.handleIDE)
	mux.HandleFunc("/", func(w http.ResponseWriter, _ *http.Request) { http.Error(w, "not found", http.StatusNotFound) })
	cc.server = &http.Server{Handler: mux, HTTP2: &http.HTTP2Config{MaxConcurrentStreams: 512, MaxReceiveBufferPerStream: 1 << 20, MaxReadFrameSize: 16 << 10}}
	protocols := new(http.Protocols)
	protocols.SetUnencryptedHTTP2(true)
	cc.server.Protocols = protocols
	cc.listener = &singleConnListener{conn: cc.conn, closed: make(chan struct{})}
	go func() { _ = cc.server.Serve(cc.listener) }()
	go cc.awaitInitialControlStream(controlStreamTimeout)
	return cc
}

func (c *ControlConnection) handleControl(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	controller := http.NewResponseController(w)
	pipe := &controlPipe{reader: r.Body, writer: w, controller: controller, flush: func() {
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
	}}
	c.mu.Lock()
	if c.controlStream != nil {
		c.mu.Unlock()
		http.Error(w, "control stream already open", http.StatusConflict)
		return
	}
	c.controlStream = pipe
	c.mu.Unlock()
	defer c.finishControlHandler(pipe)
	c.writeMu.Lock()
	pipe.flush()
	c.writeMu.Unlock()
	close(c.controlReady)
	select {
	case <-r.Context().Done():
		go c.Close()
	case <-c.stopControl:
	case <-c.closed:
	}
}

func (c *ControlConnection) signalGoaway(code uint32) {
	if c.goaway == nil {
		return
	}
	select {
	case c.goaway <- code:
	default:
	}
}

func (c *ControlConnection) forwardGoaway() {
	for {
		select {
		case code := <-c.goaway:
			c.observer.NotifyGoaway(code)
		case <-c.closed:
			return
		}
	}
}

func (c *ControlConnection) awaitInitialControlStream(timeout time.Duration) {
	if !waitForControlStream(timeout, c.controlReady, c.closed) {
		_ = c.Close()
	}
}

func waitForControlStream(timeout time.Duration, ready, closed <-chan struct{}) bool {
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-ready:
		return true
	case <-closed:
		return false
	case <-timer.C:
		return false
	}
}

type controlReceive struct {
	done     chan struct{}
	envelope *protocol.Envelope
	err      error
}

// Receive waits for the next control envelope. Cancellation stops only the wait;
// the pending frame (including any partial read) is preserved for the next call.
func (c *ControlConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	c.readMu.Lock()
	defer c.readMu.Unlock()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if c.pendingReceive == nil {
		if err := c.awaitControl(ctx); err != nil {
			return nil, err
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if err := c.beginReceive(); err != nil {
			return nil, err
		}
		c.mu.Lock()
		stream := c.controlStream
		c.mu.Unlock()
		c.pendingReceive = &controlReceive{done: make(chan struct{})}
		go c.readControlFrame(stream, c.pendingReceive)
	}
	result := c.pendingReceive
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-result.done:
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		c.pendingReceive = nil
		return result.envelope, result.err
	}
}

func (c *ControlConnection) readControlFrame(stream io.Reader, result *controlReceive) {
	defer close(result.done)
	defer c.endReceive()
	b, err := protocol.ReadFrame(stream)
	if err == nil {
		result.envelope, err = protocol.UnmarshalEnvelope(b)
	}
	if err != nil {
		_ = c.Close()
	}
	result.err = err
}

// Send validates and writes one control envelope.
func (c *ControlConnection) Send(ctx context.Context, e *protocol.Envelope) error {
	b, err := protocol.MarshalEnvelope(e)
	if err != nil {
		return err
	}
	if err := c.beginSend(); err != nil {
		return err
	}
	defer c.endSend()
	// The handler needs the write lock for its initial flush before signaling readiness.
	if err := c.awaitControl(ctx); err != nil {
		return err
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	c.mu.Lock()
	stream := c.controlStream
	c.mu.Unlock()
	release := bindStreamDeadline(ctx, streamWriteDeadlineSetter(stream))
	err = protocol.WriteFrame(stream, b)
	release()
	if err != nil && ctx.Err() != nil && errors.Is(err, os.ErrDeadlineExceeded) {
		return ctx.Err()
	}
	return err
}

func (c *ControlConnection) beginSend() error {
	c.sendStateMu.Lock()
	defer c.sendStateMu.Unlock()
	if c.sendClosed {
		return net.ErrClosed
	}
	select {
	case <-c.closed:
		return net.ErrClosed
	default:
	}
	c.activeSends++
	return nil
}

func (c *ControlConnection) beginReceive() error {
	c.sendStateMu.Lock()
	defer c.sendStateMu.Unlock()
	if c.sendClosed {
		return net.ErrClosed
	}
	select {
	case <-c.closed:
		return net.ErrClosed
	default:
	}
	c.activeReceives++
	return nil
}

func (c *ControlConnection) endReceive() {
	c.sendStateMu.Lock()
	c.activeReceives--
	if c.sendClosed && c.activeSends == 0 && c.activeReceives == 0 && c.sendStateCond != nil {
		c.sendStateCond.Broadcast()
	}
	c.sendStateMu.Unlock()
}

func (c *ControlConnection) endSend() {
	c.sendStateMu.Lock()
	c.activeSends--
	if c.sendClosed && c.activeSends == 0 && c.activeReceives == 0 && c.sendStateCond != nil {
		c.sendStateCond.Broadcast()
	}
	c.sendStateMu.Unlock()
}

func (c *ControlConnection) finishControlHandler(pipe *controlPipe) {
	if pipe != nil {
		pipe.retire()
	}
	c.sendStateMu.Lock()
	if c.sendStateCond == nil {
		c.sendStateCond = sync.NewCond(&c.sendStateMu)
	}
	c.sendClosed = true
	c.sendStateCond.Broadcast()
	for c.activeSends > 0 || c.activeReceives > 0 {
		c.sendStateCond.Wait()
	}
	c.sendStateMu.Unlock()
}

func (c *ControlConnection) awaitControl(ctx context.Context) error {
	select {
	case <-c.closed:
		return net.ErrClosed
	default:
	}
	select {
	case <-c.controlReady:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	case <-c.closed:
		return net.ErrClosed
	}
}

// Close terminates the WebSocket transport and its HTTP/2 server.
// Calls that do not perform the close return net.ErrClosed.
func (c *ControlConnection) Close() error {
	err := net.ErrClosed
	c.closeOnce.Do(func() {
		close(c.stopControl)
		close(c.closed)
		// coder/websocket releases the underlying socket even if the close handshake fails.
		_ = c.conn.Close()
		err = c.server.Close()
		if c.httpClient != nil {
			c.httpClient.CloseIdleConnections()
		}
	})
	return err
}

type controlPipe struct {
	reader     io.Reader
	writer     io.Writer
	ctlMu      sync.Mutex
	retired    bool
	controller *http.ResponseController
	flush      func()
}

func (p *controlPipe) Read(b []byte) (int, error)  { return p.reader.Read(b) }
func (p *controlPipe) Write(b []byte) (int, error) { n, e := p.writer.Write(b); p.flush(); return n, e }
func (*controlPipe) Close() error                  { return nil }
func (p *controlPipe) retire() {
	p.ctlMu.Lock()
	p.retired = true
	if p.controller != nil {
		now := time.Now()
		_ = p.controller.SetReadDeadline(now)
		_ = p.controller.SetWriteDeadline(now)
	}
	p.ctlMu.Unlock()
}
func (p *controlPipe) SetWriteDeadline(deadline time.Time) error {
	p.ctlMu.Lock()
	defer p.ctlMu.Unlock()
	if p.controller == nil || p.retired {
		return nil
	}
	return p.controller.SetWriteDeadline(deadline)
}

func streamWriteDeadlineSetter(stream io.ReadWriteCloser) func(time.Time) error {
	if setter, ok := stream.(interface{ SetWriteDeadline(time.Time) error }); ok {
		return setter.SetWriteDeadline
	}
	return nil
}

func bindStreamDeadline(ctx context.Context, setDeadline func(time.Time) error) func() {
	if setDeadline == nil {
		return func() {}
	}
	if deadline, ok := ctx.Deadline(); ok {
		_ = setDeadline(deadline)
	} else {
		_ = setDeadline(time.Time{})
	}
	if ctx.Done() == nil {
		return func() { _ = setDeadline(time.Time{}) }
	}
	var mu sync.Mutex
	released := false
	fired := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(fired)
		mu.Lock()
		if !released {
			_ = setDeadline(time.Now())
		}
		mu.Unlock()
	})
	return func() {
		if !stop() {
			<-fired
		}
		mu.Lock()
		released = true
		_ = setDeadline(time.Time{})
		mu.Unlock()
	}
}

type singleConnListener struct {
	conn      net.Conn
	once      sync.Once
	closeOnce sync.Once
	closed    chan struct{}
}

func (l *singleConnListener) Accept() (net.Conn, error) {
	var c net.Conn
	l.once.Do(func() { c = l.conn })
	if c != nil {
		return c, nil
	}
	<-l.closed
	return nil, net.ErrClosed
}
func (l *singleConnListener) Close() error {
	l.closeOnce.Do(func() { close(l.closed) })
	return nil
}
func (*singleConnListener) Addr() net.Addr { return dummyAddr("websocket") }

type dummyAddr string

func (a dummyAddr) Network() string { return string(a) }
func (a dummyAddr) String() string  { return string(a) }

type idleConn struct {
	net.Conn
	timeout      time.Duration
	mu           sync.Mutex
	readDeadline time.Time
	observer     *h2FrameObserver
	onGoaway     func(uint32)
}

func (c *idleConn) SetReadDeadline(deadline time.Time) error {
	c.mu.Lock()
	c.readDeadline = deadline
	defer c.mu.Unlock()
	return c.updateReadDeadline()
}

func (c *idleConn) Read(p []byte) (int, error) {
	c.mu.Lock()
	err := c.updateReadDeadline()
	c.mu.Unlock()
	if err != nil {
		return 0, err
	}
	n, err := c.Conn.Read(p)
	if n > 0 && c.observer != nil {
		c.observer.feed(p[:n], c.onGoaway)
	}
	if n > 0 {
		c.mu.Lock()
		_ = c.updateReadDeadline()
		c.mu.Unlock()
	}
	return n, err
}

func (c *idleConn) updateReadDeadline() error {
	deadline := time.Now().Add(c.timeout)
	if !c.readDeadline.IsZero() && c.readDeadline.Before(deadline) {
		deadline = c.readDeadline
	}
	return c.Conn.SetReadDeadline(deadline)
}
