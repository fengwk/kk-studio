package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/flynn/noise"
)

func peerDialTestKey(t *testing.T) noise.DHKey {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func TestJitterPeerDelayStaysWithinTwentyPercent(t *testing.T) {
	for _, delay := range []time.Duration{peerReconnectMinDelay, peerReconnectMaxDelay, peerP2PMinDelay, peerP2PMaxDelay} {
		for range 1000 {
			got := jitterPeerDelay(delay)
			min := time.Duration(float64(delay) * 0.8)
			max := time.Duration(float64(delay) * 1.2)
			if got < min || got > max {
				t.Fatalf("jitterPeerDelay(%s) = %s; want within [%s, %s]", delay, got, min, max)
			}
		}
	}
}

func TestPeerRetryDelayLimits(t *testing.T) {
	if peerReconnectMinDelay != 250*time.Millisecond || peerReconnectMaxDelay != 10*time.Second {
		t.Fatalf("relay retry limits = %s..%s", peerReconnectMinDelay, peerReconnectMaxDelay)
	}
	if peerP2PMinDelay != 30*time.Second || peerP2PMaxDelay != 5*time.Minute {
		t.Fatalf("P2P retry limits = %s..%s", peerP2PMinDelay, peerP2PMaxDelay)
	}
}

func TestPeerRetryDelayDoublesUntilCapped(t *testing.T) {
	for _, test := range []struct {
		initial time.Duration
		maximum time.Duration
		want    []time.Duration
	}{
		{peerReconnectMinDelay, peerReconnectMaxDelay, []time.Duration{500 * time.Millisecond, time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second, 10 * time.Second, 10 * time.Second}},
		{peerP2PMinDelay, peerP2PMaxDelay, []time.Duration{time.Minute, 2 * time.Minute, 4 * time.Minute, 5 * time.Minute, 5 * time.Minute}},
	} {
		delay := test.initial
		for i, want := range test.want {
			delay = nextPeerDelay(delay, test.maximum)
			if delay != want {
				t.Fatalf("next delay %d = %s, want %s", i, delay, want)
			}
		}
	}
}

func TestPeerSessionSharesRelayReusesAndReleasesAfterIdle(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	controlCtx, stopControl := context.WithCancel(context.Background())
	defer stopControl()

	localKey, targetKey := peerDialTestKey(t), peerDialTestKey(t)
	controlConn, relayConn := net.Pipe()
	defer relayConn.Close()
	controlMux, err := mux.Dial(ctx, controlConn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer controlMux.Close()
	studioMux, err := mux.Accept(ctx, relayConn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer studioMux.Close()

	connection := &ControlConnection{
		session: controlMux, localKey: localKey, ctx: controlCtx,
		peerDialState: peerDialState{idleTimeout: 40 * time.Millisecond},
	}
	var relayDials atomic.Int32
	accepted := make(chan struct{}, 1)
	continueHandshake := make(chan struct{})
	go func() {
		for {
			stream, acceptErr := studioMux.AcceptStream(ctx)
			if acceptErr != nil {
				return
			}
			relayDials.Add(1)
			accepted <- struct{}{}
			select {
			case <-ctx.Done():
				_ = stream.Reset(mux.Cancel)
				return
			case <-continueHandshake:
			}
			if acceptErr := stream.Accept(nil); acceptErr != nil {
				return
			}
			peer, acceptErr := mux.Accept(ctx, stream, mux.Config{
				Noise:        &mux.NoiseConfig{StaticKey: targetKey},
				Authenticate: func(context.Context, []byte, []byte) ([]byte, error) { return nil, nil },
			})
			if acceptErr != nil {
				return
			}
			go func() {
				<-peer.Done()
			}()
		}
	}()

	target := PeerTarget{
		EnvironmentID:    9007199254740993,
		DaemonInstanceID: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
		PublicKey:        base64.RawURLEncoding.EncodeToString(targetKey.Public),
	}
	acquire := func() <-chan peerAcquisition {
		result := make(chan peerAcquisition, 1)
		go func() {
			session, release, err := connection.PeerSession(ctx, target)
			result <- peerAcquisition{session, release, err}
		}()
		return result
	}
	first := acquire()
	select {
	case <-accepted:
	case <-ctx.Done():
		t.Fatal("relay OPEN was not accepted")
	}
	second := acquire()
	leaseDeadline := time.After(time.Second)
	for {
		connection.peerDialState.mu.Lock()
		entry := connection.peerDialState.peers[string(targetKey.Public)]
		shared := entry != nil && entry.leases == 2
		connection.peerDialState.mu.Unlock()
		if shared {
			break
		}
		select {
		case <-leaseDeadline:
			t.Fatal("second caller did not join the in-flight peer dial")
		case <-time.After(time.Millisecond):
		}
	}
	close(continueHandshake)
	one, two := receivePeerAcquisition(t, ctx, first), receivePeerAcquisition(t, ctx, second)
	if one.session != two.session {
		t.Fatal("concurrent acquisitions received different peer sessions")
	}
	if got := relayDials.Load(); got != 1 {
		t.Fatalf("relay dial count = %d, want 1", got)
	}
	three, releaseThree, err := connection.PeerSession(ctx, target)
	if err != nil {
		t.Fatalf("reusing peer session: %v", err)
	}
	if three != one.session {
		t.Fatal("subsequent acquisition did not reuse the session")
	}
	one.release()
	two.release()
	releaseThree()
	select {
	case <-one.session.Done():
	case <-ctx.Done():
		t.Fatal("idle session was not released with GOAWAY")
	}
	if got := relayDials.Load(); got != 1 {
		t.Fatalf("idle release created another relay dial: %d", got)
	}
}

type peerAcquisition struct {
	session *mux.Session
	release func()
	err     error
}

func receivePeerAcquisition(t *testing.T, ctx context.Context, result <-chan peerAcquisition) peerAcquisition {
	t.Helper()
	select {
	case got := <-result:
		if got.err != nil {
			t.Fatalf("acquiring peer session: %v", got.err)
		}
		return got
	case <-ctx.Done():
		t.Fatalf("peer acquisition timed out: %v", ctx.Err())
		return peerAcquisition{}
	}
}

func TestPeerSessionWaitersSeeInboundRegistrationDuringRelayDial(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	controlCtx, stopControl := context.WithCancel(context.Background())
	defer stopControl()
	localKey, targetKey := peerDialTestKey(t), peerDialTestKey(t)
	controlConn, relayConn := net.Pipe()
	defer relayConn.Close()
	controlMux, err := mux.Dial(ctx, controlConn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer controlMux.Close()
	studioMux, err := mux.Accept(ctx, relayConn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer studioMux.Close()
	connection := &ControlConnection{session: controlMux, localKey: localKey, ctx: controlCtx}
	connection.grantNow = time.Now
	if err := connection.applyGrantUpdate(&protocol.GrantUpdate{
		Sequence: 1,
		Grants:   []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: targetKey.Public}}},
	}); err != nil {
		t.Fatal(err)
	}
	accepted := make(chan struct{}, 1)
	go func() {
		stream, acceptErr := studioMux.AcceptStream(ctx)
		if acceptErr == nil {
			accepted <- struct{}{}
			<-ctx.Done()
			_ = stream.Reset(mux.Cancel)
		}
	}()
	target := PeerTarget{
		EnvironmentID:    9007199254740993,
		DaemonInstanceID: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
		PublicKey:        base64.RawURLEncoding.EncodeToString(targetKey.Public),
	}
	acquire := func() <-chan peerAcquisition {
		result := make(chan peerAcquisition, 1)
		go func() {
			session, release, err := connection.PeerSession(ctx, target)
			result <- peerAcquisition{session, release, err}
		}()
		return result
	}
	first := acquire()
	select {
	case <-accepted:
	case <-ctx.Done():
		t.Fatal("outbound relay dial did not start")
	}
	second := acquire()
	deadline := time.After(time.Second)
	for {
		connection.peerDialState.mu.Lock()
		entry := connection.peerDialState.peers[string(targetKey.Public)]
		shared := entry != nil && entry.leases == 2
		connection.peerDialState.mu.Unlock()
		if shared {
			break
		}
		select {
		case <-deadline:
			t.Fatal("second waiter did not join the in-flight dial")
		case <-time.After(time.Millisecond):
		}
	}

	inboundConn, peerConn := net.Pipe()
	go connection.acceptPeer(ctx, inboundConn, peerRelay, targetKey.Public)
	inboundPeer, err := mux.Dial(ctx, peerConn, mux.Config{
		Noise: &mux.NoiseConfig{StaticKey: targetKey, PeerStatic: localKey.Public},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer inboundPeer.Close()
	one, two := receivePeerAcquisition(t, ctx, first), receivePeerAcquisition(t, ctx, second)
	if one.session != two.session {
		t.Fatal("inbound registration did not wake waiters with the same session")
	}
	one.release()
	two.release()
}

func TestInboundPeerRegistrationSignalsBackoffWait(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), time.Second)
	defer cancel()
	local, remote := net.Pipe()
	inbound, peer := relayTestOuter(t, ctx, local, remote)
	defer inbound.Close()
	defer peer.Close()
	key := peerDialTestKey(t).Public
	changed := make(chan struct{})
	connection := &ControlConnection{ctx: ctx}
	connection.peerDialState.peers = map[string]*peerDialEntry{
		string(key): {key: key, changed: changed},
	}
	if err := connection.applyGrantUpdate(&protocol.GrantUpdate{
		Sequence: 1,
		Grants:   []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: key}}},
	}); err != nil {
		t.Fatal(err)
	}

	connection.registerPeer(inbound, key, peerRelay, false)
	// A backoff waiter holds this exact channel; do not rely on timers or polling.
	select {
	case <-changed:
		if session, _ := connection.currentPeer(key); session != inbound {
			t.Fatal("notification did not publish the inbound session")
		}
	default:
		t.Fatal("inbound registration did not notify the backoff waiter")
	}
}

