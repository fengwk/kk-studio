package transport

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

// HTTP-only exchanges reject informational responses.
func TestIDEMuxResponseRejectsNonFinalHTTPStatus(t *testing.T) {
	for _, status := range []int{http.StatusContinue, http.StatusSwitchingProtocols, 600} {
		var output bytes.Buffer
		if err := writeIDEMuxResponse(&output, status, nil); err == nil || output.Len() != 0 {
			t.Fatalf("accepted invalid IDE HTTP response status %d", status)
		}
	}
	var output bytes.Buffer
	if err := writeIDEMuxResponse(&output, http.StatusOK, nil); err != nil {
		t.Fatal(err)
	}
	payload, err := protocol.ReadFrame(&output)
	if err != nil {
		t.Fatal(err)
	}
	var response protocol.IdeStreamResponse
	if err := proto.Unmarshal(payload, &response); err != nil {
		t.Fatal(err)
	}
	if response.GetStatus() != http.StatusOK {
		t.Fatalf("response status = %d, want %d", response.GetStatus(), http.StatusOK)
	}
}

const muxInteropEnvironmentID int64 = 9501
const muxInteropView = "7e0f462d-09a2-4d04-a173-c3c77ede83e0"

type viewResolverFunc func(context.Context, ViewRequest) (ViewUpstream, error)

func (f viewResolverFunc) ResolveView(ctx context.Context, request ViewRequest) (ViewUpstream, error) {
	return f(ctx, request)
}

type muxInteropViewGone struct{}

func (muxInteropViewGone) Error() string     { return "stale test IDE view" }
func (muxInteropViewGone) ErrorCode() string { return "VIEW_GONE" }

// TestIDEMuxInteropPeer is run by MuxIdeCrossLanguageTest as a child process. AUTH uses
// a fixture value so it tests only the post-authentication IDE transport, not registration.
func TestIDEMuxInteropPeer(t *testing.T) {
	addr := os.Getenv("IDE_MUX_TEST_ADDR")
	if addr == "" {
		t.Skip("started by the Java Mux IDE interop test")
	}
	pinned, err := hex.DecodeString(os.Getenv("IDE_MUX_TEST_STUDIO_KEY"))
	if err != nil {
		t.Fatal(err)
	}
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	session, err := mux.Dial(ctx, conn, mux.Config{
		Noise: &mux.NoiseConfig{StaticKey: key, PeerStatic: pinned}, AuthPayload: []byte("ide-fixture"),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer session.Close()
	assertMuxControlRoundTrip(t, ctx, session)

	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/range":
			if r.Method != http.MethodGet || r.URL.RawQuery != "v=one%20two" || len(r.Header.Values("Range")) != 1 || r.Header.Get("Range") != "bytes=1-2" {
				http.Error(w, "lost request metadata", http.StatusBadRequest)
				return
			}
			w.Header().Set("Content-Range", "bytes 1-2/4")
			w.WriteHeader(http.StatusPartialContent)
			_, _ = io.WriteString(w, "bc")
		case "/upload":
			body, err := io.ReadAll(r.Body)
			if err != nil || r.Method != http.MethodPost || r.Header.Get("Content-Type") != "application/octet-stream" || string(body) != "body" {
				http.Error(w, "lost request body or metadata", http.StatusBadRequest)
				return
			}
			w.WriteHeader(http.StatusCreated)
		case "/refused":
			w.Header().Set("X-Refused", "true")
			w.WriteHeader(http.StatusForbidden)
			_, _ = io.WriteString(w, "refused")
		default:
			http.NotFound(w, r)
		}
	}))
	defer upstream.Close()
	host, portText, err := net.SplitHostPort(upstream.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatal(err)
	}
	resolver := viewResolverFunc(func(_ context.Context, request ViewRequest) (ViewUpstream, error) {
		if request.ViewID != muxInteropView || request.BindingEpoch != 42 {
			return ViewUpstream{}, muxInteropViewGone{}
		}
		headers := cloneEndToEndHeaders(request.Headers)
		return ViewUpstream{Host: host, Port: port, Path: request.Path, Headers: headers}, nil
	})
	for range 3 {
		stream, err := session.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		serveIDEMuxStream(ctx, stream, resolver, upstream.Client())
	}
	assertMuxGrantLifecycle(t, ctx, session)
	select {
	case <-session.Done():
	case <-ctx.Done():
		t.Fatalf("waiting for Studio to close the fixture session: %v", ctx.Err())
	}
}

