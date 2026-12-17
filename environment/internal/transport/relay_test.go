package transport

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

type grantTestClock struct{ nanos atomic.Int64 }

func newGrantTestClock(now time.Time) *grantTestClock {
	clock := &grantTestClock{}
	clock.nanos.Store(now.UnixNano())
	return clock
}

func (clock *grantTestClock) Now() time.Time { return time.Unix(0, clock.nanos.Load()) }

func (clock *grantTestClock) Set(now time.Time) { clock.nanos.Store(now.UnixNano()) }

func grantTestKey(t *testing.T) noise.DHKey {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

type peerStreamEvent struct {
	kind      string
	reference string
	epoch     int64
	params    []byte
	scope     []byte
}

func grantTestConnection(t *testing.T, clock *grantTestClock, subject noise.DHKey) (*ControlConnection, *mux.Session, <-chan peerStreamEvent, context.CancelFunc) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	targetKey := grantTestKey(t)
	events := make(chan peerStreamEvent, 16)
	connection := &ControlConnection{ctx: ctx, localKey: targetKey}
	connection.grantNow = clock.Now
	peerStreams := make(map[string]capability.PeerStream)
	for _, kind := range []string{"file", "exec", "ide-data"} {
		streamType := kind
		peerStreams[streamType] = capability.PeerStream{
			Serve: func(ctx context.Context, stream *mux.Stream, reference string, epoch uint64, params, scope []byte) {
				if err := stream.Accept(nil); err != nil {
					return
				}
				events <- peerStreamEvent{kind: streamType, reference: reference, epoch: int64(epoch), params: append([]byte(nil), params...), scope: append([]byte(nil), scope...)}
				<-ctx.Done()
			},
			Admit: func(string, []byte) bool { return true },
		}
	}
	registrations := []capability.Registration{
		{Name: "file", Version: 1, PeerStreams: map[string]capability.PeerStream{"file": peerStreams["file"]}},
		{Name: "exec", Version: 1, PeerStreams: map[string]capability.PeerStream{"exec": peerStreams["exec"]}},
		{Name: "ide", Version: 1, PeerStreams: map[string]capability.PeerStream{"ide-data": peerStreams["ide-data"]}},
	}
	var err error
	connection.host, err = capability.NewHost(registrations)
	if err != nil {
		cancel()
		t.Fatal(err)
	}
	connectionGrantUpdate(t, connection, 1, []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: subject.Public}}}, nil)
	grantTestEnableCapabilities(t, ctx, connection, []*protocol.CapabilityDescriptor{
		{Name: "exec", Version: 1}, {Name: "file", Version: 1}, {Name: "ide", Version: 1},
	}, "file", "exec", "ide")

	daemonConn, peerConn := net.Pipe()
	go connection.acceptPeer(ctx, daemonConn, peerRelay, subject.Public)
	peer, err := mux.Dial(ctx, peerConn, mux.Config{Noise: &mux.NoiseConfig{StaticKey: subject, PeerStatic: targetKey.Public}})
	if err != nil {
		cancel()
		t.Fatalf("Noise Mux handshake: %v", err)
	}
	return connection, peer, events, cancel
}

func grantTestEnableCapabilities(t *testing.T, ctx context.Context, connection *ControlConnection, entries []*protocol.CapabilityDescriptor, enabled ...string) {
	t.Helper()
	left, right := net.Pipe()
	client, daemon := relayTestOuter(t, ctx, left, right)
	t.Cleanup(func() { _ = client.Close(); _ = daemon.Close() })
	go func() {
		inbound, err := daemon.AcceptStream(ctx)
		if err != nil {
			return
		}
		connection.host.Route(ctx, inbound, productionEnvironmentID, nil,
			func(context.Context, *protocol.Envelope) error { return nil },
			func(context.Context, *protocol.Envelope) error { return nil })
	}()
	capabilities := openCatalog(t, ctx, client, entries)
	selectCapabilities(t, capabilities, enabled, false)
}

