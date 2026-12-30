package transport

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"github.com/pion/ice/v4"
)

const p2pSetupTimeout = 30 * time.Second

// PeerNetwork describes the P2P connectivity settings advertised for a peer.
type PeerNetwork struct {
	StunUrls      []string
	DaemonUDPPort uint32
}

// PeerTarget identifies one pinned Daemon instance.
type PeerTarget struct {
	EnvironmentID    int64 `json:"environmentId,string"`
	DaemonInstanceID string
	PublicKey        string
	P2P              *PeerNetwork
}

func (target *PeerTarget) UnmarshalJSON(data []byte) error {
	type fields PeerTarget
	var wire struct {
		fields
		EnvironmentID string `json:"environmentId"`
	}
	if err := json.Unmarshal(data, &wire); err != nil {
		return err
	}
	number, err := id.Parse(wire.EnvironmentID)
	if err != nil {
		return errors.New("invalid peer target environment ID")
	}
	*target = PeerTarget(wire.fields)
	target.EnvironmentID = number
	return nil
}

func (target PeerTarget) key() ([]byte, error) {
	key, err := base64.RawURLEncoding.Strict().DecodeString(target.PublicKey)
	if err != nil || len(key) != 32 || base64.RawURLEncoding.EncodeToString(key) != target.PublicKey {
		return nil, errors.New("invalid P2P target public key")
	}
	return key, nil
}

// p2pState is embedded by ControlConnection. It owns signaling waiters and all
// resources used by P2P sessions for this control connection.
type p2pState struct {
	mu       sync.Mutex
	answers  map[string]chan *protocol.P2PSignal
	offers   map[string]struct{}
	closed   bool
	udpMuxes map[uint32]ice.UDPMux
	carriers map[<-chan struct{}]struct{}
}

func (s *p2pState) trackCarrier(carrier *webRTCCarrier) {
	done := (<-chan struct{})(carrier.closed)
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		_ = carrier.Close()
		return
	}
	if s.carriers == nil {
		s.carriers = make(map[<-chan struct{}]struct{})
	}
	s.carriers[done] = struct{}{}
	s.mu.Unlock()
	go func() {
		<-done
		s.mu.Lock()
		delete(s.carriers, done)
		s.mu.Unlock()
	}()
}

func (s *p2pState) answerWaiter(id string) (chan *protocol.P2PSignal, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	waiter, ok := s.answers[id]
	if ok {
		delete(s.answers, id)
	}
	return waiter, ok
}

func (c *ControlConnection) handleP2PSignal(signal *protocol.P2PSignal) {
	if signal == nil || protocol.ValidateEnvelope(&protocol.Envelope{
		EnvironmentId: &c.environmentID, MessageType: protocol.MessageType_P2P_SIGNAL,
		Payload: &protocol.Envelope_P2PSignal{P2PSignal: signal},
	}) != nil {
		return
	}
	switch signal.GetDescription().(type) {
	case *protocol.P2PSignal_Answer, *protocol.P2PSignal_Failure:
		if signal.EnvironmentId != nil || signal.GetDaemonInstanceId() != "" ||
			len(signal.GetPeerKey()) != 0 || signal.GetNetwork() != nil {
			return
		}
		if waiter, ok := c.p2pState.answerWaiter(signal.GetSignalId()); ok {
			select {
			case waiter <- signal:
			default:
			}
		}
	case *protocol.P2PSignal_Offer:
		c.answerP2POffer(signal)
	}
}

func (c *ControlConnection) answerP2POffer(signal *protocol.P2PSignal) {
	if signal.EnvironmentId != nil || signal.GetDaemonInstanceId() != "" {
		return
	}
	peerKey := append([]byte(nil), signal.GetPeerKey()...)
	if len(peerKey) != 32 || signal.GetNetwork() == nil || !c.hasConnectionGrant(peerKey) {
		return
	}
	state := &c.p2pState
	state.mu.Lock()
	if state.closed {
		state.mu.Unlock()
		return
	}
	if state.offers == nil {
		state.offers = make(map[string]struct{})
	}
	if _, exists := state.offers[signal.GetSignalId()]; exists {
		state.mu.Unlock()
		return
	}
	state.offers[signal.GetSignalId()] = struct{}{}
	state.mu.Unlock()
	go func() {
		defer func() {
			state.mu.Lock()
			delete(state.offers, signal.GetSignalId())
			state.mu.Unlock()
		}()
		ctx, cancel := context.WithTimeout(c.ctx, p2pSetupTimeout)
		defer cancel()
		network := signal.GetNetwork()
		var udpMux ice.UDPMux
		var err error
		if network.GetDaemonUdpPort() != 0 {
			udpMux, err = c.reserveP2PPort(network.GetDaemonUdpPort())
			if err != nil {
				_ = c.sendP2PSignal(ctx, &protocol.P2PSignal{SignalId: signal.GetSignalId(), Description: &protocol.P2PSignal_Failure{Failure: "P2P setup failed"}})
				return
			}
		}
		carrier, err := answerWebRTCWithUDPMux(ctx, network.GetStunUrls(), signal.GetOffer(), func(answer string) error {
			return c.sendP2PSignal(ctx, &protocol.P2PSignal{SignalId: signal.GetSignalId(), Description: &protocol.P2PSignal_Answer{Answer: answer}})
		}, udpMux)
		if err != nil {
			_ = c.sendP2PSignal(ctx, &protocol.P2PSignal{SignalId: signal.GetSignalId(), Description: &protocol.P2PSignal_Failure{Failure: "P2P setup failed"}})
			return
		}
		c.p2pState.trackCarrier(carrier)
		c.acceptPeer(c.ctx, carrierNetConn{carrier}, peerP2P, peerKey)
	}()
}

