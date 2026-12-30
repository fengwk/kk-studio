package runtime

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/update"
	"google.golang.org/protobuf/proto"
)

// Verifies invocation and control frames require binding, while UPDATE_RESULT additionally requires READY.
func TestRuntimeOutboundFrameReadinessClasses(t *testing.T) {
	connection := newTestConnection()
	runtime, err := NewRuntime(RuntimeOptions{
		EnvironmentID: testEnvironmentID, Connections: fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
		HeartbeatInterval: 5 * time.Millisecond,
	})
	if err != nil {
		t.Fatal(err)
	}
	active := runtime.attachConnection(connection)
	defer runtime.dropConnection(active)
	if started := runtime.journal.Start("call", "echo"); started.Err != nil {
		t.Fatal(started.Err)
	}
	if err := runtime.sendStarted("call", false); err == nil {
		t.Fatal("STARTED was sent before the environment was bound")
	}
	settings := &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}}
	if err := runtime.handleSettings(settings); err != nil {
		t.Fatal(err)
	}
	if err := runtime.sendStarted("call", false); err == nil {
		t.Fatal("STARTED was sent before READY")
	}
	if connection.sent(protocol.MessageType_STARTED) {
		t.Fatal("pre-READY STARTED reached the business lane")
	}
	if err := runtime.sendError(nil, "extension failed"); err == nil {
		t.Fatal("READY-only extension error was sent before READY")
	}
	if err := runtime.sendBoundError(nil, "configuration is invalid"); err != nil {
		t.Fatalf("protocol error was blocked before READY: %v", err)
	}
	if err := runtime.sendStatus(); err != nil {
		t.Fatalf("bound status frame was blocked before READY: %v", err)
	}
	if err := runtime.sendUpdateReceipt(update.Receipt{Command: update.Command{OperationID: "123e4567-e89b-42d3-a456-426614174000", TargetVersion: "1.2.3"}, Phase: update.PhaseAccepted}); err == nil {
		t.Fatal("UPDATE_RESULT was sent before READY")
	}
	if connection.sent(protocol.MessageType_UPDATE_RESULT) {
		t.Fatal("blocked UPDATE_RESULT reached the transport")
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go runtime.heartbeatLoop(ctx, done)
	deadline := time.After(time.Second)
	for !connection.sent(protocol.MessageType_HEARTBEAT) {
		select {
		case <-deadline:
			cancel()
			<-done
			t.Fatal("bound heartbeat was blocked before READY")
		case <-time.After(time.Millisecond):
		}
	}
	cancel()
	<-done
	runtime.mu.Lock()
	runtime.ready = true
	runtime.mu.Unlock()
	if err := runtime.sendStarted("call", false); err != nil {
		t.Fatalf("READY invocation frame was blocked: %v", err)
	}
	if err := runtime.sendError(nil, "extension failed"); err != nil {
		t.Fatalf("READY extension error was blocked: %v", err)
	}
}

