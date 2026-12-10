package transport

import (
	"bufio"
	"context"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
)

const ideDataToken = "85233010-ccc0-460f-9894-d3ee11452bf1"
const ideDataParams = `{"viewId":"` + muxInteropView + `","bindingEpoch":"42","reconnectionToken":"` + ideDataToken + `","reconnect":false}`

func TestIDEDataLoopbackMux(t *testing.T) {
	for _, mode := range []string{"client-fin", "upstream-fin", "bad-accept", "auth-revoked-before-101", "binding-revoked-after-101", "peer-reset-after-101"} {
		t.Run(mode, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			auth, revokeAuth := context.WithCancel(ctx)
			defer revokeAuth()
			binding, revokeBinding := context.WithCancel(ctx)
			defer revokeBinding()
			listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			deadline, _ := ctx.Deadline()
			_ = listener.SetDeadline(deadline)
			out, in := openIDETestStream(t, ctx, "ide-data", []byte(ideDataParams))
			released := make(chan struct{})
			done := make(chan struct{})
			port := listener.Addr().(*net.TCPAddr).Port
			go func() {
				defer close(done)
				serveIDEDataMuxStream(auth, in, viewResolverFunc(func(_ context.Context, req ViewRequest) (ViewUpstream, error) {
					if req.ViewID != muxInteropView || req.BindingEpoch != 42 || len(req.Headers) != 0 {
						return ViewUpstream{}, fmt.Errorf("wrong resolved authority")
					}
					return ViewUpstream{Host: "127.0.0.1", Port: port, Path: "/__kk/ide/view/" + muxInteropView + "/42" + req.Path,
						Context: binding, Release: func() { close(released) }, Cookie: "code-server-session=fixture",
						Headers: http.Header{"X-Kk-Studio-Origin": {"must-not-forward"}}}, nil
				}))
			}()
			conn, err := listener.AcceptTCP()
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			_ = conn.SetDeadline(deadline)
			reader := bufio.NewReader(conn)
			req, err := http.ReadRequest(reader)
			if err != nil {
				t.Fatal(err)
			}
			key := req.Header.Get("Sec-WebSocket-Key")
			nonce, err := base64.StdEncoding.DecodeString(key)
			query := req.URL.Query()
			if err != nil || len(nonce) != 16 || req.Method != "GET" || req.Host != "127.0.0.1:"+strconv.Itoa(port) ||
				req.URL.Path != "/__kk/ide/view/"+muxInteropView+"/42/" || len(query) != 3 || query.Get("skipWebSocketFrames") != "true" ||
				query.Get("reconnectionToken") != ideDataToken || query.Get("reconnection") != "false" ||
				req.Header.Get("Connection") != "Upgrade" || req.Header.Get("Upgrade") != "websocket" || req.Header.Get("Sec-WebSocket-Version") != "13" ||
				req.Header.Get("Cookie") != "code-server-session=fixture" || req.Header.Get("X-KK-Studio-Origin") != "" {
				t.Fatal("invalid fixed local upgrade request")
			}
			probe, abort := context.WithCancel(ctx)
			abort()
			if _, err := out.WaitOpen(probe); err != context.Canceled {
				t.Fatalf("OPEN resolved before local upgrade: %v", err)
			}

			if mode == "auth-revoked-before-101" {
				revokeAuth()
			} else {
				digest := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
				accept := base64.StdEncoding.EncodeToString(digest[:])
				if mode == "bad-accept" {
					accept = "bad"
				}
				// Send arbitrary protocol bytes in the same write as the upgrade headers.
				if _, err := fmt.Fprintf(conn, "HTTP/1.1 101 Switching Protocols\r\nConnection: keep-alive, Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: %s\r\n\r\n\x00\xff", accept); err != nil {
					t.Fatal(err)
				}
			}
			ack, err := out.WaitOpen(ctx)
			switch mode {
			case "bad-accept", "auth-revoked-before-101":
				if _, ok := err.(*mux.Error); !ok {
					t.Fatalf("expected reset without ACK, got %v", err)
				}
			default:
				if err != nil || len(ack) != 0 {
					t.Fatalf("ACK = %x, %v", ack, err)
				}
				assertIDEDataBytes(t, out, "\x00\xff")
			}
			switch mode {
			case "client-fin", "upstream-fin":
				if mode == "upstream-fin" {
					_ = conn.CloseWrite()
					assertIDEDataBytes(t, out, "")
				}
				if _, err := io.WriteString(out, "\xfe\x00"); err != nil {
					t.Fatal(err)
				}
				if err := out.CloseWrite(); err != nil {
					t.Fatal(err)
				}
				assertIDEDataBytes(t, reader, "\xfe\x00")
				assertIDEDataBytes(t, reader, "")
				if mode == "client-fin" {
					if _, err := io.WriteString(conn, "after FIN"); err != nil {
						t.Fatal(err)
					}
					_ = conn.CloseWrite()
					assertIDEDataBytes(t, out, "after FIN")
					assertIDEDataBytes(t, out, "")
				}
			case "binding-revoked-after-101":
				revokeBinding()
				if _, err := out.Read(make([]byte, 1)); err == nil || err == io.EOF {
					t.Fatalf("expected revocation reset, got %v", err)
				}
			case "peer-reset-after-101":
				_ = out.Close()
			}
			select {
			case <-done:
			case <-ctx.Done():
				t.Fatal("handler did not terminate")
			}
			select {
			case <-released:
			default:
				t.Fatal("upstream was not released")
			}
		})
	}
}