func relayTestOuter(t *testing.T, ctx context.Context, left, right net.Conn) (*mux.Session, *mux.Session) {
	t.Helper()
	client, err := mux.Dial(ctx, left, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	daemon, err := mux.Accept(ctx, right, mux.Config{})
	if err != nil {
		_ = client.Close()
		t.Fatal(err)
	}
	return client, daemon
}

func connectionGrantUpdate(t *testing.T, connection *ControlConnection, sequence uint64, grants []*protocol.Grant, revoked []*protocol.GrantKey) {
	t.Helper()
	if err := connection.applyGrantUpdate(&protocol.GrantUpdate{Sequence: sequence, Grants: grants, Revoked: revoked}); err != nil {
		t.Fatalf("apply grant update %d: %v", sequence, err)
	}
}

func grantTestOpen(t *testing.T, session *mux.Session, streamType, reference string, epoch int64, data []byte) (*mux.Stream, error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	params, err := proto.Marshal(&protocol.EndToEndOpen{Reference: reference, BindingEpoch: epoch, Params: data})
	if err != nil {
		t.Fatal(err)
	}
	priority := uint8(1)
	if streamType == "file" {
		priority = 2
	}
	stream, err := session.OpenStream(ctx, streamType, params, priority)
	if err != nil {
		return nil, err
	}
	_, err = stream.WaitOpen(ctx)
	return stream, err
}

func TestGrantAdmissionRejectsUnlistedNoiseIdentity(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	subject, otherSubject, target := grantTestKey(t), grantTestKey(t), grantTestKey(t)
	connection := &ControlConnection{ctx: ctx, localKey: target}
	connection.grantNow = time.Now
	connectionGrantUpdate(t, connection, 1, []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: otherSubject.Public}}}, nil)

	daemonConn, peerConn := net.Pipe()
	go connection.acceptPeer(ctx, daemonConn, peerRelay, subject.Public)
	peer, err := mux.Dial(ctx, peerConn, mux.Config{Noise: &mux.NoiseConfig{StaticKey: subject, PeerStatic: target.Public}})
	if peer != nil {
		_ = peer.Close()
	}
	var muxErr *mux.Error
	if !errors.As(err, &muxErr) || muxErr.Code != mux.Unauthorized {
		t.Fatalf("Noise handshake for an ungranted subject = %v, want UNAUTHORIZED", err)
	}
}

