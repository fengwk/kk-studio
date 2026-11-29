package transport

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"google.golang.org/protobuf/proto"
)

const testEnvironment = "123e4567-e89b-12d3-a456-426614174000"

// writeTokenFile stores a registration token the dialer reads from the applied configuration.
func writeTokenFile(t *testing.T, token string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "token")
	if err := os.WriteFile(path, []byte(token+"\n"), 0600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestTransport_H2ControlRoundTripOverWebSocket(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	accepted := make(chan net.Conn, 1)
	handshake := make(chan http.Header, 1)
	shutdownPlatform := make(chan struct{})
	platform := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		handshake <- r.Header.Clone()
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		conn := websocket.NetConn(r.Context(), ws, websocket.MessageBinary)
		accepted <- conn
		select {
		case <-shutdownPlatform:
		case <-r.Context().Done():
		}
	}))
	defer platform.Close()
	defer close(shutdownPlatform)
	cc, err := Dial(ctx, DialConfig{
		Applied:    config.DaemonConfig{TokenPath: writeTokenFile(t, "secret-token"), StudioURL: platform.URL, EnvironmentID: testEnvironment},
		InstanceID: "daemon-instance", Platform: "linux-amd64",
	})
	if err != nil {
		t.Fatal(err)
	}
	defer cc.Close()
	select {
	case h := <-handshake:
		if h.Get("Authorization") != "Bearer secret-token" || h.Get("KK-Daemon-Protocol") != "4" || h.Get("KK-Daemon-Instance") != "daemon-instance" || h.Get("KK-Daemon-Platform") != "linux-amd64" || h.Get("KK-Environment-Id") != testEnvironment {
			t.Fatalf("unexpected handshake headers: %v", h)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	peer := <-accepted
	protocols := new(http.Protocols)
	protocols.SetUnencryptedHTTP2(true)
	transport := &http.Transport{Protocols: protocols, DialContext: func(context.Context, string, string) (net.Conn, error) { return peer, nil }}
	client := &http.Client{Transport: transport}
	defer client.CloseIdleConnections()
	bodyReader, bodyWriter := io.Pipe()
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://daemon/control", bodyReader)
	if err != nil {
		t.Fatal(err)
	}
	response, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.ProtoMajor != 2 {
		t.Fatalf("control protocol = %s, want HTTP/2", response.Proto)
	}
	duplicateRequest, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://daemon/control", strings.NewReader(""))
	if err != nil {
		t.Fatal(err)
	}
	duplicateResponse, err := client.Do(duplicateRequest)
	if err != nil {
		t.Fatal(err)
	}
	defer duplicateResponse.Body.Close()
	if duplicateResponse.ProtoMajor != 2 || duplicateResponse.StatusCode != http.StatusConflict {
		t.Fatalf("duplicate control response=%s status=%d", duplicateResponse.Proto, duplicateResponse.StatusCode)
	}
	unknownRequest, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://daemon/unknown", nil)
	if err != nil {
		t.Fatal(err)
	}
	unknownResponse, err := client.Do(unknownRequest)
	if err != nil {
		t.Fatal(err)
	}
	_ = unknownResponse.Body.Close()
	if unknownResponse.ProtoMajor != 2 || unknownResponse.StatusCode != http.StatusNotFound {
		t.Fatalf("unknown path response=%s status=%d", unknownResponse.Proto, unknownResponse.StatusCode)
	}

	outbound := &protocol.Envelope{MessageType: protocol.MessageType_ERROR, EnvironmentId: proto.String(testEnvironment), Payload: &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("ready")}}}
	if err = cc.Send(ctx, outbound); err != nil {
		t.Fatal(err)
	}
	got, err := protocol.ReadFrame(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	decoded, err := protocol.UnmarshalEnvelope(got)
	if err != nil || decoded.GetError().GetMessage() != "ready" {
		t.Fatalf("response envelope=%v err=%v", decoded, err)
	}

	inbound := &protocol.Envelope{MessageType: protocol.MessageType_ERROR, EnvironmentId: proto.String(testEnvironment), Payload: &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("ack")}}}
	writeControlFrame(t, bodyWriter, inbound)
	received, err := cc.Receive(ctx)
	if err != nil || received.GetError().GetMessage() != "ack" {
		t.Fatalf("received envelope=%v err=%v", received, err)
	}

	settings := &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: proto.String(testEnvironment), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{TemporaryResourceTtlSeconds: proto.Int64(1), TemporaryResourceCleanupIntervalSeconds: proto.Int64(1)}}}}
	writeControlFrame(t, bodyWriter, settings)
	settingsReceived, err := cc.Receive(ctx)
	if err != nil || settingsReceived.GetMessageType() != protocol.MessageType_SETTINGS {
		t.Fatalf("settings envelope=%v err=%v", settingsReceived, err)
	}
	ready := &protocol.Envelope{MessageType: protocol.MessageType_READY, EnvironmentId: proto.String(testEnvironment), Payload: &protocol.Envelope_Ready{Ready: &protocol.Ready{DaemonVersion: proto.String("1.0.0"), HostInfo: &protocol.HostInfo{OperatingSystem: protocol.OperatingSystem_LINUX, Architecture: protocol.Architecture_AMD64}, RuntimeStatus: &protocol.RuntimeSnapshot{Revision: proto.Int64(1), Status: &protocol.RuntimeBody{DaemonVersion: proto.String("1.0.0"), Configuration: &protocol.ConfigurationStatus{AppliedVersion: proto.Int64(0)}}}}}}
	if err = cc.Send(ctx, ready); err != nil {
		t.Fatal(err)
	}
	readyFrame, err := protocol.ReadFrame(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	readyReceived, err := protocol.UnmarshalEnvelope(readyFrame)
	if err != nil || readyReceived.GetMessageType() != protocol.MessageType_READY {
		t.Fatalf("ready envelope=%v err=%v", readyReceived, err)
	}

	const invocationID = "123e4567-e89b-12d3-a456-426614174001"
	recoverEnvelope := &protocol.Envelope{MessageType: protocol.MessageType_RECOVER, EnvironmentId: proto.String(testEnvironment), InvocationId: proto.String(invocationID), Payload: &protocol.Envelope_Recover{Recover: &protocol.Recover{}}}
	writeControlFrame(t, bodyWriter, recoverEnvelope)
	recoverReceived, err := cc.Receive(ctx)
	if err != nil || recoverReceived.GetMessageType() != protocol.MessageType_RECOVER || recoverReceived.GetInvocationId() != invocationID {
		t.Fatalf("recover envelope=%v err=%v", recoverReceived, err)
	}
	recoverNotFound := &protocol.Envelope{MessageType: protocol.MessageType_RECOVER_NOT_FOUND, EnvironmentId: proto.String(testEnvironment), InvocationId: proto.String(invocationID), Payload: &protocol.Envelope_RecoverNotFound{RecoverNotFound: &protocol.RecoverNotFound{}}}
	if err = cc.Send(ctx, recoverNotFound); err != nil {
		t.Fatal(err)
	}
	recoverNotFoundFrame, err := protocol.ReadFrame(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	recoverNotFoundReceived, err := protocol.UnmarshalEnvelope(recoverNotFoundFrame)
	if err != nil || recoverNotFoundReceived.GetMessageType() != protocol.MessageType_RECOVER_NOT_FOUND || recoverNotFoundReceived.GetInvocationId() != invocationID {
		t.Fatalf("recover-not-found envelope=%v err=%v", recoverNotFoundReceived, err)
	}
	_ = bodyWriter.Close()
}

func TestTransport_DialDirectIgnoresEnvironmentProxy(t *testing.T) {
	t.Setenv("HTTP_PROXY", "http://127.0.0.1:1")
	t.Setenv("http_proxy", "http://127.0.0.1:1")
	t.Setenv("HTTPS_PROXY", "http://127.0.0.1:1")
	t.Setenv("https_proxy", "http://127.0.0.1:1")
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	accepted := make(chan struct{}, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		accepted <- struct{}{}
		_, _, _ = ws.Read(r.Context())
	}))
	defer server.Close()
	connection, err := Dial(ctx, DialConfig{Applied: config.DaemonConfig{TokenPath: writeTokenFile(t, "token"), StudioURL: server.URL, EnvironmentID: testEnvironment}})
	if err != nil {
		t.Fatalf("direct dial with unusable environment proxy failed: %v", err)
	}
	defer connection.Close()
	select {
	case <-accepted:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

func TestTransport_RedialUsesCurrentGatewayAndPreservesInstance(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	startGateway := func() (*httptest.Server, <-chan http.Header, <-chan struct{}) {
		handshake := make(chan http.Header, 1)
		finished := make(chan struct{})
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			defer close(finished)
			handshake <- r.Header.Clone()
			ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
			if err == nil {
				_, _, _ = ws.Read(r.Context())
				_ = ws.Close(websocket.StatusNormalClosure, "")
			}
		}))
		return server, handshake, finished
	}
	startProxy := func(target string) (*httptest.Server, <-chan struct{}) {
		targetURL, err := url.Parse(target)
		if err != nil {
			t.Fatal(err)
		}
		reverseProxy := httputil.NewSingleHostReverseProxy(targetURL)
		seen := make(chan struct{}, 1)
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			seen <- struct{}{}
			reverseProxy.ServeHTTP(w, r)
		}))
		return server, seen
	}
	firstServer, _, firstFinished := startGateway()
	defer firstServer.Close()
	secondServer, secondHandshake, _ := startGateway()
	defer secondServer.Close()
	firstProxy, firstProxySeen := startProxy(firstServer.URL)
	defer firstProxy.Close()
	secondProxy, secondProxySeen := startProxy(secondServer.URL)
	defer secondProxy.Close()
	firstProxyURL := firstProxy.URL
	config := DialConfig{Applied: config.DaemonConfig{TokenPath: writeTokenFile(t, "token"), StudioURL: firstServer.URL, ProxyURL: &firstProxyURL, EnvironmentID: testEnvironment}, InstanceID: "stable-instance"}
	first, err := Dial(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-firstProxySeen:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	_ = first.Close()
	select {
	case <-firstFinished:
	case <-ctx.Done():
		t.Fatal("first gateway did not release the closed connection")
	}
	secondProxyURL := secondProxy.URL
	config.Applied.StudioURL = secondServer.URL
	config.Applied.ProxyURL = &secondProxyURL
	second, err := Dial(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	select {
	case <-secondProxySeen:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	select {
	case headers := <-secondHandshake:
		if headers.Get("KK-Daemon-Instance") != "stable-instance" {
			t.Fatalf("instance header=%q", headers.Get("KK-Daemon-Instance"))
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

func TestTransport_HandshakeRejection(t *testing.T) {
	upgradeBytes, err := proto.Marshal(&protocol.UpgradeRequired{TargetVersion: proto.String("1.2.3")})
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name        string
		status      int
		body        []byte
		wantVersion string
	}{
		{"unauthorized", http.StatusUnauthorized, nil, ""},
		{"upgrade", http.StatusUpgradeRequired, upgradeBytes, "1.2.3"},
		{"empty upgrade", http.StatusUpgradeRequired, nil, ""},
		{"unavailable", http.StatusServiceUnavailable, nil, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(tc.status); _, _ = w.Write(tc.body) }))
			defer server.Close()
			called := make(chan struct {
				status  int
				upgrade *protocol.UpgradeRequired
			}, 1)
			_, err := Dial(context.Background(), DialConfig{Applied: config.DaemonConfig{TokenPath: writeTokenFile(t, "token"), StudioURL: server.URL, EnvironmentID: testEnvironment}, Observer: recordingObserver{upgradeFailed: func(status int, u *protocol.UpgradeRequired) {
				called <- struct {
					status  int
					upgrade *protocol.UpgradeRequired
				}{status, u}
			}}})
			if err == nil {
				t.Fatal("handshake rejection unexpectedly succeeded")
			}
			if tc.status == http.StatusUnauthorized && !errors.Is(err, runtimeapi.ErrRegistrationRejected) {
				t.Fatalf("unauthorized handshake error = %v, want registration rejection", err)
			}
			result := <-called
			if result.status != tc.status {
				t.Fatalf("callback status=%d", result.status)
			}
			if tc.wantVersion == "" {
				if result.upgrade != nil {
					t.Fatalf("unexpected upgrade: %v", result.upgrade)
				}
			} else if result.upgrade == nil || result.upgrade.GetTargetVersion() != tc.wantVersion {
				t.Fatalf("upgrade=%v", result.upgrade)
			}
		})
	}
}

