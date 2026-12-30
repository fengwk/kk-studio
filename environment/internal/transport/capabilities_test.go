package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/environment/internal/runtime"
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
			connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
				return registrationsForCapabilities(entries)
			}})
			refuseOpen(t, ctx, studio, "capabilities", 0)
			if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
				t.Fatal(err)
			}
			if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_READY {
				t.Fatalf("control got %v, want READY", got.GetMessageType())
			}
			select {
			case <-connection.Negotiated():
				t.Fatal("negotiated signal closed before Applied")
			default:
			}
			stream := openCatalog(t, ctx, studio, entries)
			refuseOpen(t, ctx, studio, "ide-http", 1)
			heartbeat := &p.Envelope{MessageType: p.MessageType_HEARTBEAT, EnvironmentId: proto.Int64(productionEnvironmentID),
				Payload: &p.Envelope_Heartbeat{Heartbeat: &p.Heartbeat{RuntimeStatus: readyEnvelope().GetReady().GetRuntimeStatus()}}}
			assertHeartbeat := func() {
				t.Helper()
				if err := connection.SendManagement(ctx, heartbeat); err != nil {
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
				select {
				case <-connection.Negotiated():
					t.Fatal("failed negotiation closed negotiated signal")
				default:
				}
				if connection.CapabilityEnabled("fs.read") {
					t.Fatal("failed negotiation enabled work")
				}
				return
			}
			select {
			case <-connection.Negotiated():
			case <-ctx.Done():
				t.Fatal("successful Applied did not signal negotiation")
			}
			writeTestEnvelope(t, stream, invokeEnvelope("fs.write"))
			if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_ERROR {
				t.Fatalf("disabled invocation got no control ERROR: %v", got)
			}
			if len(test.enabled) != 0 {
				invoke := invokeEnvelope("fs.read")
				writeTestEnvelope(t, stream, invoke)
				got, err := connection.ReceiveBusiness(ctx)
				if err != nil || !proto.Equal(got, invoke) {
					t.Fatalf("admitted envelope = %v, %v", got, err)
				}
				exited := &p.Envelope{MessageType: p.MessageType_EXECUTION_EXITED, EnvironmentId: invoke.EnvironmentId,
					InvocationId: invoke.InvocationId, Payload: &p.Envelope_ExecutionExited{ExecutionExited: &p.ExecutionExited{}}}
				if err := connection.SendBusiness(ctx, exited); err != nil {
					t.Fatal(err)
				}
				if got := readTestEnvelope(t, stream); !proto.Equal(got, exited) {
					t.Fatalf("expected exit on capabilities, got %v", got)
				}
				body, err := p.MarshalEnvelope(heartbeat)
				if err != nil {
					t.Fatal(err)
				}
				if writeThenRead(stream, body) == nil {
					t.Fatal("accepted control envelope on capabilities")
				}
				assertHeartbeat()
			}
		})
	}
}

