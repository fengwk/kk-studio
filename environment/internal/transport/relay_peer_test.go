package transport

import (
	"bytes"
	"context"
	"io"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

func TestPeerRouteConvergesOnDirectSession(t *testing.T) {
	for _, order := range []string{"relay-first", "direct-first"} {
		t.Run(order, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			localKey, remoteKey := grantTestKey(t), grantTestKey(t)
			connection := &ControlConnection{ctx: ctx, localKey: localKey}
			key := remoteKey.Public
			relay, relayCounterpart := grantTestMuxPair(t, ctx, localKey, remoteKey)
			defer relay.Close()
			defer relayCounterpart.Close()
			direct, directCounterpart := grantTestMuxPair(t, ctx, localKey, remoteKey)
			defer direct.Close()
			defer directCounterpart.Close()

			registerRelay := func() {
				connection.registerPeer(relay, key, peerRelay, true)
			}
			registerDirect := func() {
				connection.registerPeer(direct, key, peerP2P, true)
			}
			if order == "relay-first" {
				registerRelay()
				registerDirect()
			} else {
				registerDirect()
				registerRelay()
			}

			winner, route := connection.currentPeer(key)
			if winner != direct || route != peerP2P {
				t.Fatalf("converged peer = (%p, %q), want direct session (%p, %q)", winner, route, direct, peerP2P)
			}

			connection = &ControlConnection{ctx: ctx, localKey: localKey}
			connectionGrantUpdate(t, connection, 1, []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: key}}}, nil)
			outbound, outboundCounterpart := grantTestMuxPair(t, ctx, localKey, remoteKey)
			defer outbound.Close()
			defer outboundCounterpart.Close()
			inboundCounterpart, inbound := grantTestMuxPair(t, ctx, remoteKey, localKey)
			defer inbound.Close()
			defer inboundCounterpart.Close()
			registerOutbound := func() { connection.registerPeer(outbound, key, peerRelay, true) }
			registerInbound := func() { connection.registerPeer(inbound, key, peerRelay, false) }
			if order == "relay-first" {
				registerOutbound()
				registerInbound()
			} else {
				registerInbound()
				registerOutbound()
			}
			winner, route = connection.currentPeer(key)
			want := inbound
			if bytes.Compare(localKey.Public, remoteKey.Public) < 0 {
				want = outbound
			}
			if winner != want || route != peerRelay {
				t.Fatalf("same-route convergence = (%p, %q), want selected origin (%p, %q)", winner, route, want, peerRelay)
			}
		})
	}
}

func TestConcurrentInboundRelayPeersRemainUsable(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	localKey, remoteKey := grantTestKey(t), grantTestKey(t)
	connection := &ControlConnection{ctx: ctx, localKey: localKey}
	const reference = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	connectionGrantUpdate(t, connection, 1, []*protocol.Grant{
		{Key: &protocol.GrantKey{SubjectKey: remoteKey.Public}},
		{Key: &protocol.GrantKey{SubjectKey: remoteKey.Public, StreamType: "file", Reference: reference}},
	}, nil)
	host, err := capability.NewHost([]capability.Registration{{Name: "file", Version: 1, PeerStreams: map[string]capability.PeerStream{
		"file": {Serve: func(ctx context.Context, stream *mux.Stream, ref string, _ uint64, params, _ []byte) {
			if ref == reference && stream.Accept(params) == nil {
				<-ctx.Done()
			}
		}},
	}}})
	if err != nil {
		t.Fatal(err)
	}
	connection.host = host
	grantTestEnableCapabilities(t, ctx, connection, []*protocol.CapabilityDescriptor{{Name: "file", Version: 1}}, "file")

	firstCounterpart, first := grantTestMuxPair(t, ctx, remoteKey, localKey)
	defer first.Close()
	defer firstCounterpart.Close()
	secondCounterpart, second := grantTestMuxPair(t, ctx, remoteKey, localKey)
	defer second.Close()
	defer secondCounterpart.Close()

	connection.registerPeer(first, remoteKey.Public, peerRelay, false)
	connection.registerPeer(second, remoteKey.Public, peerRelay, false)

	for i, peer := range []*mux.Session{firstCounterpart, secondCounterpart} {
		want := []byte{byte(i + 1)}
		params, err := proto.Marshal(&protocol.EndToEndOpen{Reference: reference, Params: want})
		if err != nil {
			t.Fatal(err)
		}
		stream, err := peer.OpenStream(ctx, "file", params, 2)
		if err != nil {
			t.Fatalf("concurrent relay session rejected a stream: %v", err)
		}
		if ack, err := stream.WaitOpen(ctx); err != nil || !bytes.Equal(ack, want) {
			t.Fatalf("relay %d ACK = %v, %v; want %v", i, ack, err, want)
		}
	}
	if winner, route := connection.currentPeer(remoteKey.Public); winner != first || route != peerRelay {
		t.Fatal("second inbound relay changed the outbound route")
	}
}

func grantTestMuxPair(t *testing.T, ctx context.Context, clientKey, serverKey noise.DHKey) (*mux.Session, *mux.Session) {
	t.Helper()
	clientConn, serverConn := net.Pipe()
	accepted := make(chan struct {
		session *mux.Session
		err     error
	}, 1)
	go func() {
		session, err := mux.Accept(ctx, serverConn, mux.Config{
			Noise:        &mux.NoiseConfig{StaticKey: serverKey},
			Authenticate: func(context.Context, []byte, []byte) ([]byte, error) { return nil, nil },
		})
		accepted <- struct {
			session *mux.Session
			err     error
		}{session, err}
	}()
	client, err := mux.Dial(ctx, clientConn, mux.Config{Noise: &mux.NoiseConfig{StaticKey: clientKey, PeerStatic: serverKey.Public}})
	if err != nil {
		t.Fatalf("Noise Mux dial: %v", err)
	}
	select {
	case result := <-accepted:
		if result.err != nil {
			_ = client.Close()
			t.Fatalf("Noise Mux accept: %v", result.err)
		}
		return client, result.session
	case <-ctx.Done():
		_ = client.Close()
		t.Fatal(ctx.Err())
		return nil, nil
	}
}

func peerRelayOuter(t *testing.T, ctx context.Context) (*mux.Session, *mux.Session) {
	t.Helper()
	left, right := net.Pipe()
	client, studio := relayTestOuter(t, ctx, left, right)
	return client, studio
}

func copyRelayStream(ctx context.Context, left, right *mux.Stream) {
	done := make(chan struct{}, 2)
	pipe := func(dst, src *mux.Stream) {
		_, _ = io.Copy(dst, src)
		_ = dst.CloseWrite()
		done <- struct{}{}
	}
	go pipe(left, right)
	go pipe(right, left)
	select {
	case <-ctx.Done():
		_ = left.Reset(mux.Cancel)
		_ = right.Reset(mux.Cancel)
	case <-done:
		select {
		case <-done:
		case <-ctx.Done():
			_ = left.Reset(mux.Cancel)
			_ = right.Reset(mux.Cancel)
		}
	}
}