func TestTransport_TextFrameClosesWithUnsupportedData(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	peer := make(chan *websocket.Conn, 1)
	closeStatus := make(chan websocket.StatusCode, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		peer <- conn
		_, _, err = conn.Read(r.Context())
		closeStatus <- websocket.CloseStatus(err)
	}))
	defer server.Close()
	wsURL := "ws" + strings.TrimPrefix(server.URL, "http")
	ws, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		t.Fatal(err)
	}
	defer ws.Close(websocket.StatusNormalClosure, "")
	netConn := websocket.NetConn(ctx, ws, websocket.MessageBinary)
	defer netConn.Close()
	serverConn := <-peer
	if err = serverConn.Write(ctx, websocket.MessageText, []byte("illegal text message")); err != nil {
		t.Fatal(err)
	}
	if _, err = netConn.Read(make([]byte, 1)); err == nil {
		t.Fatal("text WebSocket frame was accepted as a binary byte stream")
	}
	select {
	case status := <-closeStatus:
		if status != websocket.StatusUnsupportedData {
			t.Fatalf("close status=%v, want %v", status, websocket.StatusUnsupportedData)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

func TestTransport_WebSocketReadLimitAfterNetConn(t *testing.T) {
	wsServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.Close(websocket.StatusNormalClosure, "")
		_ = conn.Write(r.Context(), websocket.MessageBinary, bytes.Repeat([]byte{'x'}, (1<<20)+1))
	}))
	defer wsServer.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	wsURL := "ws" + strings.TrimPrefix(wsServer.URL, "http")
	conn, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		t.Fatal(err)
	}
	byteConn := websocket.NetConn(ctx, conn, websocket.MessageBinary)
	conn.SetReadLimit(1 << 20)
	_, err = io.Copy(io.Discard, byteConn)
	if err == nil {
		t.Fatal("oversized WebSocket message was accepted")
	}
	_ = byteConn.Close()
}