func TestRuntimeReplaysDurablePendingExitOverManagedConnection(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	const invocationID = "pending-fs-read"
	const unmatchedID = "disabled-fs-write"
	journalPath := filepath.Join(t.TempDir(), "invocations.json")
	journal, err := runtimeapi.NewPersistentInvocationJournal(journalPath, 8)
	if err != nil {
		t.Fatal(err)
	}
	if started := journal.Start(invocationID, "fs.read"); started.Err != nil || !started.Created {
		t.Fatalf("start replay invocation: %+v", started)
	}
	if exited, err := journal.ConfirmExitDurable(invocationID); err != nil || !exited {
		t.Fatalf("persist replay exit: exited=%t err=%v", exited, err)
	}
	if started := journal.Start(unmatchedID, "fs.write"); started.Err != nil || !started.Created {
		t.Fatalf("start unmatched invocation: %+v", started)
	}
	if exited, err := journal.ConfirmExitDurable(unmatchedID); err != nil || !exited {
		t.Fatalf("persist unmatched exit: exited=%t err=%v", exited, err)
	}

	entries := []*p.CapabilityDescriptor{{Name: "fs.read", Version: 1}, {Name: "fs.write", Version: 1}}
	connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries)
	}})
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	base, err := config.LoadCardConfig(t.TempDir(), filepath.Dir(executable), productionEnvironmentID, testDeploymentID, "https://card-origin.example", "test-key")
	if err != nil {
		t.Fatal(err)
	}
	wireConfig := &p.DaemonConfiguration{BashExecutable: proto.String(executable)}
	initial, err := config.BuildEnvironmentConfig(base, 1, wireConfig)
	if err != nil {
		t.Fatal(err)
	}
	manager, err := runtimeapi.NewEnvironmentConfigRuntime(runtimeapi.EnvironmentConfigOptions{
		Initial: initial,
		Cache:   replayTestCacheWriter{},
		Prepare: func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (runtimeapi.PreparedConfiguration, error) {
			return replayPreparedConfiguration{config: candidate}, nil
		},
		Status: runtimeapi.NewStatusTracker(),
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(manager.Close)

	factory := replayConnectionFactory(func(context.Context, runtimeapi.ControlObserver) (runtimeapi.Connection, error) {
		return connection, nil
	})
	runtimeErrors := make(chan error, 4)
	runtime, err := runtimeapi.NewRuntime(runtimeapi.RuntimeOptions{
		EnvironmentID:         productionEnvironmentID,
		DaemonVersion:         "1.3.6",
		ReportError:           func(err error) { runtimeErrors <- err },
		Connections:           factory,
		EnvironmentConfig:     manager,
		InvocationJournalPath: journalPath,
		Capabilities: map[string]runtimeapi.CapabilityExecutor{
			"fs.read": func(context.Context, runtimeapi.CapabilityCall, runtimeapi.CapabilityContext) (runtimeapi.CapabilityResult, error) {
				return runtimeapi.CapabilityResult{}, nil
			},
			"fs.write": func(context.Context, runtimeapi.CapabilityCall, runtimeapi.CapabilityContext) (runtimeapi.CapabilityResult, error) {
				return runtimeapi.CapabilityResult{}, nil
			},
		},
	})
	if err != nil {
		t.Fatal(err)
	}

	writeTestEnvelope(t, control, &p.Envelope{MessageType: p.MessageType_SETTINGS, EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &p.Envelope_Settings{Settings: &p.Settings{}}})
	writeTestEnvelope(t, control, &p.Envelope{MessageType: p.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &p.Envelope_EnvironmentConfig{EnvironmentConfig: &p.EnvironmentConfig{Version: proto.Int64(1), Config: initial.ProtocolConfiguration()}}})
	runCtx, stopRuntime := context.WithCancel(ctx)
	runDone := make(chan error, 1)
	go func() { runDone <- runtime.Run(runCtx) }()
	runtimeStopped := false
	stopAndWait := func() {
		stopRuntime()
		select {
		case err := <-runDone:
			if err != nil {
				t.Errorf("runtime stopped with error: %v", err)
			}
			runtimeStopped = true
		case <-time.After(time.Second):
			t.Error("runtime did not stop after cancellation")
		}
	}
	defer func() {
		if !runtimeStopped {
			stopAndWait()
		}
	}()

	if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_READY {
		t.Fatalf("control got %v, want READY", got.GetMessageType())
	}
	stream := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, stream, []string{"fs.read"}, false)
	if replay := readTestEnvelope(t, stream); replay.GetMessageType() != p.MessageType_EXECUTION_EXITED || replay.GetInvocationId() != invocationID {
		t.Fatalf("unexpected replay: %v", replay)
	}

	for _, id := range []string{unmatchedID, invocationID} {
		writeTestEnvelope(t, stream, &p.Envelope{MessageType: p.MessageType_EXECUTION_EXIT_ACK, EnvironmentId: proto.Int64(productionEnvironmentID),
			InvocationId: proto.String(id), Payload: &p.Envelope_ExecutionExitAck{ExecutionExitAck: &p.ExecutionExitAck{}}})
	}
	// A following admitted INVOKE is handled only after both ACKs, giving the test a
	// wire-level barrier before stopping the writer and inspecting its durable journal.
	barrier := proto.Clone(invokeEnvelope("fs.read")).(*p.Envelope)
	barrier.InvocationId = proto.String("ack-ordering-barrier")
	imageTier := p.ImageInputTier_P720
	barrier.GetInvoke().ImageInputTier = &imageTier
	writeTestEnvelope(t, stream, barrier)
	if started := readTestEnvelope(t, stream); started.GetMessageType() != p.MessageType_STARTED || started.GetInvocationId() != barrier.GetInvocationId() {
		t.Fatalf("ACK ordering barrier got %v, want STARTED for %s", started, barrier.GetInvocationId())
	}
	select {
	case err := <-runtimeErrors:
		if err.Error() != "capability is not enabled on this connection" {
			t.Fatalf("disabled exit ACK error = %v", err)
		}
	case <-ctx.Done():
		t.Fatal("disabled exit ACK was not processed")
	}
	stopAndWait()
	reopened, err := runtimeapi.NewPersistentInvocationJournal(journalPath, 8)
	if err != nil {
		t.Fatal(err)
	}
	if entry, ok := reopened.Get(invocationID); !ok || !entry.Acknowledged {
		t.Fatalf("execution exit ACK was not durable: %+v", entry)
	}
	if disabled, ok := reopened.Get(unmatchedID); !ok || !disabled.Exited || disabled.Acknowledged {
		t.Fatalf("disabled exit evidence changed: %+v", disabled)
	}
}

