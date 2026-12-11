package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	p "github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

func TestManagedCapabilityNegotiation(t *testing.T) {
	for _, test := range []struct {
		name       string
		advertised []string
		enabled    []string
		invalid    bool
	}{
		{name: "empty catalog"},
		{name: "nothing enabled", advertised: []string{"fs.read"}},
		{name: "partial selection", advertised: []string{"fs.read", "fs.write"}, enabled: []string{"fs.read"}},
		{name: "unknown selection", enabled: []string{"fs.read"}, invalid: true},
		{name: "duplicate selection", advertised: []string{"fs.read"}, enabled: []string{"fs.read", "fs.read"}, invalid: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			var entries []*p.CapabilityDescriptor
			for _, name := range test.advertised {
				entries = append(entries, &p.CapabilityDescriptor{Name: name, Version: 1})
			}
			connection, studio, control := managedPeer(t, ctx, DialConfig{Capabilities: entries})
			refuseOpen(t, ctx, studio, "capabilities", 0)
			if err := connection.Send(ctx, readyEnvelope()); err != nil {
				t.Fatal(err)
			}
			if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_READY {
				t.Fatalf("control got %v, want READY", got.GetMessageType())
			}
			stream := openCatalog(t, ctx, studio, entries)
			refuseOpen(t, ctx, studio, "ide-http", 1)
			heartbeat := &p.Envelope{MessageType: p.MessageType_HEARTBEAT, EnvironmentId: proto.String(productionEnvironmentID),
				Payload: &p.Envelope_Heartbeat{Heartbeat: &p.Heartbeat{RuntimeStatus: readyEnvelope().GetReady().GetRuntimeStatus()}}}
			assertHeartbeat := func() {
				t.Helper()
				if err := connection.Send(ctx, heartbeat); err != nil {
					t.Fatal(err)
				}
				if got := readTestEnvelope(t, control); !proto.Equal(got, heartbeat) {
					t.Fatalf("expected heartbeat on control, got %v", got)
				}
			}
			assertHeartbeat()
			selectCapabilities(t, stream, test.enabled, test.invalid)
			refuseOpen(t, ctx, studio, "capabilities", 0)
			assertHeartbeat()
			if test.invalid {
				if connection.CapabilityEnabled("fs.read") {
					t.Fatal("failed negotiation enabled work")
				}
				return
			}
			writeTestEnvelope(t, stream, invokeEnvelope("fs.write"))
			if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_ERROR {
				t.Fatalf("disabled invocation got no control ERROR: %v", got)
			}
			if len(test.enabled) != 0 {
				invoke := invokeEnvelope("fs.read")
				writeTestEnvelope(t, stream, invoke)
				got, err := connection.Receive(ctx)
				if err != nil || !proto.Equal(got, invoke) {
					t.Fatalf("admitted envelope = %v, %v", got, err)
				}
				exited := &p.Envelope{MessageType: p.MessageType_EXECUTION_EXITED, EnvironmentId: invoke.EnvironmentId,
					InvocationId: invoke.InvocationId, Payload: &p.Envelope_ExecutionExited{ExecutionExited: &p.ExecutionExited{}}}
				if err := connection.Send(ctx, exited); err != nil {
					t.Fatal(err)
				}
				if got := readTestEnvelope(t, stream); !proto.Equal(got, exited) {
					t.Fatalf("expected exit on capabilities, got %v", got)
				}
				writeTestEnvelope(t, stream, heartbeat)
				if _, err := p.ReadFrame(stream); err == nil {
					t.Fatal("accepted control envelope on capabilities")
				}
				assertHeartbeat()
			}
		})
	}
}