// Verifies the configured inbound idle timeout is exactly 45 seconds.
func TestTransport_InboundIdleTimeoutDefault(t *testing.T) {
	if inboundIdleTimeout != 45*time.Second {
		t.Fatalf("inbound idle timeout=%s, want 45s", inboundIdleTimeout)
	}
}

func TestTransport_ControlStreamWaitTimeout(t *testing.T) {
	ready, closed := make(chan struct{}), make(chan struct{})
	if waitForControlStream(time.Millisecond, ready, closed) {
		t.Fatal("missing control stream accepted")
	}
	close(ready)
	if !waitForControlStream(time.Second, ready, closed) {
		t.Fatal("opened control stream timed out")
	}
	close(closed)
	if waitForControlStream(time.Second, make(chan struct{}), closed) {
		t.Fatal("closed connection accepted control stream")
	}
}

func TestTransport_InactivityDeadline(t *testing.T) {
	left, right := net.Pipe()
	defer left.Close()
	defer right.Close()
	conn := &idleConn{Conn: left, timeout: 10 * time.Millisecond}
	_, err := conn.Read(make([]byte, 1))
	if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
		t.Fatalf("idle read error = %v, want timeout", err)
	}
}

func TestTransport_ControlWaitHonorsContext(t *testing.T) {
	cc := &ControlConnection{controlReady: make(chan struct{}), closed: make(chan struct{})}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
	defer cancel()
	if err := cc.awaitControl(ctx); err == nil {
		t.Fatal("awaitControl ignored cancellation")
	}
}