type replayConnectionFactory func(context.Context, runtimeapi.ControlObserver) (runtimeapi.Connection, error)

func (factory replayConnectionFactory) Connect(ctx context.Context, observer runtimeapi.ControlObserver) (runtimeapi.Connection, error) {
	return factory(ctx, observer)
}

type replayTestCacheWriter struct{}

func (replayTestCacheWriter) WritePrivateAtomic(context.Context, string, []byte) error { return nil }

type replayPreparedConfiguration struct{ config config.DaemonConfig }

func (prepared replayPreparedConfiguration) Config() config.DaemonConfig { return prepared.config }
func (replayPreparedConfiguration) Publish() (func() error, error)       { return nil, nil }
func (replayPreparedConfiguration) Retire() error                        { return nil }

func TestExecutionCallCapabilityMapping(t *testing.T) {
	operations := map[string][]string{
		"exec":         {"env.exec"},
		"file":         {"env.cp"},
		"local-agent":  {"mcp.list", "mcp.call", "space.show", "thread.history", "session.export", "user.list", "user.inspect", "thread.status"},
		"process.exec": {"mcp.list", "mcp.call", "space.show", "thread.history", "session.export", "user.list", "user.inspect", "thread.status"},
	}
	for _, test := range []struct {
		operation  string
		capability string
		args       []string
		want       bool
	}{
		{operation: "env.exec", capability: "exec", args: []string{"status", "9007199254740993"}, want: true},
		{operation: "env.exec", capability: "exec", args: []string{"start", "11111111-1111-4111-8111-111111111111", "9007199254740994", "/tmp"}, want: true},
		{operation: "env.cp", capability: "file", args: []string{"start", "11111111-1111-4111-8111-111111111111", "9007199254740994", "9007199254740995", "/src", "/dst"}, want: true},
		{operation: "env.cp", capability: "file", args: []string{"status", "9007199254740993"}, want: true},
		{operation: "space.show", capability: "local-agent", want: true},
		{operation: "thread.history", capability: "local-agent", want: true},
		{operation: "mcp.list", capability: "process.exec", want: true},
		{operation: "mcp.call", capability: "process.exec", args: []string{"user:vendor.plugin", "--tool", "section.run"}, want: true},
		{operation: "space.show", capability: "process.exec", want: true},
		{operation: "thread.history", capability: "process.exec", want: true},
		{operation: "session.export", capability: "process.exec", want: true},
		{operation: "user.list", capability: "local-agent", want: true},
		{operation: "user.inspect", args: []string{"9007199254740993"}, capability: "local-agent", want: true},
		{operation: "thread.status", capability: "local-agent", want: true},
		{operation: "user.list", capability: "process.exec", want: true},
		{operation: "user.inspect", args: []string{"9007199254740993"}, capability: "process.exec", want: true},
		{operation: "thread.status", capability: "process.exec", want: true},
		{operation: "user.list", capability: "exec", want: false},
		{operation: "thread.status", capability: "exec", want: false},
		{operation: "env.exec", capability: "file", args: []string{"start", "11111111-1111-4111-8111-111111111111", "9007199254740994", "/tmp"}},
		{operation: "env.cp", capability: "exec", args: []string{"status", "9007199254740993"}},
		{operation: "session.export", capability: "custom-tool"},
		{operation: "mcp.list", capability: "exec"},
	} {
		t.Run(test.operation+"/"+test.capability, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			defer cancel()
			entries := []*p.CapabilityDescriptor{{Name: test.capability, Version: 1}}
			connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
				return []capability.Registration{{
					Name: test.capability, Version: 1, Tool: test.capability == "process.exec" || test.capability == "custom-tool",
					Operations: operations[test.capability],
				}}
			}})
			if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
				t.Fatal(err)
			}
			readTestEnvelope(t, control)
			stream := openCatalog(t, ctx, studio, entries)
			selectCapabilities(t, stream, []string{test.capability}, false)
			envelope := &p.Envelope{
				MessageType: p.MessageType_EXECUTION_CALL, EnvironmentId: proto.Int64(productionEnvironmentID),
				InvocationId: proto.String("77777777-7777-4777-8777-777777777777"),
				Payload: &p.Envelope_ExecutionCall{ExecutionCall: &p.ExecutionCall{
					Execution: &p.ExecutionIdentity{ExecutionId: 9007199254740993, ControlId: 9007199254740994, Cwd: "/tmp"},
					Operation: test.operation, Args: test.args,
				}},
			}
			if err := connection.SendBusiness(ctx, envelope); test.want {
				if err != nil {
					t.Fatalf("registered operation %q was refused: %v", test.operation, err)
				}
				if got := readTestEnvelope(t, stream); !proto.Equal(got, envelope) {
					t.Fatalf("registered operation = %v, want %v", got, envelope)
				}
			} else if !errors.Is(err, capability.ErrUnavailable) {
				t.Fatalf("unregistered operation %q error = %v, want unavailable", test.operation, err)
			}
		})
	}
}

