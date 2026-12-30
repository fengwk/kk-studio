package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

const productionEnvironmentID int64 = 9007199254740993
const testDeploymentID = "123e4567-e89b-42d3-a456-426614174000"

func TestDaemonWebSocketURLCarriesOnlyCanonicalEnvironmentHint(t *testing.T) {
	got, err := daemonWebSocketURL("https://studio.example:8443/ignored/path", productionEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	parsed, err := url.Parse(got)
	if err != nil {
		t.Fatal(err)
	}
	if parsed.Scheme != "wss" || parsed.Host != "studio.example:8443" || parsed.Path != "/ws/daemon" || parsed.Query().Get("environmentId") != "9007199254740993" {
		t.Fatalf("daemon endpoint = %q", got)
	}
	if _, err := daemonWebSocketURL("https://studio.example", 0); err == nil {
		t.Fatal("accepted a non-canonical environment ID")
	}
}

func TestRegistrationAckRequiresCanonicalDeployment(t *testing.T) {
	for _, deployment := range []string{"", "missing-uuid", "123E4567-E89B-42D3-A456-426614174000"} {
		payload, err := proto.Marshal(&protocol.RegisterAck{RouteGeneration: testDeploymentID, DeploymentId: deployment})
		if err != nil {
			t.Fatal(err)
		}
		if _, _, err := parseRegistrationAck(payload); err == nil {
			t.Fatal("invalid deployment was accepted")
		}
	}
}

func TestRegistrationAckRequiresCanonicalRouteGeneration(t *testing.T) {
	valid, err := proto.Marshal(&protocol.RegisterAck{RouteGeneration: testDeploymentID, DeploymentId: testDeploymentID})
	if err != nil {
		t.Fatal(err)
	}
	if generation, deployment, err := parseRegistrationAck(valid); err != nil || generation != testDeploymentID || deployment != testDeploymentID {
		t.Fatalf("valid registration ACK: generation %q, error %v", generation, err)
	}
	unknown := protowire.AppendVarint(protowire.AppendTag(valid, 99, protowire.VarintType), 1)
	if _, _, err := parseRegistrationAck(unknown); err == nil {
		t.Fatal("accepted unknown fields in registration ACK")
	}
	for _, routeGeneration := range []string{"", "not-a-uuid", "123E4567-E89B-42D3-A456-426614174000"} {
		payload, err := proto.Marshal(&protocol.RegisterAck{RouteGeneration: routeGeneration, DeploymentId: testDeploymentID})
		if err != nil {
			t.Fatal(err)
		}
		if _, _, err := parseRegistrationAck(payload); err == nil {
			t.Errorf("accepted route generation %q", routeGeneration)
		}
	}
	if _, _, err := parseRegistrationAck([]byte{0x0a, 0x02, 'x'}); err == nil {
		t.Fatal("accepted malformed registration ACK")
	}
}

func TestRegistrationPayloadIsRawControlRegisterProtobuf(t *testing.T) {
	payload, err := registrationPayload(productionEnvironmentID, "daemon-instance", "card-token")
	if err != nil {
		t.Fatal(err)
	}
	var got protocol.Register
	if err := proto.Unmarshal(payload, &got); err != nil {
		t.Fatal(err)
	}
	want := &protocol.Register{EnvironmentId: productionEnvironmentID, DaemonInstanceId: "daemon-instance", Token: "card-token", ProtocolVersion: protocol.ControlProtocolVersion}
	if !proto.Equal(&got, want) {
		t.Fatal("unexpected protected REGISTER fields")
	}
}

func TestDialRegistersOverPinnedNoiseAndOpensControlFirst(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	studioKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pinned := base64.StdEncoding.EncodeToString(studioKey.Public)
	registered := make(chan error, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/ws/daemon" || r.URL.Query().Get("environmentId") != "9007199254740993" {
			registered <- errUnexpectedRegistrationRequest
			return
		}
		for _, name := range []string{"Authorization", "KK-Daemon-Protocol", "KK-Daemon-Instance", "KK-Daemon-Platform", "KK-Environment-Id"} {
			if r.Header.Get(name) != "" {
				registered <- errUnexpectedRegistrationRequest
				return
			}
		}
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			registered <- err
			return
		}
		session, err := mux.Accept(ctx, mux.WebSocket(ws), mux.Config{
			Noise: &mux.NoiseConfig{StaticKey: studioKey},
			Authenticate: func(_ context.Context, peer, payload []byte) ([]byte, error) {
				var request protocol.Register
				if len(peer) != 32 || proto.Unmarshal(payload, &request) != nil ||
					request.GetEnvironmentId() != productionEnvironmentID || request.GetDaemonInstanceId() != "instance" || request.GetToken() != "card-token" {
					return nil, errUnexpectedRegistrationRequest
				}
				return proto.Marshal(&protocol.RegisterAck{RouteGeneration: testDeploymentID, DeploymentId: testDeploymentID})
			},
		})
		if err != nil {
			registered <- err
			return
		}
		defer session.Close()
		stream, err := session.AcceptStream(ctx)
		if err != nil {
			registered <- err
			return
		}
		if stream.Type() != "control" || stream.Priority() != 0 || len(stream.Params()) != 0 {
			registered <- errUnexpectedRegistrationRequest
			return
		}
		if err := stream.Accept(nil); err != nil {
			registered <- err
			return
		}
		registered <- nil
		frame, err := protocol.ReadFrame(stream)
		if err != nil {
			return
		}
		envelope, err := protocol.UnmarshalEnvelope(frame)
		if err != nil || envelope.GetMessageType() != protocol.MessageType_HEARTBEAT {
			return
		}
		_ = protocol.WriteFrame(stream, frame)
		<-session.Done()
	}))
	defer server.Close()

	connection, err := Dial(ctx, DialConfig{
		Applied:    config.DaemonConfig{EnvironmentID: productionEnvironmentID, DeploymentID: testDeploymentID},
		Origin:     server.URL,
		InstanceID: "instance", Token: "card-token", StudioPublicKey: pinned,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer connection.Close()
	select {
	case err := <-registered:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	message := &protocol.Envelope{
		MessageType:   protocol.MessageType_HEARTBEAT,
		EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &protocol.Envelope_Heartbeat{Heartbeat: &protocol.Heartbeat{
			RuntimeStatus: &protocol.RuntimeSnapshot{Revision: proto.Int64(1), Status: &protocol.RuntimeBody{DaemonVersion: proto.String("1.0.0")}},
		}},
	}
	if err := connection.SendManagement(ctx, message); err != nil {
		t.Fatal(err)
	}
	response, err := connection.ReceiveManagement(ctx)
	if err != nil || !proto.Equal(response, message) {
		t.Fatalf("control response = %v, error %v", response, err)
	}
}

func TestDialMapsUnauthorizedAUTHToRegistrationRejected(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	studioKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		_, _ = mux.Accept(ctx, mux.WebSocket(ws), mux.Config{
			Noise: &mux.NoiseConfig{StaticKey: studioKey},
			Authenticate: func(context.Context, []byte, []byte) ([]byte, error) {
				return nil, errors.New("registration rejected")
			},
		})
	}))
	defer server.Close()
	_, err = Dial(ctx, DialConfig{
		Applied: config.DaemonConfig{EnvironmentID: productionEnvironmentID, DeploymentID: testDeploymentID}, Origin: server.URL,
		Token: "card-token", StudioPublicKey: base64.StdEncoding.EncodeToString(studioKey.Public),
	})
	if !errors.Is(err, runtimeapi.ErrRegistrationRejected) {
		t.Fatalf("unauthorized AUTH error = %v, want registration rejected", err)
	}
}