func writeControlFrame(t *testing.T, writer io.Writer, envelope *protocol.Envelope) {
	t.Helper()
	payload, err := protocol.MarshalEnvelope(envelope)
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(writer, payload); err != nil {
		t.Fatal(err)
	}
}

type exclusiveFlushingWriter struct {
	header        http.Header
	active        atomic.Int32
	concurrentUse atomic.Bool
	firstFlushIn  chan struct{}
	releaseFlush  chan struct{}
	once          sync.Once
}

func (w *exclusiveFlushingWriter) Header() http.Header { return w.header }
func (w *exclusiveFlushingWriter) WriteHeader(int)     {}
func (w *exclusiveFlushingWriter) Write(p []byte) (int, error) {
	if w.active.Add(1) > 1 {
		w.concurrentUse.Store(true)
	}
	defer w.active.Add(-1)
	return len(p), nil
}
func (w *exclusiveFlushingWriter) Flush() {
	if w.active.Add(1) > 1 {
		w.concurrentUse.Store(true)
	}
	defer w.active.Add(-1)
	w.once.Do(func() {
		close(w.firstFlushIn)
		<-w.releaseFlush
	})
}

// Verifies a Send waiting before the handler starts cannot block or overlap the initial Flush.
func TestTransport_HandleControlFlushSerializesWithConcurrentSend(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		cc := &ControlConnection{
			controlReady: make(chan struct{}),
			closed:       make(chan struct{}),
			stopControl:  make(chan struct{}),
		}
		defer close(cc.stopControl)
		writer := &exclusiveFlushingWriter{
			header:       make(http.Header),
			firstFlushIn: make(chan struct{}),
			releaseFlush: make(chan struct{}),
		}
		finishFlush := sync.OnceFunc(func() { close(writer.releaseFlush) })
		defer finishFlush()
		envelope := &protocol.Envelope{
			MessageType:   protocol.MessageType_ERROR,
			EnvironmentId: proto.String(testEnvironment),
			Payload:       &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("queued")}},
		}
		sendDone := make(chan error, 1)
		go func() { sendDone <- cc.Send(ctx, envelope) }()
		synctest.Wait()
		go cc.handleControl(writer, httptest.NewRequest(http.MethodPost, "/control", nil))
		select {
		case <-writer.firstFlushIn:
		case <-time.After(time.Second):
			t.Fatal("handleControl did not enter initial Flush while Send was waiting")
		}
		synctest.Wait()
		select {
		case err := <-sendDone:
			t.Fatalf("Send completed while initial Flush was still in progress: %v", err)
		default:
		}
		finishFlush()
		select {
		case err := <-sendDone:
			if err != nil {
				t.Fatalf("Send error = %v", err)
			}
		case <-time.After(time.Second):
			t.Fatal("Send did not complete after initial Flush")
		}
		if writer.concurrentUse.Load() {
			t.Fatal("ResponseWriter experienced concurrent Write/Flush access")
		}
	})
}

