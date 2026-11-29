package transport

import (
	"bufio"
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"
)

func TestTunnel_UpstreamContextCancellation(t *testing.T) {
	parent, cancelParent := context.WithCancel(context.Background())
	upstream, cancelUpstream := context.WithCancel(context.Background())
	defer cancelParent()
	defer cancelUpstream()

	ctx, cancel := upstreamContext(parent, upstream)
	defer cancel()
	cancelUpstream()
	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("upstream cancellation did not cancel request")
	}
}

func TestTunnel_UpstreamValidation(t *testing.T) {
	base := ViewUpstream{Host: "127.0.0.1", Port: 8080, Path: "/", Headers: http.Header{}, Protocols: []string{"chat"}}
	if err := validateViewUpstream(base); err != nil {
		t.Fatalf("valid upstream rejected: %v", err)
	}
	for i, mutate := range []func(*ViewUpstream){
		func(u *ViewUpstream) { u.Host = "localhost" },
		func(u *ViewUpstream) { u.Host = "::ffff:127.0.0.1" },
		func(u *ViewUpstream) { u.Port = 0 },
		func(u *ViewUpstream) { u.Path = "//host/path" },
		func(u *ViewUpstream) { u.Path = "/bad\x7fpath" },
		func(u *ViewUpstream) { u.Headers.Set("bad name", "x") },
		func(u *ViewUpstream) { u.Headers.Set("X-Test", "bad\x00value") },
		func(u *ViewUpstream) { u.Cookie = "bad\x1fvalue" },
		func(u *ViewUpstream) { u.Protocols = []string{"bad value"} },
	} {
		up := base
		up.Headers = base.Headers.Clone()
		mutate(&up)
		if err := validateViewUpstream(up); err == nil {
			t.Errorf("accepted invalid upstream case %d", i)
		}
	}
}

func TestTunnel_ParseRoute(t *testing.T) {
	const id = "123e4567-e89b-12d3-a456-426614174000"
	for _, tc := range []struct {
		path    string
		ok      bool
		epoch   int64
		subpath string
	}{
		{"/ide/" + id + "/1", false, 0, ""},
		{"/ide/" + id + "/1/", true, 1, "/"},
		{"/ide/" + id + "/27/a/b", true, 27, "/a/b"},
		{"/ide/" + id + "/01", false, 0, ""},
		{"/ide/" + id + "/0", false, 0, ""},
		{"/ide/" + id + "/9223372036854775808", false, 0, ""},
		{"/ide/ABC/1", false, 0, ""},
	} {
		gotID, gotEpoch, gotPath, ok := parseIDERoute(tc.path)
		if ok != tc.ok || gotEpoch != tc.epoch || gotPath != tc.subpath || tc.ok && gotID != id {
			t.Errorf("parseIDERoute(%q)=(%q,%d,%q,%t)", tc.path, gotID, gotEpoch, gotPath, ok)
		}
	}
}

