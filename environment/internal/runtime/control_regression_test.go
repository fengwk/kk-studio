package runtime

import (
	"context"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func settingsEnvelope() *protocol.Envelope {
	return &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}}
}

func configEnvelope(version int64) *protocol.Envelope {
	return &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(version), Config: &protocol.DaemonConfiguration{}}}}
}

// Repeated SETTINGS refreshes resource policy without clearing READY or republishing the handshake.
func TestRuntimeSettingsRefreshKeepsReadyInvocationAvailable(t *testing.T) {
	connection := newTestConnection()
	connection.push(settingsEnvelope())
	connection.push(configEnvelope(1))
	connection.push(settingsEnvelope())
	connection.push(invocationEnvelope())
	runtime, err := NewRuntime(RuntimeOptions{
		EnvironmentID: testEnvironmentID, Connections: fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
		Capabilities: map[string]CapabilityExecutor{"echo": func(_ context.Context, call CapabilityCall, _ CapabilityContext) (CapabilityResult, error) {
			return CapabilityResult{CallID: call.InvocationID}, nil
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- runtime.Run(ctx) }()
	frames := connection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_COMPLETED) == 1
	})
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if countFrames(frames, protocol.MessageType_READY) != 1 || countFrames(frames, protocol.MessageType_RUNTIME_STATUS) != 0 {
		t.Fatalf("SETTINGS refresh republished handshake/status: READY=%d STATUS=%d", countFrames(frames, protocol.MessageType_READY), countFrames(frames, protocol.MessageType_RUNTIME_STATUS))
	}
	if countFrames(frames, protocol.MessageType_STARTED) != 1 || countFrames(frames, protocol.MessageType_COMPLETED) != 1 {
		t.Fatalf("invocation did not complete after SETTINGS refresh: STARTED=%d COMPLETED=%d", countFrames(frames, protocol.MessageType_STARTED), countFrames(frames, protocol.MessageType_COMPLETED))
	}
}

// READY, SETTINGS refresh, invocation, reconnect, and recovery preserve exactly one execution.
func TestRuntimeSettingsInvokeReconnectRecover(t *testing.T) {
	firstConnection := newTestConnection()
	var executions int
	runtime := newInvocationRuntime(t, firstConnection, func(_ context.Context, call CapabilityCall, _ CapabilityContext) (CapabilityResult, error) {
		executions++
		return CapabilityResult{CallID: call.InvocationID}, nil
	})
	first := runtime.attachConnection(firstConnection)
	if err := runtime.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleEnvironmentConfig(context.Background(), configEnvelope(1)); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	drift := configEnvelope(1)
	drift.Payload.(*protocol.Envelope_EnvironmentConfig).EnvironmentConfig.Config.BashExecutable = stringPtr("/bin/bash")
	if err := runtime.handleEnvironmentConfig(context.Background(), drift); err == nil {
		t.Fatal("same-version configuration drift was accepted after SETTINGS refresh")
	}
	if err := runtime.handleWithIDEContext(context.Background(), context.Background(), nil, invocationEnvelope()); err != nil {
		t.Fatal(err)
	}
	firstFrames := firstConnection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_COMPLETED) == 1
	})
	if countFrames(firstFrames, protocol.MessageType_READY) != 1 {
		t.Fatalf("first connection READY count=%d", countFrames(firstFrames, protocol.MessageType_READY))
	}
	if err := runtime.dropConnection(first); err != nil {
		t.Fatal(err)
	}

	secondConnection := newTestConnection()
	second := runtime.attachConnection(secondConnection)
	defer runtime.dropConnection(second)
	if err := runtime.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleEnvironmentConfig(context.Background(), configEnvelope(1)); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleRecover(connectionContext(runtime), &protocol.Envelope{InvocationId: stringPtr(testInvocationID)}); err != nil {
		t.Fatal(err)
	}
	frames := secondConnection.frames()
	if executions != 1 || countFrames(frames, protocol.MessageType_COMPLETED) != 1 || countFrames(frames, protocol.MessageType_RECOVER_NOT_FOUND) != 0 {
		t.Fatalf("recovery executions=%d completed=%d recoverNotFound=%d", executions, countFrames(frames, protocol.MessageType_COMPLETED), countFrames(frames, protocol.MessageType_RECOVER_NOT_FOUND))
	}
}

// Business frames remain queued until both READY and transport negotiation open dispatch.
func TestRuntimeBusinessFramesWaitForReadiness(t *testing.T) {
	connection := newTestConnection()
	connection.negotiated = make(chan struct{})
	runtime, err := NewRuntime(RuntimeOptions{
		EnvironmentID: testEnvironmentID, Connections: fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
	})
	if err != nil {
		t.Fatal(err)
	}
	active := runtime.attachConnection(connection)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() {
		runtime.serveBusiness(ctx, ctx, active)
		close(done)
	}()
	connection.push(invocationEnvelope())
	connection.push(&protocol.Envelope{MessageType: protocol.MessageType_RECOVER, EnvironmentId: int64Ptr(testEnvironmentID), InvocationId: stringPtr("missing"), Payload: &protocol.Envelope_Recover{Recover: &protocol.Recover{}}})
	time.Sleep(25 * time.Millisecond)
	if _, exists := runtime.journal.Get(testInvocationID); exists {
		t.Fatal("pre-READY INVOKE reached business dispatch")
	}
	if connection.sent(protocol.MessageType_STARTED) || connection.sent(protocol.MessageType_RECOVER_NOT_FOUND) || connection.sent(protocol.MessageType_FAILED) {
		t.Fatal("pre-READY business frame produced a business response")
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("business loop did not stop")
	}
	if err := runtime.dropConnection(active); err != nil {
		t.Fatal(err)
	}
}