// Verifies per-call deadlines leave /control readable and do not disrupt a concurrent
// multiplexed /ide stream.
func TestTransport_ControlStreamDeadlinesDoNotDisruptMultiplexedIDEStream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	ideEntered := make(chan struct{})
	releaseIDE := make(chan struct{})
	ideBackend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(ideEntered)
		select {
		case <-releaseIDE:
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("ide-response-ok"))
		case <-r.Context().Done():
		}
	}))
	defer ideBackend.Close()
	host, portText, err := net.SplitHostPort(ideBackend.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	backendPort := mustPort(t, portText)

	accepted := make(chan net.Conn, 1)
	shutdownPlatform := make(chan struct{})
	platform := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, acceptErr := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if acceptErr != nil {
			return
		}
		accepted <- websocket.NetConn(r.Context(), ws, websocket.MessageBinary)
		select {
		case <-shutdownPlatform:
		case <-r.Context().Done():
		}
	}))
	defer platform.Close()
	defer close(shutdownPlatform)

	cc, err := Dial(ctx, DialConfig{
		Applied: config.DaemonConfig{
			TokenPath:     writeTokenFile(t, "secret-token"),
			StudioURL:     platform.URL,
			EnvironmentID: testEnvironment,
		},
		InstanceID: "daemon-instance",
		Platform:   "linux-amd64",
		Resolver: viewResolverFunc(func(_ context.Context, req ViewRequest) (ViewUpstream, error) {
			return ViewUpstream{Host: host, Port: backendPort, Path: req.Path}, nil
		}),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer cc.Close()

	peer := <-accepted
	protocols := new(http.Protocols)
	protocols.SetUnencryptedHTTP2(true)
	h2Transport := &http.Transport{
		Protocols:   protocols,
		DialContext: func(context.Context, string, string) (net.Conn, error) { return peer, nil },
	}
	client := &http.Client{Transport: h2Transport}
	defer client.CloseIdleConnections()

	controlReader, controlWriter := io.Pipe()
	defer controlWriter.Close()
	controlReq, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://daemon/control", controlReader)
	if err != nil {
		t.Fatal(err)
	}
	controlResp, err := client.Do(controlReq)
	if err != nil {
		t.Fatal(err)
	}
	defer controlResp.Body.Close()

	type ideOutcome struct {
		body string
		err  error
	}
	ideDone := make(chan ideOutcome, 1)
	go func() {
		ideReq, reqErr := http.NewRequestWithContext(ctx, http.MethodGet, "http://daemon/ide/"+ideTestID+"/1/index.html", nil)
		if reqErr != nil {
			ideDone <- ideOutcome{err: reqErr}
			return
		}
		ideResp, doErr := client.Do(ideReq)
		if doErr != nil {
			ideDone <- ideOutcome{err: doErr}
			return
		}
		defer ideResp.Body.Close()
		body, readErr := io.ReadAll(ideResp.Body)
		ideDone <- ideOutcome{body: string(body), err: readErr}
	}()

	select {
	case <-ideEntered:
	case <-ctx.Done():
		t.Fatal("IDE request did not reach backend")
	}

	// First: a short deadline on Send must not leak onto c.conn after expiring, leaving both
	// /control and the in-flight /ide stream healthy.
	shortSendCtx, cancelShortSend := context.WithTimeout(ctx, 40*time.Millisecond)
	defer cancelShortSend()
	outbound := &protocol.Envelope{
		MessageType:   protocol.MessageType_ERROR,
		EnvironmentId: proto.String(testEnvironment),
		Payload:       &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("ping")}},
	}
	if err := cc.Send(shortSendCtx, outbound); err != nil {
		t.Fatalf("Send with deadline failed: %v", err)
	}
	if _, err := protocol.ReadFrame(controlResp.Body); err != nil {
		t.Fatalf("read outbound frame: %v", err)
	}
	time.Sleep(60 * time.Millisecond)

	inbound := &protocol.Envelope{
		MessageType:   protocol.MessageType_ERROR,
		EnvironmentId: proto.String(testEnvironment),
		Payload:       &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("still-open")}},
	}
	writeControlFrame(t, controlWriter, inbound)
	shortOKReceiveCtx, cancelOKReceive := context.WithTimeout(ctx, 200*time.Millisecond)
	defer cancelOKReceive()
	received, err := cc.Receive(shortOKReceiveCtx)
	if err != nil || received.GetError().GetMessage() != "still-open" {
		t.Fatalf("Receive with deadline = %v, err=%v", received, err)
	}

	assertReceiveTimeout := func() {
		t.Helper()
		shortCtx, cancelShort := context.WithTimeout(ctx, 30*time.Millisecond)
		defer cancelShort()
		if _, err := cc.Receive(shortCtx); !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("short Receive error = %v, want context.DeadlineExceeded", err)
		}
	}
	assertReceiveTimeout()

	// Let the next Receive time out again with the pending frame only partially sent.
	inbound.GetError().Message = proto.String("after-timeout")
	payload, err := protocol.MarshalEnvelope(inbound)
	if err != nil {
		t.Fatal(err)
	}
	frame, err := protocol.EncodeFrame(payload)
	if err != nil {
		t.Fatal(err)
	}
	const split = 5 // length prefix and one payload byte
	if _, err := controlWriter.Write(frame[:split]); err != nil {
		t.Fatal(err)
	}
	assertReceiveTimeout()
	if _, err := controlWriter.Write(frame[split:]); err != nil {
		t.Fatal(err)
	}
	received, err = cc.Receive(ctx)
	if err != nil || received.GetError().GetMessage() != "after-timeout" {
		t.Fatalf("Receive after timeout = %v, err=%v", received, err)
	}
	close(releaseIDE)
	ideResult := <-ideDone
	if ideResult.err != nil || ideResult.body != "ide-response-ok" {
		t.Fatalf("IDE stream after control Receive timeout = %q, err=%v", ideResult.body, ideResult.err)
	}

	// Leave a read pending at shutdown; the package leak check covers its retirement.
	assertReceiveTimeout()
}
