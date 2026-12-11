package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/localagent"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

// DialConfig contains the applied snapshot and the bound card credentials for one session.
type DialConfig struct {
	Applied                config.DaemonConfig
	Origin                 string
	InstanceID             string
	Token, StudioPublicKey string
	Observer               runtimeapi.ControlObserver
	Resolver               ViewResolver
	Temp                   *temp.Manager
	LocalTurns             *localagent.Service
	Exec                   *ExecTarget
	Capabilities           []*protocol.CapabilityDescriptor
	PeerHandlers           func(*ControlConnection) map[string]PeerStreamHandler
	PeerAdmissions         map[string]func(reference string, scope []byte) bool
}

// Dial establishes a pinned Noise IK session, registers it and opens the sole control stream.
func Dial(ctx context.Context, c DialConfig) (*ControlConnection, error) {
	catalog, err := newCapabilityCatalog(c.Capabilities)
	if err != nil {
		return nil, err
	}
	wsURL, err := daemonWebSocketURL(c.Origin, c.Applied.EnvironmentID)
	if err != nil {
		return nil, err
	}
	peerKey, err := base64.StdEncoding.Strict().DecodeString(c.StudioPublicKey)
	if err != nil || len(peerKey) != 32 || base64.StdEncoding.EncodeToString(peerKey) != c.StudioPublicKey {
		return nil, errors.New("invalid pinned Studio key")
	}
	proxyText := ""
	if c.Applied.ProxyURL != nil {
		proxyText = *c.Applied.ProxyURL
	}
	policy, err := NewProxyPolicy(proxyText)
	if err != nil {
		return nil, err
	}
	client := policy.HTTPClient()
	ws, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{
		CompressionMode: websocket.CompressionDisabled,
		HTTPClient:      client,
	})
	if err != nil {
		client.CloseIdleConnections()
		return nil, fmt.Errorf("daemon WebSocket dial failed: %w", err)
	}
	register, err := registrationPayload(c.Applied.EnvironmentID, c.InstanceID, c.Token)
	if err != nil {
		_ = ws.CloseNow()
		client.CloseIdleConnections()
		return nil, errors.New("cannot encode daemon registration")
	}
	localKey, err := processNoiseKey()
	if err != nil {
		_ = ws.CloseNow()
		client.CloseIdleConnections()
		return nil, fmt.Errorf("cannot initialize daemon Noise key: %w", err)
	}
	session, err := mux.Dial(ctx, mux.WebSocket(ws), mux.Config{
		Noise: &mux.NoiseConfig{StaticKey: localKey, PeerStatic: peerKey}, AuthPayload: register,
	})
	if err != nil {
		client.CloseIdleConnections()
		var problem *mux.Error
		if errors.As(err, &problem) && problem.Code == mux.Unauthorized {
			return nil, runtimeapi.ErrRegistrationRejected
		}
		return nil, fmt.Errorf("daemon Noise registration failed: %w", err)
	}
	generation, err := parseRegistrationAck(session.AuthAck())
	if err != nil {
		_ = session.Close()
		client.CloseIdleConnections()
		return nil, err
	}
	controlCtx, cancelControl := context.WithTimeout(ctx, controlStreamTimeout)
	defer cancelControl()
	control, err := session.OpenStream(controlCtx, "control", nil, 0)
	if err == nil {
		var params []byte
		params, err = control.WaitOpen(controlCtx)
		if err == nil && len(params) != 0 {
			err = errors.New("control OPEN_ACK parameters must be empty")
		}
	}
	if err != nil {
		_ = session.Close()
		client.CloseIdleConnections()
		return nil, fmt.Errorf("cannot open daemon control stream: %w", err)
	}
	connectionCtx, cancel := context.WithCancel(context.Background())
	connection := &ControlConnection{
		session: session, control: control, client: client, observer: c.Observer,
		resolver: c.Resolver, ready: make(chan struct{}), negotiated: make(chan struct{}), done: make(chan struct{}),
		environmentID: c.Applied.EnvironmentID, instanceID: c.InstanceID,
		generation: generation, localKey: localKey,
		localTurns: c.LocalTurns, localTurnCalls: make(chan struct{}, 16), exec: c.Exec,
		ctx: connectionCtx, cancel: cancel, temporary: c.Temp,
		catalog: catalog, business: make(chan *protocol.Envelope), peerAdmissions: c.PeerAdmissions,
	}
	if c.PeerHandlers != nil {
		connection.peerHandlers = c.PeerHandlers(connection)
	}
	go connection.acceptPeerStreams()
	go connection.watchSession()
	go connection.watchGrantExpiry()
	return connection, nil
}

func parseRegistrationAck(payload []byte) (string, error) {
	var ack protocol.RegisterAck
	if err := proto.Unmarshal(payload, &ack); err != nil || !uuid.Canonical(ack.GetRouteGeneration()) {
		return "", errors.New("invalid registration acknowledgement")
	}
	return ack.GetRouteGeneration(), nil
}

