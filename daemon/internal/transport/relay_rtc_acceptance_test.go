package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/flynn/noise"
)

func TestPeerSessionUpgradesRelayedConnectionToP2PThroughControl(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	environmentID := "123e4567-e89b-42d3-a456-426614174000"
	instanceID := "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	initiatorKey, responderKey := p2pTestKey(t), p2pTestKey(t)

	initiatorOuter, studioInitiator := p2pTestMuxPair(t, ctx)
	defer initiatorOuter.Close()
	defer studioInitiator.Close()
	responderOuter, studioResponder := p2pTestMuxPair(t, ctx)
	defer responderOuter.Close()
	defer studioResponder.Close()

	initiatorControl, studioInitiatorControl := p2pTestControlPair(t, ctx, initiatorOuter, studioInitiator)
	responderControl, studioResponderControl := p2pTestControlPair(t, ctx, responderOuter, studioResponder)
	initiator := &ControlConnection{
		session: initiatorOuter, control: initiatorControl, localKey: initiatorKey,
		environmentID: environmentID, ctx: ctx, cancel: func() {}, done: make(chan struct{}),
	}
	responder := &ControlConnection{
		session: responderOuter, control: responderControl, localKey: responderKey,
		environmentID: environmentID, instanceID: instanceID, ctx: ctx, cancel: func() {}, done: make(chan struct{}), ready: make(chan struct{}),
	}
	close(responder.ready)
	defer func() {
		_ = initiator.Close()
		if err := waitP2PTestCarriers(&initiator.p2pState); err != nil {
			t.Errorf("initiator P2P carriers did not shut down: %v", err)
		}
	}()
	defer func() {
		_ = responder.Close()
		if err := waitP2PTestCarriers(&responder.p2pState); err != nil {
			t.Errorf("responder P2P carriers did not shut down: %v", err)
		}
	}()
	connectionGrantUpdate(t, responder, 1, []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: initiatorKey.Public}}}, nil)
	go responder.acceptPeerStreams()
	go func() { _, _ = initiator.ReceiveManagement(ctx) }()
	go func() { _, _ = responder.ReceiveManagement(ctx) }()

	// The in-test Studio relays the initiator's outer Mux stream to the target
	// Daemon's outer Mux session, exactly as the control-plane relay does.
	go func() {
		for {
			source, err := studioInitiator.AcceptStream(ctx)
			if err != nil {
				return
			}
			if source.Type() != "relay" || source.Accept(nil) != nil {
				_ = source.Reset(mux.RefusedStream)
				continue
			}
			target, err := studioResponder.OpenStream(ctx, "relay", nil, relayPriority)
			if err != nil {
				_ = source.Reset(mux.Cancel)
				return
			}
			if _, err := target.WaitOpen(ctx); err != nil {
				_ = source.Reset(mux.Cancel)
				return
			}
			go p2pBridgeStreams(source, target)
		}
	}()

	// These management-lane pumps model Studio's P2P_SIGNAL routing. The
	// offer is augmented with the source key and target network before delivery
	// to the answerer; its answer is routed back to the waiting offerer.
	signalErrors := make(chan error, 2)
	go p2pRelayControlSignals(ctx, studioInitiatorControl, studioResponderControl, initiatorKey.Public, environmentID, signalErrors)
	go p2pRelayControlSignals(ctx, studioResponderControl, studioInitiatorControl, initiatorKey.Public, environmentID, signalErrors)

	target := PeerTarget{
		EnvironmentID: environmentID, DaemonInstanceID: instanceID,
		PublicKey: base64.RawURLEncoding.EncodeToString(responderKey.Public), P2P: &PeerNetwork{},
	}
	relay, release, err := initiator.PeerSession(ctx, target)
	if err != nil {
		t.Fatalf("initial relay connection: %v", err)
	}
	defer release()

	deadline := time.NewTicker(20 * time.Millisecond)
	defer deadline.Stop()
	for {
		current, route := initiator.currentPeer(responderKey.Public)
		if route == peerP2P && current != relay {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("peer route did not upgrade to P2P; current route=%q", route)
		case err := <-signalErrors:
			t.Fatal(err)
		case <-deadline.C:
		}
	}
	select {
	case <-relay.Done():
	case <-ctx.Done():
		t.Fatal("relay session did not receive GOAWAY after P2P upgrade")
	}
}