func TestGrantAdmissionNoiseHandshakeAndStreamMatrix(t *testing.T) {
	clock := newGrantTestClock(time.Date(2025, 1, 2, 3, 4, 5, 0, time.UTC))
	subject := grantTestKey(t)
	connection, peer, events, cancel := grantTestConnection(t, clock, subject)
	defer cancel()
	defer peer.Close()

	fileScope, execScope := []byte("file scope"), []byte("exec scope")
	grants := []*protocol.Grant{
		{Key: &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "file", Reference: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"}, Params: fileScope},
		{Key: &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "exec", Reference: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"}, Params: execScope},
		{Key: &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "ide-data", Reference: "cccccccc-cccc-4ccc-8ccc-cccccccccccc"}, BindingEpoch: 7},
	}
	connectionGrantUpdate(t, connection, 2, grants, nil)
	for _, test := range []struct {
		name      string
		stream    string
		reference string
		epoch     int64
		params    []byte
		scope     []byte
		allowed   bool
	}{
		{"file exact grant", "file", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 0, []byte("file params"), fileScope, true},
		{"exec exact grant", "exec", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 0, []byte("exec params"), execScope, true},
		{"ide exact grant", "ide-data", "cccccccc-cccc-4ccc-8ccc-cccccccccccc", 7, []byte("ide params"), nil, true},
		{"ungranted reference", "file", "dddddddd-dddd-4ddd-8ddd-dddddddddddd", 0, nil, nil, false},
		{"ungranted stream type", "mcp", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 0, nil, nil, false},
		{"same reference different type", "exec", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 0, nil, nil, false},
	} {
		t.Run(test.name, func(t *testing.T) {
			stream, err := grantTestOpen(t, peer, test.stream, test.reference, test.epoch, test.params)
			if test.allowed && err != nil || !test.allowed && !grantAdmissionRejected(err) {
				if stream != nil {
					_ = stream.Reset(mux.Cancel)
				}
				t.Fatalf("OPEN %s/%s error = %v, allowed=%t", test.stream, test.reference, err, test.allowed)
			}
			if test.allowed {
				select {
				case event := <-events:
					if event.kind != test.stream || event.reference != test.reference || event.epoch != test.epoch ||
						!bytes.Equal(event.params, test.params) || !bytes.Equal(event.scope, test.scope) {
						t.Fatalf("admitted stream event = %+v", event)
					}
				case <-time.After(time.Second):
					t.Fatal("authorized stream handler was not called")
				}
			}
			if stream != nil {
				_ = stream.Reset(mux.Cancel)
			}
		})
	}
}

func TestSixtySecondGrantRenewalKeepsLiveNoisePeerStreamUntilRenewedExpiry(t *testing.T) {
	clock := newGrantTestClock(time.Date(2025, 2, 3, 4, 5, 6, 0, time.UTC))
	subject := grantTestKey(t)
	connection, peer, events, cancel := grantTestConnection(t, clock, subject)
	defer cancel()
	defer peer.Close()

	connectionKey := &protocol.GrantKey{SubjectKey: subject.Public}
	streamKey := &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "file", Reference: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"}
	connectionGrantUpdate(t, connection, 2, []*protocol.Grant{{Key: streamKey, Params: []byte("scope")}}, nil)
	active, err := grantTestOpen(t, peer, "file", streamKey.Reference, 0, nil)
	if err != nil {
		t.Fatalf("authorized OPEN: %v", err)
	}
	assertPeerStreamEvent(t, events, "file", streamKey.Reference)

	// The Java registry's holder renewal arrives at 60 seconds with both grants.
	clock.Set(clock.Now().Add(60 * time.Second))
	connectionGrantUpdate(t, connection, 3, []*protocol.Grant{
		{Key: connectionKey},
		{Key: streamKey, Params: []byte("scope")},
	}, nil)
	clock.Set(clock.Now().Add(10*time.Minute - time.Second))
	connection.expireGrants()
	select {
	case <-active.Context().Done():
		t.Fatal("renewed live stream expired before its renewed lease deadline")
	default:
	}
	if !connection.hasConnectionGrant(subject.Public) {
		t.Fatal("renewed connection grant expired before its renewed lease deadline")
	}

	clock.Set(clock.Now().Add(time.Second))
	connection.expireGrants()
	assertPeerStreamReset(t, active)
	select {
	case <-peer.Done():
	case <-time.After(time.Second):
		t.Fatal("renewed connection grant expiry did not close the live Noise peer")
	}
}

func TestConnectionGrantRevocationResetsLiveNoisePeerStream(t *testing.T) {
	clock := newGrantTestClock(time.Date(2025, 2, 3, 4, 5, 6, 0, time.UTC))
	subject := grantTestKey(t)
	connection, peer, events, cancel := grantTestConnection(t, clock, subject)
	defer cancel()
	defer peer.Close()

	streamKey := &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "file", Reference: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"}
	connectionGrantUpdate(t, connection, 2, []*protocol.Grant{{Key: streamKey, Params: []byte("scope")}}, nil)
	active, err := grantTestOpen(t, peer, "file", streamKey.Reference, 0, nil)
	if err != nil {
		t.Fatalf("authorized OPEN: %v", err)
	}
	assertPeerStreamEvent(t, events, "file", streamKey.Reference)

	connectionGrantUpdate(t, connection, 3, nil, []*protocol.GrantKey{{SubjectKey: subject.Public}})
	assertPeerStreamReset(t, active)
	select {
	case <-peer.Done():
	case <-time.After(time.Second):
		t.Fatal("connection grant revocation did not close the live Noise peer")
	}
}

func TestGrantRevocationAndExpiryResetAdmittedStream(t *testing.T) {
	clock := newGrantTestClock(time.Date(2025, 2, 3, 4, 5, 6, 0, time.UTC))
	subject := grantTestKey(t)
	connection, peer, events, cancel := grantTestConnection(t, clock, subject)
	defer cancel()
	defer peer.Close()

	fileKey := &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "file", Reference: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"}
	connectionGrantUpdate(t, connection, 2, []*protocol.Grant{{Key: fileKey, Params: []byte("file scope")}}, nil)
	active, err := grantTestOpen(t, peer, "file", fileKey.Reference, 0, []byte("file params"))
	if err != nil {
		t.Fatalf("authorized OPEN: %v", err)
	}
	assertPeerStreamEvent(t, events, "file", fileKey.Reference)
	connectionGrantUpdate(t, connection, 3, nil, []*protocol.GrantKey{fileKey})
	assertPeerStreamReset(t, active)
	if _, err := grantTestOpen(t, peer, "file", fileKey.Reference, 0, nil); !grantAdmissionRejected(err) {
		t.Fatalf("revoked grant OPEN error = %v, want UNAUTHORIZED", err)
	}

	expiresKey := &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "exec", Reference: "ffffffff-ffff-4fff-8fff-ffffffffffff"}
	connectionGrantUpdate(t, connection, 4, []*protocol.Grant{{Key: expiresKey, Params: []byte("exec scope")}}, nil)
	expiring, err := grantTestOpen(t, peer, "exec", expiresKey.Reference, 0, []byte("exec params"))
	if err != nil {
		t.Fatalf("authorized OPEN before expiry: %v", err)
	}
	assertPeerStreamEvent(t, events, "exec", expiresKey.Reference)
	clock.Set(clock.Now().Add(9 * time.Minute))
	connectionGrantUpdate(t, connection, 5, []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: subject.Public}}}, nil)
	clock.Set(clock.Now().Add(time.Minute))
	connection.expireGrants()
	assertPeerStreamReset(t, expiring)
	if _, err := grantTestOpen(t, peer, "exec", expiresKey.Reference, 0, nil); !grantAdmissionRejected(err) {
		t.Fatalf("expired grant OPEN error = %v, want UNAUTHORIZED", err)
	}

	clock.Set(clock.Now().Add(10 * time.Minute))
	connection.expireGrants()
	select {
	case <-peer.Done():
	case <-time.After(time.Second):
		t.Fatal("expired connection grant did not close the peer session")
	}
	if current, route := connection.currentPeer(subject.Public); current != nil || route != "" {
		t.Fatalf("peer after connection expiry = (%p, %q), want no current session", current, route)
	}
}

func assertPeerStreamEvent(t *testing.T, events <-chan peerStreamEvent, kind, reference string) {
	t.Helper()
	select {
	case event := <-events:
		if event.kind != kind || event.reference != reference {
			t.Fatalf("admitted stream event = %+v, want %s/%s", event, kind, reference)
		}
	case <-time.After(time.Second):
		t.Fatalf("handler did not observe authorized %s/%s stream", kind, reference)
	}
}

func grantAdmissionRejected(err error) bool {
	var muxErr *mux.Error
	return errors.As(err, &muxErr) && muxErr.Code == mux.Unauthorized
}

func assertPeerStreamReset(t *testing.T, stream *mux.Stream) {
	t.Helper()
	_ = stream.CloseWrite()
	read := make(chan error, 1)
	go func() {
		_, err := stream.Read(make([]byte, 1))
		read <- err
	}()
	select {
	case err := <-read:
		if err == nil || errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("stream read after grant removal = %v, want reset", err)
		}
	case <-time.After(time.Second):
		t.Fatal("stream remained open after grant removal")
	}
}