func registrationPayload(environmentID, instanceID, token string) ([]byte, error) {
	return proto.Marshal(&protocol.Register{
		EnvironmentId: environmentID, DaemonInstanceId: instanceID, Token: token,
		ProtocolVersion: protocol.ControlProtocolVersion,
	})
}

func daemonWebSocketURL(studioURL, environmentID string) (string, error) {
	studio, err := url.Parse(studioURL)
	if err != nil || studio.Host == "" || studio.Opaque != "" {
		return "", errors.New("invalid Studio URL")
	}
	if !uuid.Canonical(environmentID) {
		return "", errors.New("environment ID must be a canonical UUID")
	}
	scheme := "ws"
	switch strings.ToLower(studio.Scheme) {
	case "https":
		scheme = "wss"
	case "http":
	default:
		return "", errors.New("invalid Studio URL")
	}
	return scheme + "://" + studio.Host + "/ws/daemon?environmentId=" + url.QueryEscape(environmentID), nil
}

var processKey struct {
	once sync.Once
	key  noise.DHKey
	err  error
}

func processNoiseKey() (noise.DHKey, error) {
	processKey.once.Do(func() { processKey.key, processKey.err = noise.DH25519.GenerateKeypair(rand.Reader) })
	return processKey.key, processKey.err
}

const controlStreamTimeout = 10 * time.Second

var _ runtimeapi.Connection = (*ControlConnection)(nil)

type ControlConnection struct {
	grantState
	peerDialState
	p2pState
	session         *mux.Session
	control         *mux.Stream
	client          *http.Client
	observer        runtimeapi.ControlObserver
	resolver        ViewResolver
	ready           chan struct{}
	negotiated      chan struct{}
	done            chan struct{}
	ctx             context.Context
	cancel          context.CancelFunc
	controlWrite    sync.Mutex
	capWrite        sync.Mutex
	controlRead     sync.Once
	controlEvents   chan controlEvent
	business        chan *protocol.Envelope
	catalog         *protocol.CapabilityCatalog
	capAttempted    bool // owned by acceptPeerStreams
	selectionMu     sync.RWMutex
	selected        *capabilitySession
	ideLeaseMu      sync.RWMutex
	ideLeaseHandler func(view string, epoch uint64)
	closeOnce       sync.Once
	environmentID   string
	instanceID      string
	generation      string
	localKey        noise.DHKey
	localTurns      *localagent.Service
	localTurnCalls  chan struct{}
	exec            *ExecTarget
	temporary       *temp.Manager
	peerHandlers    map[string]PeerStreamHandler
	peerAdmissions  map[string]func(reference string, scope []byte) bool
	publications    sync.Map // request ID -> chan string, scoped to this control connection
}

func cancelMuxStreamOnContext(ctx context.Context, stream *mux.Stream) func() {
	finished := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(finished)
		_ = stream.Reset(mux.Cancel)
	})
	return func() {
		if !stop() {
			<-finished
		}
	}
}

type controlEvent struct {
	envelope *protocol.Envelope
	err      error
}

func (c *ControlConnection) Negotiated() <-chan struct{} { return c.negotiated }

// SetIDELeaseHandler installs the runtime callback for applied ide-data grants.
func (c *ControlConnection) SetIDELeaseHandler(handler func(view string, epoch uint64)) {
	c.ideLeaseMu.Lock()
	c.ideLeaseHandler = handler
	c.ideLeaseMu.Unlock()
}

// applyIDELeaseGrant forwards an already-applied ide-data grant to the IDE lease owner.
func (c *ControlConnection) applyIDELeaseGrant(view string, epoch uint64) {
	c.ideLeaseMu.RLock()
	handler := c.ideLeaseHandler
	c.ideLeaseMu.RUnlock()
	if handler != nil {
		handler(view, epoch)
	}
}

// ReceiveManagement receives only management-lane envelopes.
func (c *ControlConnection) ReceiveManagement(ctx context.Context) (*protocol.Envelope, error) {
	c.controlRead.Do(func() {
		c.controlEvents = make(chan controlEvent)
		go c.readControl(ctx)
	})
	select {
	case <-ctx.Done():
		_ = c.control.Reset(mux.Cancel)
		return nil, ctx.Err()
	case event, ok := <-c.controlEvents:
		if !ok {
			return nil, io.EOF
		}
		return event.envelope, event.err
	}
}

// ReceiveBusiness receives only business-lane envelopes.
func (c *ControlConnection) ReceiveBusiness(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-c.done:
		return nil, io.EOF
	case envelope := <-c.business:
		return envelope, nil
	}
}

