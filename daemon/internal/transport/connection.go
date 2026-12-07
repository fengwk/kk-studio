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
}

// Dial establishes a pinned Noise IK session, registers it and opens the sole control stream.
func Dial(ctx context.Context, c DialConfig) (*ControlConnection, error) {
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
		resolver: c.Resolver, ready: make(chan struct{}), done: make(chan struct{}),
		environmentID: c.Applied.EnvironmentID, instanceID: c.InstanceID,
		generation: generation, localKey: localKey,
		localTurns: c.LocalTurns, localTurnCalls: make(chan struct{}, 16), exec: c.Exec,
		ctx: connectionCtx, cancel: cancel, temporary: c.Temp,
	}
	go connection.acceptPeerStreams()
	go connection.watchSession()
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
	session        *mux.Session
	control        *mux.Stream
	client         *http.Client
	observer       runtimeapi.ControlObserver
	resolver       ViewResolver
	ready          chan struct{}
	done           chan struct{}
	ctx            context.Context
	cancel         context.CancelFunc
	writeMu        sync.Mutex
	closeOnce      sync.Once
	environmentID  string
	instanceID     string
	generation     string
	localKey       noise.DHKey
	localTurns     *localagent.Service
	localTurnCalls chan struct{}
	exec           *ExecTarget
	temporary      *temp.Manager
	rtcOffers      sync.Map // ticket reference -> one pending SDP offer
	rtcAnswers     sync.Map // ticket reference -> one pending SDP answer
	publications   sync.Map // request ID -> chan string, scoped to this control connection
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

func (c *ControlConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	releaseCancellation := cancelMuxStreamOnContext(ctx, c.control)
	defer releaseCancellation()
	for {
		envelope, err := c.receiveEnvelope(ctx)
		if err == nil && envelope.GetMessageType() == protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY {
			if err := c.replyEnvOperationReceipts(ctx, envelope); err != nil {
				return nil, err
			}
			continue
		}
		if err == nil && envelope.GetMessageType() == protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT {
			return nil, errors.New("unexpected env operation receipt result from Studio")
		}
		if err == nil && envelope.GetMessageType() == protocol.MessageType_RELAY_RTC_SIGNAL {
			if envelope.GetEnvironmentId() != c.environmentID {
				return nil, errors.New("RTC signal environment mismatch")
			}
			c.receiveRTC(envelope.GetRelayRtcSignal())
			continue
		}
		if err != nil || envelope.GetMessageType() != protocol.MessageType_TEMP_PUBLICATION_RESULT {
			return envelope, err
		}
		if envelope.GetEnvironmentId() != c.environmentID {
			return nil, errors.New("environment mismatch in the Temp publication result")
		}
		result := envelope.GetTempPublicationResult()
		if waiter, ok := c.publications.LoadAndDelete(result.RequestId); ok {
			waiter.(chan string) <- result.GetReceiptId()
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

func (c *ControlConnection) Send(ctx context.Context, envelope *protocol.Envelope) error {
	binary, err := protocol.MarshalEnvelope(envelope)
	if err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	releaseCancellation := cancelMuxStreamOnContext(ctx, c.control)
	defer releaseCancellation()
	c.writeMu.Lock()
	err = protocol.WriteFrame(c.control, binary)
	c.writeMu.Unlock()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if err == nil && envelope.GetMessageType() == protocol.MessageType_READY {
		select {
		case <-c.ready:
		default:
			close(c.ready)
		}
	}
	return err
}

func (c *ControlConnection) Close() error {
	performed := false
	var err error
	c.closeOnce.Do(func() {
		performed = true
		close(c.done)
		c.cancel()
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
			if stream.Type() == "ide" && stream.Priority() == 1 {
				go serveIDEMuxStream(c.ctx, stream, c.resolver, c.client)
			} else if stream.Type() == "agent-turn" && stream.Priority() == 1 && c.localTurns != nil {
				go serveAgentTurn(c.ctx, stream, c.localTurns)
			} else if stream.Type() == "relay" && stream.Priority() == relayPriority {
				go serveRelay(c.ctx, stream, c.localKey, c.environmentID, c.instanceID, c.generation, c.serveRelayTempFile, c)
			} else {
				_ = stream.Reset(mux.RefusedStream)
			}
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
	if c.client != nil {
		c.client.CloseIdleConnections()
	}
}