func TestRegistrationRoutesStreamsMessagesAndOperationsAcrossOwners(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	messageRouted := make(chan struct{}, 1)
	streamRouted := make(chan struct{}, 1)
	entries := []*p.CapabilityDescriptor{
		{Name: "alpha", Version: 1}, {Name: "beta", Version: 1}, {Name: "disabled", Version: 1},
	}
	registrations := []capability.Registration{
		{
			Name: "alpha", Version: 1, Operations: []string{"env.exec"},
			Messages: []p.MessageType{p.MessageType_LOCAL_TURN_CONTROL},
			StudioStreams: map[string]capability.StudioStream{
				"fixture-stream": {Priority: 1, Serve: func(_ context.Context, stream *mux.Stream) {
					if err := stream.Accept(nil); err != nil {
						return
					}
					streamRouted <- struct{}{}
				}},
			},
			Receive: map[p.MessageType]capability.MessageHandler{
				p.MessageType_LOCAL_TURN_CONTROL: func(context.Context, *p.Envelope) error {
					messageRouted <- struct{}{}
					return nil
				},
			},
		},
		{Name: "beta", Version: 1, Operations: []string{"env.exec"}},
		{
			Name: "disabled", Version: 1, Operations: []string{"env.cp"},
			Messages: []p.MessageType{p.MessageType_IDE_COMMAND},
			StudioStreams: map[string]capability.StudioStream{
				"disabled-stream": {Priority: 1, Serve: func(context.Context, *mux.Stream) {}},
			},
		},
	}
	connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
		return registrations
	}})
	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	readTestEnvelope(t, control)
	capabilities := openCatalog(t, ctx, studio, entries)
	refuseOpen(t, ctx, studio, "fixture-stream", 1)
	selectCapabilities(t, capabilities, []string{"alpha"}, false)
	refuseOpen(t, ctx, studio, "disabled-stream", 1)

	stream, err := studio.OpenStream(ctx, "fixture-stream", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := stream.WaitOpen(ctx); err != nil {
		t.Fatalf("registered stream was not routed: %v", err)
	}
	select {
	case <-streamRouted:
	case <-ctx.Done():
		t.Fatal("registered stream handler did not run")
	}

	message := &p.Envelope{
		MessageType: p.MessageType_LOCAL_TURN_CONTROL, EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &p.Envelope_LocalTurnControl{LocalTurnControl: &p.LocalTurnControl{
			RequestId: "33333333-3333-4333-8333-333333333333",
			Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{}},
		}},
	}
	writeTestEnvelope(t, capabilities, message)
	select {
	case <-messageRouted:
	case <-ctx.Done():
		t.Fatal("registered message handler did not run")
	}
	const disabledMessageID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	writeTestEnvelope(t, capabilities, &p.Envelope{
		MessageType: p.MessageType_IDE_COMMAND, EnvironmentId: proto.Int64(productionEnvironmentID),
		InvocationId: proto.String(disabledMessageID),
		Payload:      &p.Envelope_IdeCommand{IdeCommand: &p.IdeCommand{Action: p.IdeAction_LIST_VIEWS}},
	})
	if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_ERROR || got.GetInvocationId() != disabledMessageID {
		t.Fatalf("disabled message rejection = %v, want correlated ERROR", got)
	}

	executionCall := func(operation, invocationID string, args []string) *p.Envelope {
		return &p.Envelope{
			MessageType: p.MessageType_EXECUTION_CALL, EnvironmentId: proto.Int64(productionEnvironmentID),
			InvocationId: proto.String(invocationID),
			Payload: &p.Envelope_ExecutionCall{ExecutionCall: &p.ExecutionCall{
				Execution: &p.ExecutionIdentity{ExecutionId: 9007199254740993, ControlId: 9007199254740994, Cwd: "/tmp"},
				Operation: operation, Args: args,
			}},
		}
	}
	accepted := executionCall("env.exec", "44444444-4444-4444-8444-444444444444", []string{"start", "55555555-5555-4555-8555-555555555555", "9007199254740994", "/tmp"})
	writeTestEnvelope(t, capabilities, accepted)
	if got, err := connection.ReceiveBusiness(ctx); err != nil || !proto.Equal(got, accepted) {
		t.Fatalf("operation shared with a disabled capability received %v, %v", got, err)
	}

	const disabledInvocation = "77777777-7777-4777-8777-777777777777"
	writeTestEnvelope(t, capabilities, executionCall("env.cp", disabledInvocation, []string{"status", "9007199254740993"}))
	rejected := readTestEnvelope(t, control)
	if rejected.GetMessageType() != p.MessageType_ERROR || rejected.GetInvocationId() != disabledInvocation {
		t.Fatalf("disabled operation rejection = %v, want correlated ERROR", rejected)
	}
	continued := executionCall("env.exec", "99999999-9999-4999-8999-999999999999", []string{"start", "55555555-5555-4555-8555-555555555555", "9007199254740994", "/tmp"})
	writeTestEnvelope(t, capabilities, continued)
	if got, err := connection.ReceiveBusiness(ctx); err != nil || !proto.Equal(got, continued) {
		t.Fatalf("capability lane did not continue after correlated rejection: %v, %v", got, err)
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
	connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(c *ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries, capability.Registration{
			Name: "ide", Version: 1, RuntimeBuild: "fixture.1",
			StudioStreams: map[string]capability.StudioStream{
				"ide-http": {Priority: 1, Serve: c.IDEHTTPHandler(resolver)},
			},
		})
	}})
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
	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	readTestEnvelope(t, control)
	stream := openCatalog(t, ctx, studio, entries)
	open("ide-http", 0)
	selectCapabilities(t, stream, []string{"ide"}, false)
	open("ide", 0)
	open("ide-http", 1)
}