// Verifies local view cancellation releases a flow-control-blocked IDE HTTP stream immediately
// without waiting for peer WINDOW_UPDATE or RST_STREAM, while keeping the HTTP/2 connection usable.
func TestHandleIDE_LocalCancelReleasesFlowControlBlockedHTTPStreamWithoutPeerReset(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	// Upstream streams enough data to exhaust the HTTP/2 stream flow-control window while the client
	// stops reading and never sends RST_STREAM.
	chunk := bytes.Repeat([]byte("a"), 64*1024)
	writing := make(chan struct{})
	var signalled atomic.Bool
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/ok" {
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("healthy"))
			return
		}
		w.WriteHeader(http.StatusOK)
		flusher, _ := w.(http.Flusher)
		for range 128 {
			if _, err := w.Write(chunk); err != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
			if signalled.CompareAndSwap(false, true) {
				close(writing)
			}
		}
	}))
	defer backend.Close()
	host, portText, err := net.SplitHostPort(backend.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatal(err)
	}

	viewCtx, cancelView := context.WithCancel(context.Background())
	defer cancelView()
	released := make(chan struct{})

	clientConn, serverConn := net.Pipe()
	defer clientConn.Close()
	cc := newControlConnection(
		serverConn,
		viewResolverFunc(func(_ context.Context, req ViewRequest) (ViewUpstream, error) {
			if req.Path == "/ok" {
				return ViewUpstream{Host: host, Port: port, Path: "/ok"}, nil
			}
			return ViewUpstream{
				Host:    host,
				Port:    port,
				Path:    req.Path,
				Context: viewCtx,
				Release: func() { close(released) },
			}, nil
		}),
		nil,
		newTestIDEClient(t, ""),
	)
	defer cc.Close()

	protocols := new(http.Protocols)
	protocols.SetUnencryptedHTTP2(true)
	transport := &http.Transport{
		Protocols:   protocols,
		DialContext: func(context.Context, string, string) (net.Conn, error) { return clientConn, nil },
		HTTP2:       &http.HTTP2Config{MaxReceiveBufferPerStream: 64 * 1024},
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport}

	// Open /control first so the 10s initial control timer does not fire.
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

	// Open a streaming IDE HTTP request and intentionally do NOT read or close its body.
	stalledReq, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://daemon/ide/"+ideTestID+"/1/stream", nil)
	if err != nil {
		t.Fatal(err)
	}
	stalledResp, err := client.Do(stalledReq)
	if err != nil {
		t.Fatal(err)
	}
	defer stalledResp.Body.Close()

	select {
	case <-writing:
	case <-ctx.Done():
		t.Fatal("upstream did not begin streaming")
	}
	// Give the server a brief moment to fill the 64 KiB stream flow-control window and block on Write.
	time.Sleep(50 * time.Millisecond)

	cancelView()

	select {
	case <-released:
	case <-time.After(2 * time.Second):
		t.Fatal("local view cancellation did not release flow-control-blocked IDE HTTP stream")
	}

	// Subsequent requests on the same HTTP/2 connection still succeed.
	okReq, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://daemon/ide/"+ideTestID+"/1/ok", nil)
	if err != nil {
		t.Fatal(err)
	}
	okResp, err := client.Do(okReq)
	if err != nil {
		t.Fatalf("subsequent request failed: %v", err)
	}
	defer okResp.Body.Close()
	body, err := io.ReadAll(okResp.Body)
	if err != nil || string(body) != "healthy" {
		t.Fatalf("subsequent response body=%q err=%v", string(body), err)
	}
}

type blockedDeadlineResponseWriter struct {
	header       http.Header
	status       int
	writeStarted chan struct{}
	deadlineHit  chan struct{}
	writeOnce    sync.Once
	deadlineOnce sync.Once
}

func (w *blockedDeadlineResponseWriter) Header() http.Header { return w.header }
func (w *blockedDeadlineResponseWriter) WriteHeader(status int) {
	w.status = status
}
func (w *blockedDeadlineResponseWriter) Flush() {}
func (w *blockedDeadlineResponseWriter) SetWriteDeadline(deadline time.Time) error {
	if !deadline.IsZero() && !deadline.After(time.Now()) {
		w.deadlineOnce.Do(func() { close(w.deadlineHit) })
	}
	return nil
}
func (w *blockedDeadlineResponseWriter) Write(p []byte) (int, error) {
	w.writeOnce.Do(func() { close(w.writeStarted) })
	<-w.deadlineHit
	return 0, os.ErrDeadlineExceeded
}

type pausedDeadlineResponseWriter struct {
	*blockedDeadlineResponseWriter
	resume <-chan struct{}
}

func (w *pausedDeadlineResponseWriter) SetWriteDeadline(deadline time.Time) error {
	err := w.blockedDeadlineResponseWriter.SetWriteDeadline(deadline)
	<-w.resume
	return err
}

type ideTestRoundTripper func(*http.Request) (*http.Response, error)