func TestManagedCapabilityGatesIDEHandler(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var calls atomic.Int32
	resolver := viewResolverFunc(func(context.Context, ViewRequest) (ViewUpstream, error) {
		calls.Add(1)
		return ViewUpstream{}, errors.New("fixture: view unavailable")
	})
	entries := []*p.CapabilityDescriptor{{Name: "ide", Version: 1, RuntimeBuild: proto.String("fixture.1")}}
	connection, studio, control := managedPeer(t, ctx, DialConfig{Capabilities: entries, Resolver: resolver})
	params, err := proto.Marshal(&p.IdeStreamOpen{ViewId: muxInteropView, BindingEpoch: 42, Method: http.MethodGet, PathAndQuery: "/", ContentLength: proto.Int64(0)})
	if err != nil {
		t.Fatal(err)
	}
	open := func(streamType string, wantCalls int32) {
		t.Helper()
		stream, err := studio.OpenStream(ctx, streamType, params, 1)
		if err != nil {
			t.Fatal(err)
		}
		_, err = stream.WaitOpen(ctx)
		var refusal *mux.Error
		if !errors.As(err, &refusal) || refusal.Code != mux.RefusedStream || calls.Load() != wantCalls {
			t.Fatalf("IDE open: %v; resolver calls %d, want %d", err, calls.Load(), wantCalls)
		}
	}
	if err := connection.Send(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	readTestEnvelope(t, control)
	stream := openCatalog(t, ctx, studio, entries)
	open("ide-http", 0)
	selectCapabilities(t, stream, []string{"ide"}, false)
	open("ide", 0)
	open("ide-http", 1)
}

// managedPeer authenticates on a real WebSocket/Noise carrier, then exposes the
// Studio side of the production daemon's session. Context expiry closes the wire.
func managedPeer(t *testing.T, ctx context.Context, cfg DialConfig) (*ControlConnection, *mux.Session, *mux.Stream) {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	var registrations atomic.Int32
	accepted := make(chan *mux.Session, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		session, err := mux.Accept(ctx, mux.WebSocket(ws), mux.Config{
			Noise: &mux.NoiseConfig{StaticKey: key}, Authenticate: func(_ context.Context, _, payload []byte) ([]byte, error) {
				var registration p.Register
				if proto.Unmarshal(payload, &registration) != nil || registration.GetProtocolVersion() != 7 ||
					registration.GetEnvironmentId() != productionEnvironmentID || registrations.Add(1) != 1 {
					return nil, errors.New("unexpected registration")
				}
				return proto.Marshal(&p.RegisterAck{RouteGeneration: productionEnvironmentID})
			},
		})
		if err == nil {
			accepted <- session
		}
	}))
	t.Cleanup(server.Close)
	cfg.Applied = config.DaemonConfig{EnvironmentID: productionEnvironmentID}
	cfg.Origin, cfg.InstanceID, cfg.Token = server.URL, "instance", "synthetic-card"
	cfg.StudioPublicKey = base64.StdEncoding.EncodeToString(key.Public)
	type result struct {
		connection *ControlConnection
		err        error
	}
	dialed := make(chan result, 1)
	go func() { c, err := Dial(ctx, cfg); dialed <- result{c, err} }()
	var session *mux.Session
	select {
	case session = <-accepted:
	case result := <-dialed:
		t.Fatalf("dial finished before control: %v", result.err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	stop := context.AfterFunc(ctx, func() { _ = session.Close() })
	t.Cleanup(func() { _ = session.Close(); stop() })
	control, err := session.AcceptStream(ctx)
	if err != nil || control.Type() != "control" || control.Priority() != 0 || len(control.Params()) != 0 {
		t.Fatalf("control OPEN = %v, %v", control, err)
	}
	if err := control.Accept(nil); err != nil {
		t.Fatal(err)
	}
	dial := <-dialed
	if dial.err != nil {
		t.Fatal(dial.err)
	}
	t.Cleanup(func() { _ = dial.connection.Close() })
	return dial.connection, session, control
}

func readyEnvelope() *p.Envelope {
	const version = "1.3.6"
	return &p.Envelope{MessageType: p.MessageType_READY, EnvironmentId: proto.String(productionEnvironmentID),
		Payload: &p.Envelope_Ready{Ready: &p.Ready{DaemonVersion: proto.String(version), HostInfo: &p.HostInfo{
			OperatingSystem: p.OperatingSystem_LINUX, Architecture: p.Architecture_AMD64, TimeZone: proto.String("UTC"),
			UserName: proto.String("fixture"), HomeDirectory: proto.String("/var/empty"), TempDirectory: proto.String("/tmp"),
		}, RuntimeStatus: &p.RuntimeSnapshot{Revision: proto.Int64(1), Status: &p.RuntimeBody{DaemonVersion: proto.String(version), Configuration: &p.ConfigurationStatus{AppliedVersion: proto.Int64(1)}}}}}}
}

func invokeEnvelope(capability string) *p.Envelope {
	return &p.Envelope{MessageType: p.MessageType_INVOKE, EnvironmentId: proto.String(productionEnvironmentID), InvocationId: proto.String("work-id"),
		Payload: &p.Envelope_Invoke{Invoke: &p.Invoke{CapabilityId: &capability, ArgumentsJson: proto.String(`{}`), TimeoutMillis: proto.Int64(0), MaxOutputBytes: proto.Int64(1024)}}}
}

func refuseOpen(t *testing.T, ctx context.Context, session *mux.Session, name string, priority uint8) {
	t.Helper()
	stream, err := session.OpenStream(ctx, name, nil, priority)
	if err != nil {
		t.Fatal(err)
	}
	_, err = stream.WaitOpen(ctx)
	var refusal *mux.Error
	if !errors.As(err, &refusal) || refusal.Code != mux.RefusedStream {
		t.Fatalf("%s not refused: %v", name, err)
	}
}

func openCatalog(t *testing.T, ctx context.Context, session *mux.Session, entries []*p.CapabilityDescriptor) *mux.Stream {
	t.Helper()
	stream, err := session.OpenStream(ctx, "capabilities", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if params, err := stream.WaitOpen(ctx); err != nil || len(params) != 0 {
		t.Fatalf("capabilities ACK = %x, %v", params, err)
	}
	var handshake p.CapabilityHandshake
	readTestProto(t, stream, &handshake)
	if want := (&p.CapabilityCatalog{Entries: entries}); !proto.Equal(handshake.GetCatalog(), want) {
		t.Fatalf("catalog = %v, want %v", handshake.GetCatalog(), want)
	}
	return stream
}

func selectCapabilities(t *testing.T, stream *mux.Stream, enabled []string, invalid bool) {
	t.Helper()
	err := writeHandshake(stream, &p.CapabilityHandshake{Body: &p.CapabilityHandshake_Selection{Selection: &p.CapabilitySelection{Enabled: enabled}}})
	if err != nil {
		t.Fatal(err)
	}
	if invalid {
		_, err := p.ReadFrame(stream)
		var reset *mux.Error
		if !errors.As(err, &reset) || reset.Code != mux.ProtocolError {
			t.Fatalf("invalid selection did not reset: %v", err)
		}
		return
	}
	var handshake p.CapabilityHandshake
	readTestProto(t, stream, &handshake)
	if handshake.GetApplied() == nil {
		t.Fatalf("expected Applied, got %v", &handshake)
	}
}

func readTestProto(t *testing.T, stream *mux.Stream, message proto.Message) {
	t.Helper()
	body, err := p.ReadFrame(stream)
	if err != nil {
		t.Fatal(err)
	}
	if err := proto.Unmarshal(body, message); err != nil {
		t.Fatal(err)
	}
}

func readTestEnvelope(t *testing.T, stream *mux.Stream) *p.Envelope {
	t.Helper()
	body, err := p.ReadFrame(stream)
	if err != nil {
		t.Fatal(err)
	}
	envelope, err := p.UnmarshalEnvelope(body)
	if err != nil {
		t.Fatal(err)
	}
	return envelope
}

func writeTestEnvelope(t *testing.T, stream *mux.Stream, envelope *p.Envelope) {
	t.Helper()
	body, err := p.MarshalEnvelope(envelope)
	if err != nil {
		t.Fatal(err)
	}
	if err := p.WriteFrame(stream, body); err != nil {
		t.Fatal(err)
	}
}