func TestIsTargetChangedRequiresRefusedStreamReason(t *testing.T) {
	if !isTargetChanged(&mux.Error{Code: mux.RefusedStream, Reason: "TARGET_CHANGED"}) {
		t.Fatal("TARGET_CHANGED refusal was not recognized")
	}
	if isTargetChanged(&mux.Error{Code: mux.RefusedStream, Reason: "other"}) || isTargetChanged(&mux.Error{Code: mux.Unavailable, Reason: "TARGET_CHANGED"}) {
		t.Fatal("non-target-change error was treated as terminal target change")
	}
}

func TestPeerTargetKeyRequiresCanonicalPublicKey(t *testing.T) {
	keyBytes := make([]byte, 32)
	for i := range keyBytes {
		keyBytes[i] = byte(i)
	}
	target := PeerTarget{PublicKey: base64.RawURLEncoding.EncodeToString(keyBytes)}
	key, err := target.key()
	if err != nil {
		t.Fatalf("valid target key rejected: %v", err)
	}
	if string(key) != string(keyBytes) {
		t.Fatal("decoded target key differs from public key")
	}

	for _, invalid := range []string{"", base64.RawURLEncoding.EncodeToString(keyBytes[:31]), target.PublicKey + "="} {
		target.PublicKey = invalid
		if _, err := target.key(); err == nil {
			t.Fatalf("invalid public key %q accepted", invalid)
		}
	}
}