func (c *ControlConnection) sendP2PSignal(ctx context.Context, signal *protocol.P2PSignal) error {
	return c.SendManagement(ctx, &protocol.Envelope{
		EnvironmentId: &c.environmentID,
		MessageType:   protocol.MessageType_P2P_SIGNAL,
		Payload:       &protocol.Envelope_P2PSignal{P2PSignal: signal},
	})
}

func (c *ControlConnection) dialP2P(ctx context.Context, target PeerTarget) (*mux.Session, error) {
	peerKey, err := target.key()
	if err != nil {
		return nil, err
	}
	if target.P2P == nil || target.EnvironmentID <= 0 || !uuid.Canonical(target.DaemonInstanceID) {
		return nil, errors.New("invalid P2P target")
	}
	network := &protocol.P2PNetwork{StunUrls: target.P2P.StunUrls, DaemonUdpPort: target.P2P.DaemonUDPPort}
	if protocol.ValidateEnvelope(&protocol.Envelope{
		EnvironmentId: &c.environmentID, MessageType: protocol.MessageType_P2P_SIGNAL,
		Payload: &protocol.Envelope_P2PSignal{P2PSignal: &protocol.P2PSignal{
			SignalId: uuid.New(), EnvironmentId: &target.EnvironmentID, DaemonInstanceId: target.DaemonInstanceID,
			Description: &protocol.P2PSignal_Offer{Offer: "offer"}, Network: network,
		}},
	}) != nil {
		return nil, errors.New("invalid P2P target network")
	}
	signalID := uuid.New()
	waiter := make(chan *protocol.P2PSignal, 1)
	state := &c.p2pState
	state.mu.Lock()
	if state.closed {
		state.mu.Unlock()
		return nil, net.ErrClosed
	}
	if state.answers == nil {
		state.answers = make(map[string]chan *protocol.P2PSignal)
	}
	state.answers[signalID] = waiter
	state.mu.Unlock()
	defer func() {
		state.mu.Lock()
		delete(state.answers, signalID)
		state.mu.Unlock()
	}()
	ctx, cancel := context.WithTimeout(ctx, p2pSetupTimeout)
	defer cancel()
	stopOnClose := context.AfterFunc(c.ctx, cancel)
	defer stopOnClose()
	var udpMux ice.UDPMux
	if target.P2P.DaemonUDPPort != 0 {
		udpMux, err = c.reserveP2PPort(target.P2P.DaemonUDPPort)
		if err != nil {
			return nil, err
		}
	}
	carrier, err := offerWebRTCWithUDPMux(ctx, target.P2P.StunUrls, func(ctx context.Context, offer string) (string, error) {
		if err := c.sendP2PSignal(ctx, &protocol.P2PSignal{
			SignalId: signalID, EnvironmentId: &target.EnvironmentID,
			DaemonInstanceId: target.DaemonInstanceID,
			Description:      &protocol.P2PSignal_Offer{Offer: offer},
		}); err != nil {
			return "", err
		}
		select {
		case <-ctx.Done():
			return "", ctx.Err()
		case <-c.done:
			return "", net.ErrClosed
		case response, ok := <-waiter:
			if !ok {
				return "", net.ErrClosed
			}
			if response.GetFailure() != "" {
				return "", fmt.Errorf("P2P offer rejected: %s", response.GetFailure())
			}
			if response.GetAnswer() == "" {
				return "", errors.New("invalid P2P answer")
			}
			return response.GetAnswer(), nil
		}
	}, udpMux)
	if err != nil {
		return nil, err
	}
	c.p2pState.trackCarrier(carrier)
	return mux.Dial(ctx, carrierNetConn{carrier}, mux.Config{
		Noise:         &mux.NoiseConfig{StaticKey: c.localKey, PeerStatic: peerKey},
		MaxRecordSize: carrier.maxMessageSize,
	})
}

func (c *ControlConnection) reserveP2PPort(port uint32) (ice.UDPMux, error) {
	state := &c.p2pState
	state.mu.Lock()
	defer state.mu.Unlock()
	if state.closed {
		return nil, net.ErrClosed
	}
	if state.udpMuxes == nil {
		state.udpMuxes = make(map[uint32]ice.UDPMux)
	}
	if existing := state.udpMuxes[port]; existing != nil {
		return existing, nil
	}
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4zero, Port: int(port)})
	if err != nil {
		return nil, err
	}
	udpMux := ice.NewUDPMuxDefault(ice.UDPMuxParams{UDPConn: conn})
	state.udpMuxes[port] = udpMux
	return udpMux, nil
}

func (c *ControlConnection) closeP2P() {
	state := &c.p2pState
	state.mu.Lock()
	if state.closed {
		state.mu.Unlock()
		return
	}
	state.closed = true
	for _, waiter := range state.answers {
		close(waiter)
	}
	state.answers = nil
	for _, udpMux := range state.udpMuxes {
		_ = udpMux.Close()
	}
	state.mu.Unlock()
}

// net.Conn adapter keeps the transport API compatible with base peer admission.
type carrierNetConn struct{ *webRTCCarrier }

func (carrierNetConn) LocalAddr() net.Addr  { return p2pAddr("local") }
func (carrierNetConn) RemoteAddr() net.Addr { return p2pAddr("remote") }
func (carrierNetConn) SetDeadline(time.Time) error {
	return errors.New("WebRTC carrier does not support deadlines")
}
func (carrierNetConn) SetReadDeadline(time.Time) error {
	return errors.New("WebRTC carrier does not support deadlines")
}
func (carrierNetConn) SetWriteDeadline(time.Time) error {
	return errors.New("WebRTC carrier does not support deadlines")
}

type p2pAddr string

func (a p2pAddr) Network() string { return "webrtc" }
func (a p2pAddr) String() string  { return string(a) }