func (c *ControlConnection) readControl(ctx context.Context) {
	defer close(c.controlEvents)
	stop := cancelMuxStreamOnContext(ctx, c.control)
	defer stop()
	for {
		envelope, err := c.receiveEnvelope(ctx)
		if err == nil && !isControlMessage(envelope.GetMessageType()) {
			if envelope.GetEnvironmentId() == c.environmentID && envelope.GetInvocationId() != "" {
				response := &protocol.Envelope{MessageType: protocol.MessageType_ERROR, EnvironmentId: &c.environmentID,
					InvocationId: envelope.InvocationId, Payload: &protocol.Envelope_Error{Error: &protocol.Error{Message: proto.String("business envelope sent on management lane")}}}
				if sendErr := c.SendManagement(ctx, response); sendErr != nil {
					err = sendErr
				} else {
					continue
				}
			} else {
				_ = c.control.Reset(mux.ProtocolError)
				err = errors.New("uncorrelated business envelope on management lane")
			}
		}
		if err == nil {
			switch envelope.GetMessageType() {
			case protocol.MessageType_GRANT_UPDATE, protocol.MessageType_P2P_SIGNAL:
				if envelope.GetEnvironmentId() != c.environmentID {
					err = errors.New("peer control message environment mismatch")
				} else if envelope.GetMessageType() == protocol.MessageType_P2P_SIGNAL {
					c.handleP2PSignal(envelope.GetP2PSignal())
					continue
				} else if err = c.receiveGrants(ctx, envelope.GetGrantUpdate()); err == nil {
					continue
				}
			}
		}
		select {
		case c.controlEvents <- controlEvent{envelope, err}:
		case <-ctx.Done():
			return
		case <-c.done:
			return
		}
		if err != nil {
			return
		}
	}
}

func (c *ControlConnection) receiveEnvelope(ctx context.Context) (*protocol.Envelope, error) {
	binary, err := protocol.ReadFrame(c.control)
	if err != nil && ctx.Err() != nil {
		return nil, ctx.Err()
	}
	if err != nil {
		if !errors.Is(err, io.EOF) {
			return nil, err
		}
		if err := c.control.CloseWrite(); err != nil {
			return nil, err
		}
		if selected := c.activeCapabilities(); selected != nil {
			_ = selected.stream.Reset(mux.Cancel)
		}
		if err := c.session.GoAway(mux.NoError); err != nil {
			return nil, err
		}
		select {
		case <-c.session.Done():
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		if sessionErr := c.session.Err(); sessionErr != nil && !errors.Is(sessionErr, io.EOF) {
			return nil, sessionErr
		}
		if c.observer != nil {
			c.observer.NotifyGoaway(0)
		}
		return nil, io.EOF
	}
	return protocol.UnmarshalEnvelope(binary)
}

// SendManagement writes one management-lane envelope.
func (c *ControlConnection) SendManagement(ctx context.Context, envelope *protocol.Envelope) error {
	if envelope == nil || !isControlMessage(envelope.GetMessageType()) {
		return errors.New("non-management envelope sent on management lane")
	}
	binary, err := protocol.MarshalEnvelope(envelope)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, controlStreamTimeout)
	defer cancel()
	c.controlWrite.Lock()
	defer c.controlWrite.Unlock()
	if err := writeEnvelopeFrame(ctx, c.control, binary); err != nil {
		return err
	}
	if envelope.GetMessageType() == protocol.MessageType_READY {
		select {
		case <-c.ready:
		default:
			close(c.ready)
		}
	}
	return nil
}

// SendBusiness writes one business-lane envelope after capability admission.
func (c *ControlConnection) SendBusiness(ctx context.Context, envelope *protocol.Envelope) error {
	if envelope == nil || isControlMessage(envelope.GetMessageType()) {
		return errors.New("management envelope sent on business lane")
	}
	binary, err := protocol.MarshalEnvelope(envelope)
	if err != nil {
		return err
	}
	return c.sendBusiness(ctx, envelope, binary)
}

func (c *ControlConnection) Close() error {
	performed := false
	var err error
	c.closeOnce.Do(func() {
		performed = true
		close(c.done)
		c.cancel()
		c.closePeers()
		c.closeP2P()
		err = c.session.Close()
		if c.client != nil {
			c.client.CloseIdleConnections()
		}
	})
	if !performed {
		return net.ErrClosed
	}
	return err
}

func (c *ControlConnection) acceptPeerStreams() {
	for {
		stream, err := c.session.AcceptStream(context.Background())
		if err != nil {
			return
		}
		select {
		case <-c.ready:
		default:
			// READY may already be on the wire while its writer is still returning.
			c.controlWrite.Lock()
			c.controlWrite.Unlock()
		}
		select {
		case <-c.ready:
			c.routePeerStream(stream)
		default:
			_ = stream.Reset(mux.RefusedStream)
		}
	}
}

func (c *ControlConnection) watchSession() {
	select {
	case <-c.session.Done():
	case <-c.done:
		return
	}
	c.cancel()
	c.closePeers()
	c.closeP2P()
	if c.client != nil {
		c.client.CloseIdleConnections()
	}
}