func TestIDEDataRejectsInvalidOpen(t *testing.T) {
	for name, params := range map[string]string{
		"duplicate":          strings.Replace(ideDataParams, `"reconnect":false`, `"reconnect":true,"reconnect":false`, 1),
		"unknown":            strings.Replace(ideDataParams, `"reconnect"`, `"Reconnect"`, 1),
		"noncanonical-epoch": strings.Replace(ideDataParams, `"42"`, `"042"`, 1),
		"overflow-epoch":     strings.Replace(ideDataParams, `"42"`, `"9223372036854775808"`, 1),
		"null-flag":          strings.Replace(ideDataParams, "false", "null", 1),
		"invalid-uuid":       strings.Replace(ideDataParams, ideDataToken, strings.ToUpper(ideDataToken), 1),
	} {
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			out, in := openIDETestStream(t, ctx, "ide-data", []byte(params))
			serveIDEDataMuxStream(ctx, in, viewResolverFunc(func(context.Context, ViewRequest) (ViewUpstream, error) {
				t.Fatal("invalid OPEN reached the resolver")
				return ViewUpstream{}, nil
			}))
			if _, err := out.WaitOpen(ctx); err == nil {
				t.Fatal("invalid OPEN was acknowledged")
			}
		})
	}
}

func assertIDEDataBytes(t *testing.T, r io.Reader, want string) {
	t.Helper()
	if want == "" {
		if n, err := r.Read(make([]byte, 1)); n != 0 || err != io.EOF {
			t.Fatalf("expected FIN, got %d bytes and %v", n, err)
		}
		return
	}
	data := make([]byte, len(want))
	if _, err := io.ReadFull(r, data); err != nil || string(data) != want {
		t.Fatalf("data = %x, %v; want %x", data, err, want)
	}
}

func openIDETestStream(t *testing.T, ctx context.Context, streamType string, params []byte) (*mux.Stream, *mux.Stream) {
	t.Helper()
	left, right := net.Pipe()
	t.Cleanup(func() { _ = left.Close(); _ = right.Close() })
	server := make(chan *mux.Session, 1)
	go func() {
		s, err := mux.Accept(ctx, right, mux.Config{})
		if err != nil {
			t.Error(err)
		}
		server <- s
	}()
	client, err := mux.Dial(ctx, left, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = client.Close() })
	peer := <-server
	if peer == nil {
		t.Fatal("could not establish peer Mux session")
	}
	t.Cleanup(func() { _ = peer.Close() })
	// Bound stream reads too; the Mux Stream does not expose per-read deadlines.
	stop := context.AfterFunc(ctx, func() { _ = left.Close(); _ = right.Close() })
	t.Cleanup(func() { stop() })
	out, err := client.OpenStream(ctx, streamType, params, 1)
	if err != nil {
		t.Fatal(err)
	}
	in, err := peer.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	return out, in
}