// Pre-READY recovery does not dispatch business frames, while cancellation still reaches in-flight work.
func TestRuntimeHandlesInFlightCancelBeforeReady(t *testing.T) {
	connection := newTestConnection()
	runtime, err := NewRuntime(RuntimeOptions{
		EnvironmentID: testEnvironmentID, Connections: fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
	})
	if err != nil {
		t.Fatal(err)
	}
	active := runtime.attachConnection(connection)
	defer runtime.dropConnection(active)
	runtime.mu.Lock()
	runtime.bound = true
	runtime.mu.Unlock()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if start := runtime.journal.Start("in-flight", "echo"); !start.Created {
		t.Fatal("in-flight journal entry was not created")
	}
	runtime.callsMu.Lock()
	runtime.calls["in-flight"] = &runningCall{cancel: cancel}
	runtime.callsMu.Unlock()

	if err := runtime.handleCancel(connectionContext(runtime), &protocol.Envelope{InvocationId: stringPtr("in-flight")}); err != nil {
		t.Fatalf("pre-READY in-flight cancellation failed: %v", err)
	}
	select {
	case <-ctx.Done():
	default:
		t.Fatal("pre-READY CANCEL did not stop the real in-flight call")
	}

	terminal := &protocol.Envelope{MessageType: protocol.MessageType_CANCELLED, InvocationId: stringPtr("in-flight"), Payload: &protocol.Envelope_Cancelled{Cancelled: &protocol.Cancelled{Reason: stringPtr("cancelled")}}}
	data, err := proto.Marshal(terminal)
	if err != nil {
		t.Fatal(err)
	}
	if !completeJournalForTest(t, runtime.journal, "in-flight", InvocationCancelled, data) {
		t.Fatal("terminal state was not stored")
	}
	connection.mu.Lock()
	framesBefore := len(connection.out)
	connection.mu.Unlock()
	if err := runtime.handleCancel(connectionContext(runtime), &protocol.Envelope{InvocationId: stringPtr("in-flight")}); err != nil {
		t.Fatal(err)
	}
	connection.mu.Lock()
	framesAfter := len(connection.out)
	connection.mu.Unlock()
	if framesAfter != framesBefore {
		t.Fatal("terminal facts were replayed before READY")
	}
	runtime.mu.Lock()
	runtime.ready = true
	runtime.mu.Unlock()
	if err := runtime.handleRecover(connectionContext(runtime), &protocol.Envelope{InvocationId: stringPtr("unknown")}); err != nil {
		t.Fatal(err)
	}
	if !connection.sent(protocol.MessageType_RECOVER_NOT_FOUND) {
		t.Fatal("READY recovery did not report an unknown invocation")
	}
}

// Direct readiness checks return errUnbound before binding and after disconnect cleanup.
func TestRuntimeRequireBoundAndReadyReturnUnboundBeforeBindAndAfterDisconnect(t *testing.T) {
	connection := newTestConnection()
	runtime, err := NewRuntime(RuntimeOptions{
		EnvironmentID:     testEnvironmentID,
		Connections:       fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := runtime.requireBound(); !errors.Is(err, errUnbound) {
		t.Fatalf("requireBound before attach = %v, want errUnbound", err)
	}
	if err := runtime.requireReady(); !errors.Is(err, errUnbound) {
		t.Fatalf("requireReady before attach = %v, want errUnbound", err)
	}

	active := runtime.attachConnection(connection)
	if err := runtime.requireBound(); !errors.Is(err, errUnbound) {
		t.Fatalf("requireBound before bind = %v, want errUnbound", err)
	}
	if err := runtime.requireReady(); !errors.Is(err, errUnbound) {
		t.Fatalf("requireReady before bind = %v, want errUnbound", err)
	}

	settings := &protocol.Envelope{
		MessageType:   protocol.MessageType_SETTINGS,
		EnvironmentId: int64Ptr(testEnvironmentID),
		Payload:       &protocol.Envelope_Settings{Settings: &protocol.Settings{}},
	}
	if err := runtime.handleSettings(settings); err != nil {
		t.Fatal(err)
	}
	if err := runtime.requireBound(); err != nil {
		t.Fatalf("requireBound after bind = %v, want nil", err)
	}
	if err := runtime.requireReady(); !errors.Is(err, errNotReady) {
		t.Fatalf("requireReady before READY = %v, want errNotReady", err)
	}

	runtime.mu.Lock()
	runtime.ready = true
	runtime.mu.Unlock()
	if err := runtime.requireReady(); err != nil {
		t.Fatalf("requireReady after READY = %v, want nil", err)
	}

	if err := runtime.dropConnection(active); err != nil {
		t.Fatal(err)
	}
	if err := runtime.requireBound(); !errors.Is(err, errUnbound) {
		t.Fatalf("requireBound after disconnect = %v, want errUnbound", err)
	}
	if err := runtime.requireReady(); !errors.Is(err, errUnbound) {
		t.Fatalf("requireReady after disconnect = %v, want errUnbound", err)
	}
}