func TestManagementRemainsActiveWhileBusinessSendIsFlowControlled(t *testing.T) {
	synctest.Test(t, testManagementDuringFlowControl)
}

func testManagementDuringFlowControl(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	entries := []*p.CapabilityDescriptor{{Name: "exec", Version: 1}}
	connection, studio, control, pipe := flowPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries)
	}})
	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	if got := readTestEnvelope(t, control); got.GetMessageType() != p.MessageType_READY {
		t.Fatalf("control got %v, want READY", got.GetMessageType())
	}
	stream := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, stream, []string{"exec"}, false)
	pipe.takeData(t, stream)

	businessCtx, businessCancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer businessCancel()
	call := invokeEnvelope("exec")
	call.InvocationId = proto.String("77777777-7777-4777-8777-777777777777")
	call.GetInvoke().ArgumentsJson = proto.String(`{"payload":"` + strings.Repeat("x", 1<<20) + `"}`)
	businessDone := make(chan error, 1)
	go func() {
		businessDone <- connection.SendBusiness(businessCtx, call)
	}()
	if n := pipe.takeData(t, stream); n != 256<<10 {
		t.Fatalf("business DATA = %d bytes, want full stream window", n)
	}

	heartbeat := &p.Envelope{MessageType: p.MessageType_HEARTBEAT, EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &p.Envelope_Heartbeat{Heartbeat: &p.Heartbeat{RuntimeStatus: readyEnvelope().GetReady().GetRuntimeStatus()}}}
	if err := connection.SendManagement(ctx, heartbeat); err != nil {
		t.Fatalf("management send stalled behind pinned business stream: %v", err)
	}
	if got := readTestEnvelope(t, control); !proto.Equal(got, heartbeat) {
		t.Fatalf("management heartbeat = %v, want %v", got, heartbeat)
	}
	if businessCtx.Err() != nil || len(businessDone) != 0 {
		t.Fatal("heartbeat arrived only after business send stopped")
	}
	select {
	case err := <-businessDone:
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("flow-controlled business send error = %v, want deadline", err)
		}
	case <-ctx.Done():
		t.Fatal("business send did not stop at its flow-control deadline")
	}
	if err := connection.SendManagement(ctx, heartbeat); err != nil {
		t.Fatalf("management stopped after business cancellation: %v", err)
	}
	if got := readTestEnvelope(t, control); !proto.Equal(got, heartbeat) {
		t.Fatalf("management after business cancellation = %v, want %v", got, heartbeat)
	}
}