func (f ideTestRoundTripper) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// A deadline can unblock the response copy before its callback returns. The handler must still
// wait for the callback so it cannot touch the writer after the handler returns.
func TestHandleIDE_WaitsForStartedWriteDeadlineCallback(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		viewCtx, cancelView := context.WithCancel(context.Background())
		defer cancelView()
		released := make(chan struct{})
		cc := &ControlConnection{
			resolver: viewResolverFunc(func(context.Context, ViewRequest) (ViewUpstream, error) {
				return ViewUpstream{Host: "127.0.0.1", Port: 8080, Path: "/", Context: viewCtx, Release: func() { close(released) }}, nil
			}),
			httpClient: &http.Client{Transport: ideTestRoundTripper(func(*http.Request) (*http.Response, error) {
				return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(bytes.NewBufferString("payload"))}, nil
			})},
		}
		resume := make(chan struct{})
		resumeDeadline := sync.OnceFunc(func() { close(resume) })
		defer resumeDeadline()
		writer := &pausedDeadlineResponseWriter{
			blockedDeadlineResponseWriter: &blockedDeadlineResponseWriter{
				header: make(http.Header), writeStarted: make(chan struct{}), deadlineHit: make(chan struct{}),
			},
			resume: resume,
		}
		done := make(chan any, 1)
		go func() {
			defer func() { done <- recover() }()
			cc.handleIDE(writer, httptest.NewRequest(http.MethodGet, "/ide/"+ideTestID+"/1/", nil))
		}()

		<-writer.writeStarted
		cancelView()
		<-writer.deadlineHit
		synctest.Wait()
		select {
		case <-released:
			t.Fatal("handler exited while the write deadline callback was still running")
		default:
		}

		resumeDeadline()
		if got := <-done; got != http.ErrAbortHandler {
			t.Fatalf("handler panic = %v, want http.ErrAbortHandler after the interrupted write", got)
		}
		select {
		case <-released:
		default:
			t.Fatal("handler did not release the view")
		}
	})
}

// Verifies local view cancellation triggers SetWriteDeadline and releases a flow-control-blocked
// IDE WebSocket bridge immediately without waiting for peer WINDOW_UPDATE or RST_STREAM.
func TestHandleIDE_LocalCancelReleasesFlowControlBlockedWebSocketStreamWithoutPeerReset(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()

	upstreamDone := make(chan struct{})
	go func() {
		defer close(upstreamDone)
		conn, acceptErr := listener.Accept()
		if acceptErr != nil {
			return
		}
		defer conn.Close()
		if _, reqErr := http.ReadRequest(bufio.NewReader(conn)); reqErr != nil {
			return
		}
		if _, writeErr := fmt.Fprint(conn, "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: accept\r\n\r\n"); writeErr != nil {
			return
		}
		_, _ = conn.Write([]byte("blocked-downstream-payload"))
		_, _ = io.Copy(io.Discard, conn)
	}()

	host, portText, err := net.SplitHostPort(listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatal(err)
	}

	viewCtx, cancelView := context.WithCancel(context.Background())
	defer cancelView()
	released := make(chan struct{})

	cc := &ControlConnection{
		resolver: viewResolverFunc(func(_ context.Context, req ViewRequest) (ViewUpstream, error) {
			return ViewUpstream{
				Host:    host,
				Port:    port,
				Path:    req.Path,
				Context: viewCtx,
				Release: func() { close(released) },
			}, nil
		}),
	}

	wsBodyReader, wsBodyWriter := io.Pipe()
	defer wsBodyWriter.Close()
	req := (&http.Request{
		Method: http.MethodConnect,
		URL:    &url.URL{Path: "/ide/" + ideTestID + "/1/ws"},
		Header: http.Header{
			":protocol":             {"websocket"},
			"Sec-WebSocket-Key":     {"client-key"},
			"Sec-WebSocket-Version": {"13"},
		},
		Body: wsBodyReader,
	}).WithContext(context.Background())
	writer := &blockedDeadlineResponseWriter{
		header:       make(http.Header),
		writeStarted: make(chan struct{}),
		deadlineHit:  make(chan struct{}),
	}

	done := make(chan any, 1)
	go func() {
		defer func() { done <- recover() }()
		cc.handleIDE(writer, req)
	}()

	select {
	case <-writer.writeStarted:
	case <-time.After(2 * time.Second):
		t.Fatal("websocket bridge did not block in downstream Write")
	}

	cancelView()

	select {
	case <-released:
	case <-time.After(2 * time.Second):
		t.Fatal("local view cancellation did not release flow-control-blocked IDE WebSocket stream")
	}
	select {
	case recovered := <-done:
		if recovered != nil {
			t.Fatalf("unexpected panic after local cancellation: %v", recovered)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("handleIDE did not exit after local cancellation")
	}
	<-upstreamDone
}