func waitP2PTestCarriers(state *p2pState) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for {
		state.mu.Lock()
		carriers := make([]<-chan struct{}, 0, len(state.carriers))
		for done := range state.carriers {
			carriers = append(carriers, done)
		}
		state.mu.Unlock()
		if len(carriers) == 0 {
			return nil
		}
		for _, done := range carriers {
			select {
			case <-done:
			case <-ctx.Done():
				return ctx.Err()
			}
		}
	}
}

func p2pTestKey(t *testing.T) noise.DHKey {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func p2pTestMuxPair(t *testing.T, ctx context.Context) (*mux.Session, *mux.Session) {
	t.Helper()
	left, right := net.Pipe()
	return relayTestOuter(t, ctx, left, right)
}

func p2pTestControlPair(t *testing.T, ctx context.Context, daemon, studio *mux.Session) (*mux.Stream, *mux.Stream) {
	t.Helper()
	type result struct {
		stream *mux.Stream
		err    error
	}
	accepted := make(chan result, 1)
	go func() {
		stream, err := studio.AcceptStream(ctx)
		if err == nil {
			err = stream.Accept(nil)
		}
		accepted <- result{stream, err}
	}()
	client, err := daemon.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	server := <-accepted
	if server.err != nil {
		t.Fatal(server.err)
	}
	if _, err := client.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	return client, server.stream
}

func p2pBridgeStreams(left, right *mux.Stream) {
	finished := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(right, left)
		_ = right.CloseWrite()
		finished <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(left, right)
		_ = left.CloseWrite()
		finished <- struct{}{}
	}()
	<-finished
	_ = left.Reset(mux.Cancel)
	_ = right.Reset(mux.Cancel)
}

// Keep the real ICE handshake, but do not depend on what non-loopback interfaces
// the test runner exposes or allows to exchange UDP traffic.
func onlyLoopbackICECandidates(sdp string) (string, error) {
	lines := strings.Split(sdp, "\r\n")
	retained := lines[:0]
	found := false
	for _, line := range lines {
		if strings.HasPrefix(line, "a=candidate:") {
			fields := strings.Fields(line)
			if len(fields) < 8 || fields[7] != "host" || !net.ParseIP(fields[4]).IsLoopback() {
				continue
			}
			found = true
		}
		retained = append(retained, line)
	}
	if !found {
		return "", errors.New("Pion SDP did not advertise a loopback host candidate")
	}
	return strings.Join(retained, "\r\n"), nil
}

func p2pRelayControlSignals(ctx context.Context, source, target *mux.Stream, peerKey []byte, environmentID string, signalErrors chan<- error) {
	for {
		frame, err := protocol.ReadFrame(source)
		if err != nil {
			return
		}
		envelope, err := protocol.UnmarshalEnvelope(frame)
		if err != nil || envelope.GetMessageType() != protocol.MessageType_P2P_SIGNAL {
			return
		}
		signal := envelope.GetP2PSignal()
		switch description := signal.GetDescription().(type) {
		case *protocol.P2PSignal_Offer:
			sdp, err := onlyLoopbackICECandidates(description.Offer)
			if err != nil {
				signalErrors <- err
				return
			}
			signal = &protocol.P2PSignal{
				SignalId: signal.GetSignalId(), PeerKey: append([]byte(nil), peerKey...),
				Network: &protocol.P2PNetwork{}, Description: &protocol.P2PSignal_Offer{Offer: sdp},
			}
		case *protocol.P2PSignal_Answer:
			sdp, err := onlyLoopbackICECandidates(description.Answer)
			if err != nil {
				signalErrors <- err
				return
			}
			description.Answer = sdp
		case *protocol.P2PSignal_Failure:
			signalErrors <- errors.New(description.Failure)
			return
		}
		out, err := protocol.MarshalEnvelope(&protocol.Envelope{
			EnvironmentId: &environmentID, MessageType: protocol.MessageType_P2P_SIGNAL,
			Payload: &protocol.Envelope_P2PSignal{P2PSignal: signal},
		})
		if err != nil || protocol.WriteFrame(target, out) != nil {
			return
		}
		select {
		case <-ctx.Done():
			return
		default:
		}
	}
}
