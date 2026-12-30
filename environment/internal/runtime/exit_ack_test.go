package runtime

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// A fresh runtime restores the running journal entry and reports RECOVER_NOT_FOUND without inventing a terminal result.
func TestRuntimeReportsRecoveredRunningInvocationUnknown(t *testing.T) {
	path := filepath.Join(t.TempDir(), "journal.json")
	journal, err := NewPersistentInvocationJournal(path, 4)
	if err != nil {
		t.Fatal(err)
	}
	if started := journal.Start(testInvocationID, "process.exec"); started.Err != nil || !started.Created {
		t.Fatalf("record in-flight invocation before runtime restart: %+v", started)
	}

	connection := newTestConnection()
	options := runtimeOptionsForTest(t)
	options.InvocationJournalPath = path
	options.Connections = fixedConnectionFactory{connection: connection}
	runtime, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	entry, exists := runtime.journal.Get(testInvocationID)
	if !exists || !entry.Recovered || entry.State != InvocationRunning {
		t.Fatalf("restarted runtime did not restore uncertain invocation: %+v, exists=%t", entry, exists)
	}

	active := runtime.attachConnection(connection)
	if err := runtime.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	currentConfig := options.EnvironmentConfig.Current()
	if err := runtime.handleEnvironmentConfig(context.Background(), &protocol.Envelope{
		MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID),
		Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{
			Version: int64Ptr(currentConfig.ConfigVersion), Config: currentConfig.ProtocolConfiguration(),
		}},
	}); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.WithValue(context.Background(), connectionContextKey{}, active))
	defer cancel()
	done := make(chan struct{})
	go func() {
		runtime.serveBusiness(ctx, ctx, active)
		close(done)
	}()
	connection.push(&protocol.Envelope{
		MessageType: protocol.MessageType_RECOVER, EnvironmentId: int64Ptr(testEnvironmentID),
		InvocationId: stringPtr(testInvocationID),
		Payload:      &protocol.Envelope_Recover{Recover: &protocol.Recover{}},
	})
	frames := connection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_RECOVER_NOT_FOUND) == 1
	})
	if countFrames(frames, protocol.MessageType_STARTED) != 0 || countFrames(frames, protocol.MessageType_COMPLETED) != 0 || countFrames(frames, protocol.MessageType_FAILED) != 0 {
		t.Fatalf("recovery of a process-lost invocation returned execution evidence: %v", frames)
	}
	if countFrames(frames, protocol.MessageType_RECOVER_NOT_FOUND) != 1 {
		t.Fatalf("recovery responses = %v; want one RECOVER_NOT_FOUND", frames)
	}
	if entry, exists := runtime.journal.Get(testInvocationID); !exists || !entry.Recovered || entry.State != InvocationRunning {
		t.Fatalf("RECOVER_NOT_FOUND changed uncertain execution evidence: %+v, exists=%t", entry, exists)
	}
	cancel()
	if err := runtime.dropConnection(active); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("recovery business loop did not stop")
	}
}

// A lost exit acknowledgement leaves the durable fact for a new READY connection to replay.
func TestRuntimeReplaysUnacknowledgedExitAfterReconnect(t *testing.T) {
	path := filepath.Join(t.TempDir(), "journal.json")
	journal, err := NewPersistentInvocationJournal(path, 4)
	if err != nil {
		t.Fatal(err)
	}
	if start := journal.Start(testInvocationID, "echo"); start.Err != nil || !start.Created {
		t.Fatalf("record invocation: %+v", start)
	}
	if completed, err := journal.CompleteWithExitDurable(testInvocationID, InvocationFailed, nil, false); err != nil || !completed {
		t.Fatalf("record terminal and exit: completed=%t err=%v", completed, err)
	}

	unusedConnection := newTestConnection()
	defer unusedConnection.Close()
	options := RuntimeOptions{
		EnvironmentID: testEnvironmentID, InvocationJournalPath: path,
		Connections:       fixedConnectionFactory{connection: unusedConnection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
	}
	runtime, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	firstConnection := newTestConnection()
	first := runtime.attachConnection(firstConnection)
	firstDone := make(chan struct{})
	go func() {
		runtime.serveBusiness(context.Background(), context.Background(), first)
		close(firstDone)
	}()
	if err := runtime.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleEnvironmentConfig(context.Background(), configEnvelope(1)); err != nil {
		t.Fatal(err)
	}
	firstConnection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_EXECUTION_EXITED) == 1
	})
	if countFrames(firstConnection.frames(), protocol.MessageType_EXECUTION_EXITED) != 1 {
		t.Fatal("READY did not replay the pending exit proof")
	}
	if err := runtime.dropConnection(first); err != nil {
		t.Fatal(err)
	}
	select {
	case <-firstDone:
	case <-time.After(time.Second):
		t.Fatal("first generation business loop did not stop")
	}

	secondConnection := newTestConnection()
	second := runtime.attachConnection(secondConnection)
	secondDone := make(chan struct{})
	go func() {
		connectionCtx := context.WithValue(context.Background(), connectionContextKey{}, second)
		runtime.serveBusiness(connectionCtx, context.Background(), second)
		close(secondDone)
	}()
	defer func() {
		_ = runtime.dropConnection(second)
		select {
		case <-secondDone:
		case <-time.After(time.Second):
			t.Error("second generation business loop did not stop")
		}
	}()
	if err := runtime.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleEnvironmentConfig(context.Background(), configEnvelope(1)); err != nil {
		t.Fatal(err)
	}
	secondConnection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_EXECUTION_EXITED) == 1
	})
	if countFrames(secondConnection.frames(), protocol.MessageType_EXECUTION_EXITED) != 1 {
		t.Fatal("unacknowledged exit proof was not replayed after reconnect")
	}

	ack := &protocol.Envelope{
		MessageType:   protocol.MessageType_EXECUTION_EXIT_ACK,
		EnvironmentId: int64Ptr(testEnvironmentID), InvocationId: stringPtr(testInvocationID),
		Payload: &protocol.Envelope_ExecutionExitAck{ExecutionExitAck: &protocol.ExecutionExitAck{}},
	}
	secondConnection.push(ack)
	secondConnection.waitFor(t, func([]*protocol.Envelope) bool {
		_, exists := runtime.journal.Get(testInvocationID)
		return !exists
	})
	if _, exists := runtime.journal.Get(testInvocationID); exists {
		t.Fatal("acknowledged terminal and exit fact was not collected")
	}
	secondConnection.push(&protocol.Envelope{MessageType: protocol.MessageType_RECOVER, EnvironmentId: int64Ptr(testEnvironmentID), InvocationId: stringPtr(testInvocationID), Payload: &protocol.Envelope_Recover{Recover: &protocol.Recover{}}})
	frames := secondConnection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_RECOVER_NOT_FOUND) == 1
	})
	if countFrames(frames, protocol.MessageType_STARTED) != 0 || countFrames(frames, protocol.MessageType_RECOVER_NOT_FOUND) != 1 {
		t.Fatal("collected invocation was executed instead of remaining unknown to recovery")
	}
}