func TestBusinessEnvelopeOnManagementGetsCorrelatedErrorWithoutTeardown(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	connection, _, control := managedPeer(t, ctx, DialConfig{})
	type receivedEvent struct {
		envelope *p.Envelope
		err      error
	}
	received := make(chan receivedEvent, 1)
	go func() {
		envelope, err := connection.ReceiveManagement(ctx)
		received <- receivedEvent{envelope: envelope, err: err}
	}()
	writeTestEnvelope(t, control, invokeEnvelope("capability"))
	response := readTestEnvelope(t, control)
	if response.GetMessageType() != p.MessageType_ERROR || response.GetInvocationId() != "work-id" {
		t.Fatalf("wrong-lane response = %v", response)
	}
	writeTestEnvelope(t, control, &p.Envelope{MessageType: p.MessageType_HEARTBEAT, EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &p.Envelope_Heartbeat{Heartbeat: &p.Heartbeat{RuntimeStatus: readyEnvelope().GetReady().GetRuntimeStatus()}}})
	select {
	case event := <-received:
		if event.err != nil || event.envelope.GetMessageType() != p.MessageType_HEARTBEAT {
			t.Fatalf("management stream did not survive wrong-lane input: %v, %v", event.envelope, event.err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

func registrationsForCapabilities(entries []*p.CapabilityDescriptor, overrides ...capability.Registration) []capability.Registration {
	registrations := make([]capability.Registration, 0, len(entries)+len(overrides))
	for _, entry := range entries {
		name := entry.GetName()
		tool := true
		switch name {
		case "file", "exec", "ide", "local-agent", "lsp", "mcp":
			tool = false
		}
		registrations = append(registrations, capability.Registration{
			Name: name, Version: int32(entry.GetVersion()), RuntimeBuild: entry.GetRuntimeBuild(), Tool: tool,
		})
	}
	for _, override := range overrides {
		for i := range registrations {
			if registrations[i].Name == override.Name {
				registrations[i] = override
				override.Name = ""
				break
			}
		}
		if override.Name != "" {
			registrations = append(registrations, override)
		}
	}
	return registrations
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
				if proto.Unmarshal(payload, &registration) != nil || registration.GetProtocolVersion() != p.ControlProtocolVersion ||
					registration.GetEnvironmentId() != productionEnvironmentID || registrations.Add(1) != 1 {
					return nil, errors.New("unexpected registration")
				}
				return proto.Marshal(&p.RegisterAck{RouteGeneration: testDeploymentID, DeploymentId: testDeploymentID})
			},
		})
		if err == nil {
			accepted <- session
		}
	}))
	t.Cleanup(server.Close)
	cfg.Applied = config.DaemonConfig{EnvironmentID: productionEnvironmentID, DeploymentID: testDeploymentID}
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
	return &p.Envelope{MessageType: p.MessageType_READY, EnvironmentId: proto.Int64(productionEnvironmentID),
		Payload: &p.Envelope_Ready{Ready: &p.Ready{DaemonVersion: proto.String(version), HostInfo: &p.HostInfo{
			OperatingSystem: p.OperatingSystem_LINUX, Architecture: p.Architecture_AMD64, TimeZone: proto.String("UTC"),
			UserName: proto.String("fixture"), HomeDirectory: proto.String("/var/empty"), TempDirectory: proto.String("/tmp"),
		}, RuntimeStatus: &p.RuntimeSnapshot{Revision: proto.Int64(1), Status: &p.RuntimeBody{DaemonVersion: proto.String(version), Configuration: &p.ConfigurationStatus{AppliedVersion: proto.Int64(1)}}}}}}
}

func invokeEnvelope(capability string) *p.Envelope {
	return &p.Envelope{MessageType: p.MessageType_INVOKE, EnvironmentId: proto.Int64(productionEnvironmentID), InvocationId: proto.String("work-id"),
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
	body, err := proto.Marshal(&p.CapabilityHandshake{Body: &p.CapabilityHandshake_Selection{Selection: &p.CapabilitySelection{Enabled: enabled}}})
	if err != nil {
		t.Fatal(err)
	}
	if invalid {
		err := writeThenRead(stream, body)
		var reset *mux.Error
		if !errors.As(err, &reset) || reset.Code != mux.ProtocolError {
			t.Fatalf("invalid selection did not reset: %v", err)
		}
		return
	}
	if err := p.WriteFrame(stream, body); err != nil {
		t.Fatal(err)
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

// writeThenRead sends one frame the peer is expected to reject and returns the
// stream error. The peer's reset can win the race with the local writer, so it
// may surface from the write itself rather than from the following read.
func writeThenRead(stream *mux.Stream, body []byte) error {
	if err := p.WriteFrame(stream, body); err != nil {
		return err
	}
	_, err := p.ReadFrame(stream)
	return err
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