func TestIDEMuxPeerResetCancelsIdleUpstream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	left, right := net.Pipe()
	type sessionResult struct {
		session *mux.Session
		err     error
	}
	serverResult := make(chan sessionResult, 1)
	go func() {
		session, err := mux.Accept(ctx, right, mux.Config{})
		serverResult <- sessionResult{session: session, err: err}
	}()
	client, err := mux.Dial(ctx, left, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	server := <-serverResult
	if server.err != nil {
		t.Fatal(server.err)
	}
	defer client.Close()
	defer server.session.Close()

	started := make(chan struct{})
	canceled := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(started)
		<-r.Context().Done()
		close(canceled)
	}))
	defer upstream.Close()
	host, portText, err := net.SplitHostPort(upstream.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatal(err)
	}
	resolver := viewResolverFunc(func(context.Context, ViewRequest) (ViewUpstream, error) {
		return ViewUpstream{Host: host, Port: port, Path: "/hold"}, nil
	})
	open, err := proto.Marshal(&protocol.IdeStreamOpen{
		ViewId: muxInteropView, BindingEpoch: 42, Method: http.MethodGet, PathAndQuery: "/hold",
		ContentLength: proto.Int64(0),
	})
	if err != nil {
		t.Fatal(err)
	}
	out, err := client.OpenStream(ctx, "ide-http", open, 1)
	if err != nil {
		t.Fatal(err)
	}
	in, err := server.session.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	served := make(chan struct{})
	go func() {
		serveIDEMuxStream(ctx, in, resolver, http.DefaultClient)
		close(served)
	}()
	if _, err := out.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatalf("upstream request did not start: %v", ctx.Err())
	}
	if err := out.Reset(mux.Cancel); err != nil {
		t.Fatal(err)
	}
	select {
	case <-in.Context().Done():
	case <-ctx.Done():
		t.Fatalf("peer RST did not cancel Mux stream context: %v", ctx.Err())
	}
	select {
	case <-canceled:
	case <-ctx.Done():
		t.Fatalf("peer RST did not cancel idle upstream request: %v", ctx.Err())
	}
	select {
	case <-served:
	case <-ctx.Done():
		t.Fatalf("IDE stream handler did not stop after peer RST: %v", ctx.Err())
	}
}

