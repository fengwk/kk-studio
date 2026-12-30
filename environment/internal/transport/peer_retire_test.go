package transport

import (
	"context"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// Longer than any drain or handshake limit, but shorter than a grant lifetime.
const busyPeriod = 5 * time.Minute

func TestReplacedRouteKeepsServingItsStreams(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		pair.peer.P2P = &PeerNetwork{}
		relay, release, err := pair.initiator.PeerSession(t.Context(), pair.peer)
		if err != nil {
			t.Fatal(err)
		}
		defer release()
		running := pair.open(t, relay)

		direct, directTarget := grantTestMuxPair(t, t.Context(), pair.initiator.localKey, pair.target.localKey)
		pair.target.registerPeer(directTarget, pair.initiator.localKey.Public, peerP2P, false)
		pair.initiator.registerPeer(direct, pair.target.localKey.Public, peerP2P, true)
		time.Sleep(busyPeriod)

		requireEcho(t, running, "still running")
		if current, route := pair.initiator.currentPeer(pair.target.localKey.Public); current != direct || route != peerP2P {
			t.Fatalf("current peer = (%p, %q), want the direct session", current, route)
		}
		requireEnd(t, running)
		<-relay.Done()
		if err := relay.Err(); !errors.Is(err, io.EOF) {
			t.Fatalf("replaced relay ended with %v, want a completed drain", err)
		}
	})
}

// The target evicts an idle peer on its own timer; the initiator may still be busy on it.
func TestSessionRetiredByPeerIsReplacedWhileStreamsRun(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		ctx, cancel := context.WithTimeout(t.Context(), 2*busyPeriod)
		defer cancel()
		first, releaseFirst, err := pair.initiator.PeerSession(ctx, pair.peer)
		if err != nil {
			t.Fatal(err)
		}
		defer releaseFirst()
		running := pair.open(t, first)

		pair.target.releasePeer(pair.initiator.localKey.Public)
		synctest.Wait()

		second, releaseSecond, err := pair.initiator.PeerSession(ctx, pair.peer)
		if err != nil {
			t.Fatal(err)
		}
		defer releaseSecond()
		if second == first {
			t.Fatal("acquired the session its peer had already retired")
		}
		requireEnd(t, pair.open(t, second))
		time.Sleep(busyPeriod)
		requireEcho(t, running, "still running")
		requireEnd(t, running)
	})
}

// A peer that left its direct route, for example after relay-only was enabled, must be able to
// come back through the relay before its direct streams have finished.
func TestRelayIsAcceptedWhileRetiredDirectRouteDrains(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		subject := pair.initiator.localKey
		direct, directTarget := grantTestMuxPair(t, t.Context(), subject, pair.target.localKey)
		pair.target.registerPeer(directTarget, subject.Public, peerP2P, false)
		running := pair.open(t, direct)
		if err := direct.Retire(); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()

		peerConn, daemonConn := net.Pipe()
		go pair.target.acceptPeer(t.Context(), daemonConn, peerRelay, nil)
		relay, err := mux.Dial(t.Context(), peerConn, mux.Config{
			Noise: &mux.NoiseConfig{StaticKey: subject, PeerStatic: pair.target.localKey.Public},
		})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = relay.Close() })
		requireEnd(t, pair.open(t, relay))
		if _, route := pair.target.currentPeer(subject.Public); route != peerRelay {
			t.Fatalf("current route = %q, want %q", route, peerRelay)
		}
		requireEcho(t, running, "still running")
		requireEnd(t, running)
	})
}

// retirePair is two Daemons that reach each other through any number of relay streams.
type retirePair struct {
	initiator, target *ControlConnection
	peer              PeerTarget
	reference         string
}

func newRetirePair(t *testing.T) retirePair {
	t.Helper()
	ctx := t.Context()
	initiatorSession, initiatorStudio := peerRelayOuter(t, ctx)
	targetSession, targetStudio := peerRelayOuter(t, ctx)
	ready := make(chan struct{})
	close(ready)
	pair := retirePair{
		initiator: &ControlConnection{session: initiatorSession, localKey: grantTestKey(t), ctx: ctx},
		target:    &ControlConnection{session: targetSession, localKey: grantTestKey(t), ctx: ctx, ready: ready},
		reference: decimalReference(nextNumericTestID()),
	}
	pair.peer = PeerTarget{
		EnvironmentID: 9007199254740993, DaemonInstanceID: uuid.New(),
		PublicKey: base64.RawURLEncoding.EncodeToString(pair.target.localKey.Public),
	}
	var err error
	pair.target.host, err = capability.NewHost([]capability.Registration{{
		Name: "exec", Version: 1, PeerStreams: map[string]capability.PeerStream{"exec": {
			Serve: func(_ context.Context, stream *mux.Stream, _ string, _ uint64, _, _ []byte) {
				if stream.Accept(nil) == nil {
					_, _ = io.Copy(stream, stream)
					_ = stream.CloseWrite()
				}
			},
		}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	subject := pair.initiator.localKey.Public
	connectionGrantUpdate(t, pair.target, 1, []*protocol.Grant{
		{Key: &protocol.GrantKey{SubjectKey: subject}},
		{Key: &protocol.GrantKey{SubjectKey: subject, StreamType: "exec", Reference: pair.reference}},
	}, nil)
	grantTestEnableCapabilities(t, ctx, pair.target, []*protocol.CapabilityDescriptor{{Name: "exec", Version: 1}}, "exec")

	go pair.target.acceptPeerStreams()
	go func() {
		for {
			source, err := initiatorStudio.AcceptStream(ctx)
			if err != nil {
				return
			}
			relayed, err := targetStudio.OpenStream(ctx, "relay", nil, relayPriority)
			if err != nil {
				return
			}
			if _, err := relayed.WaitOpen(ctx); err != nil || source.Accept(nil) != nil {
				return
			}
			go copyRelayStream(ctx, source, relayed)
		}
	}()
	t.Cleanup(func() {
		pair.initiator.closePeerDials()
		pair.initiator.closePeers()
		pair.target.closePeers()
		for _, session := range []*mux.Session{initiatorSession, initiatorStudio, targetSession, targetStudio} {
			_ = session.Close()
		}
	})
	return pair
}

// open starts an echo stream that runs until the caller closes its write side.
func (p retirePair) open(t *testing.T, session *mux.Session) *mux.Stream {
	t.Helper()
	stream, err := grantTestOpen(t, session, "exec", p.reference, 0, nil)
	if err != nil {
		t.Fatalf("open stream: %v", err)
	}
	return stream
}

func requireEcho(t *testing.T, stream *mux.Stream, text string) {
	t.Helper()
	if _, err := io.WriteString(stream, text); err != nil {
		t.Fatalf("write running stream: %v", err)
	}
	got := make([]byte, len(text))
	if _, err := io.ReadFull(stream, got); err != nil || string(got) != text {
		t.Fatalf("read running stream = %q, %v", got, err)
	}
}

func requireEnd(t *testing.T, stream *mux.Stream) {
	t.Helper()
	if err := stream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if rest, err := io.ReadAll(stream); err != nil || len(rest) != 0 {
		t.Fatalf("finish stream = %q, %v", rest, err)
	}
}