func TestControlReceiveDrainsActiveIDEStreamAfterCleanFIN(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	clientCarrier, serverCarrier := net.Pipe()
	clientKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serverKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	type serverSession struct {
		session *mux.Session
		control *mux.Stream
	}
	serverReady := make(chan serverSession, 1)
	serverError := make(chan error, 1)
	go func() {
		session, err := mux.Accept(ctx, serverCarrier, mux.Config{
			Noise:        &mux.NoiseConfig{StaticKey: serverKey},
			Authenticate: func(context.Context, []byte, []byte) ([]byte, error) { return nil, nil },
		})
		if err != nil {
			serverError <- err
			return
		}
		control, err := session.AcceptStream(ctx)
		if err == nil {
			err = control.Accept(nil)
		}
		if err != nil {
			_ = session.Close()
			serverError <- err
			return
		}
		serverReady <- serverSession{session: session, control: control}
	}()
	clientSession, err := mux.Dial(ctx, clientCarrier, mux.Config{
		Noise: &mux.NoiseConfig{StaticKey: clientKey, PeerStatic: serverKey.Public}, AuthPayload: []byte("registration"),
	})
	if err != nil {
		t.Fatal(err)
	}
	control, err := clientSession.OpenStream(ctx, "control", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if ack, err := control.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("control ACK=%x, error %v", ack, err)
	}
	var server serverSession
	select {
	case server = <-serverReady:
	case err := <-serverError:
		t.Fatal(err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	serverIDE, err := server.session.OpenStream(ctx, "ide-http", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	clientIDE, err := clientSession.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := clientIDE.Accept(nil); err != nil {
		t.Fatal(err)
	}
	if ack, err := serverIDE.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("IDE ACK=%x, error %v", ack, err)
	}
	goaway := make(chan uint32, 1)
	connection := &ControlConnection{
		session: clientSession, control: control,
		observer: goawayObserver{events: goaway}, done: make(chan struct{}),
		cancel: func() {},
	}
	controlFIN := make(chan error, 1)
	go func() {
		_, err := server.control.Read(make([]byte, 1))
		controlFIN <- err
	}()
	if err := server.control.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	received := make(chan error, 1)
	go func() {
		_, err := connection.ReceiveManagement(ctx)
		received <- err
	}()
	select {
	case err := <-controlFIN:
		if err != io.EOF {
			t.Fatalf("client control FIN read = %v, want EOF", err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	select {
	case err := <-received:
		t.Fatalf("control Receive returned before active IDE drained: %v", err)
	case <-time.After(30 * time.Millisecond):
	}
	if err := serverIDE.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := clientIDE.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("IDE stream read after Studio FIN = %v, want EOF", err)
	}
	if err := clientIDE.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := serverIDE.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("Studio IDE stream read after Daemon FIN = %v, want EOF", err)
	}
	select {
	case err := <-received:
		if err != io.EOF {
			t.Fatalf("control Receive after drain = %v, want EOF", err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	select {
	case code := <-goaway:
		if code != 0 {
			t.Fatalf("GOAWAY code=%d, want NO_ERROR", code)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	_ = connection.Close()
	_ = server.session.Close()
}

type goawayObserver struct{ events chan uint32 }

func (o goawayObserver) NotifyGoaway(code uint32) { o.events <- code }

var errUnexpectedRegistrationRequest = &registrationTestError{}

type registrationTestError struct{}

func (*registrationTestError) Error() string { return "unexpected registration request" }

func TestControlConnectionForwardsAppliedIDELeaseGrant(t *testing.T) {
	connection := &ControlConnection{}
	type grant struct {
		view  string
		epoch uint64
	}
	applied := make(chan grant, 1)
	connection.SetIDELeaseHandler(func(view string, epoch uint64) {
		applied <- grant{view: view, epoch: epoch}
	})
	view := "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	if err := connection.applyGrantUpdate(&protocol.GrantUpdate{Sequence: 1, Grants: []*protocol.Grant{{
		Key: &protocol.GrantKey{SubjectKey: make([]byte, 32), StreamType: "ide-data", Reference: view}, BindingEpoch: 42,
	}}}); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-applied:
		if got.view != view || got.epoch != 42 {
			t.Fatalf("grant callback value = %+v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("applied IDE grant was not forwarded")
	}
}