func assertMuxGrantLifecycle(t *testing.T, ctx context.Context, session *mux.Session) {
	t.Helper()
	relayKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	peerEvents := make(chan struct{}, 2)
	connection := &ControlConnection{
		session: session, environmentID: muxInteropEnvironmentID, localKey: relayKey, ctx: ctx,
		ready: make(chan struct{}), done: make(chan struct{}),
	}
	connection.host, err = capability.NewHost([]capability.Registration{{
		Name: "ide", Version: 1,
		PeerStreams: map[string]capability.PeerStream{
			"ide-data": {Serve: func(ctx context.Context, stream *mux.Stream, _ string, _ uint64, _, _ []byte) {
				if err := stream.Accept(nil); err != nil {
					return
				}
				peerEvents <- struct{}{}
				<-ctx.Done()
			}},
		},
	}})
	if err != nil {
		t.Fatal(err)
	}
	close(connection.ready)
	go connection.acceptPeerStreams()

	keyStream, err := session.OpenStream(ctx, "fixture-relay-key", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if ack, err := keyStream.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("fixture relay-key OPEN_ACK = %x, error %v", ack, err)
	}
	if _, err := keyStream.Write(relayKey.Public); err != nil {
		t.Fatal(err)
	}
	if err := keyStream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-connection.host.Negotiated():
	case <-ctx.Done():
		t.Fatalf("waiting for IDE capability selection: %v", ctx.Err())
	}

	stream, err := session.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if ack, err := stream.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("grant control OPEN_ACK = %x, error %v", ack, err)
	}
	connection.control = stream
	var connectionKey, streamKey *protocol.GrantKey
	clock := newGrantTestClock(time.Date(2025, 1, 2, 3, 4, 5, 0, time.UTC))
	connection.grantNow = clock.Now
	for _, expectedSequence := range []uint64{1, 2, 3, 4, 5} {
		binary, err := protocol.ReadFrame(stream)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := protocol.UnmarshalEnvelope(binary)
		if err != nil || envelope.GetMessageType() != protocol.MessageType_GRANT_UPDATE || envelope.GetEnvironmentId() != muxInteropEnvironmentID {
			t.Fatalf("grant update envelope = %v, error %v", envelope, err)
		}
		update := envelope.GetGrantUpdate()
		if update.GetSequence() != expectedSequence {
			t.Fatalf("received grant sequence = %d, want %d", update.GetSequence(), expectedSequence)
		}
		switch expectedSequence {
		case 1:
			grants := update.GetGrants()
			if len(grants) != 2 {
				t.Fatalf("initial grants = %d, want connection and stream", len(grants))
			}
			connectionKey = grants[0].GetKey()
			streamKey = grants[1].GetKey()
			if len(connectionKey.GetSubjectKey()) != 32 || connectionKey.GetStreamType() != "" ||
				streamKey.GetStreamType() != "ide-data" || streamKey.GetReference() != muxInteropView ||
				!bytes.Equal(connectionKey.GetSubjectKey(), streamKey.GetSubjectKey()) ||
				grants[1].GetBindingEpoch() != 42 {
				t.Fatalf("initial Java grant keys are malformed: %v", grants)
			}
		case 2:
			clock.Set(clock.Now().Add(60 * time.Second))
			want := &protocol.GrantUpdate{Sequence: 2, Grants: []*protocol.Grant{
				{Key: connectionKey}, {Key: streamKey, BindingEpoch: 42},
			}}
			if !proto.Equal(update, want) {
				t.Fatalf("60-second renewal = %v, want %v", update, want)
			}
		case 3:
			if !proto.Equal(update, &protocol.GrantUpdate{Sequence: 3, Revoked: []*protocol.GrantKey{streamKey}}) {
				t.Fatalf("stream revocation = %v", update)
			}
		case 4:
			if !proto.Equal(update, &protocol.GrantUpdate{Sequence: 4, Grants: []*protocol.Grant{{Key: streamKey, BindingEpoch: 42}}}) {
				t.Fatalf("stream grant reissue = %v", update)
			}
		case 5:
			if !proto.Equal(update, &protocol.GrantUpdate{Sequence: 5, Revoked: []*protocol.GrantKey{connectionKey}}) {
				t.Fatalf("connection revocation = %v", update)
			}
		}
		if err := connection.receiveGrants(ctx, update); err != nil {
			t.Fatal(err)
		}
		connection.grantMu.Lock()
		connectionGranted := connection.grants[identifyGrant(connectionKey)] != nil
		streamEntry := connection.grants[identifyGrant(streamKey)]
		streamGranted := streamEntry != nil
		if expectedSequence == 2 {
			wantExpiry := clock.Now().Add(grantLifetime)
			if !streamEntry.expiry.Equal(wantExpiry) {
				connection.grantMu.Unlock()
				t.Fatalf("renewed grant expiry = %s, want %s", streamEntry.expiry, wantExpiry)
			}
		}
		connection.grantMu.Unlock()
		wantConnection, wantStream := expectedSequence < 5, expectedSequence != 3
		if connectionGranted != wantConnection || streamGranted != wantStream {
			t.Fatalf("after grant update %d: connection=%v stream=%v, want connection=%v stream=%v", expectedSequence, connectionGranted, streamGranted, wantConnection, wantStream)
		}
		if expectedSequence == 2 || expectedSequence == 4 {
			select {
			case <-peerEvents:
			case <-ctx.Done():
				t.Fatalf("no live IDE peer stream observed for grant update %d: %v", expectedSequence, ctx.Err())
			}
		}
	}
	// Java closes the session once it reads this side's FIN, so its own FIN must arrive first.
	if _, err := stream.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("grant control read after Java FIN = %v, want EOF", err)
	}
	if err := stream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
}

func assertMuxControlRoundTrip(t *testing.T, ctx context.Context, session *mux.Session) {
	t.Helper()
	stream, err := session.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	if ack, err := stream.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("control OPEN_ACK = %x, error %v", ack, err)
	}
	envelope := &protocol.Envelope{
		MessageType:   protocol.MessageType_HEARTBEAT,
		EnvironmentId: proto.Int64(muxInteropEnvironmentID),
		Payload: &protocol.Envelope_Heartbeat{Heartbeat: &protocol.Heartbeat{
			RuntimeStatus: &protocol.RuntimeSnapshot{Revision: proto.Int64(1), Status: &protocol.RuntimeBody{DaemonVersion: proto.String("1.3.6")}},
		}},
	}
	payload, err := protocol.MarshalEnvelope(envelope)
	if err != nil {
		t.Fatal(err)
	}
	frame, err := protocol.EncodeFrame(payload)
	if err != nil {
		t.Fatal(err)
	}
	// Fragment the prefix across two Mux DATA frames to check stream-oriented decoding.
	if _, err := stream.Write(frame[:2]); err != nil {
		t.Fatal(err)
	}
	if _, err := stream.Write(frame[2:]); err != nil {
		t.Fatal(err)
	}
	if err := stream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	binary, err := protocol.ReadFrame(stream)
	if err != nil {
		t.Fatal(err)
	}
	reply, err := protocol.UnmarshalEnvelope(binary)
	if err != nil || !proto.Equal(envelope, reply) {
		t.Fatalf("unexpected control reply %v, error %v", reply, err)
	}
	if _, err := stream.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("expected control FIN, got %v", err)
	}
}
