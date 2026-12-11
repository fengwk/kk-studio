package runtime

import (
	"context"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// TestRuntimeStartedFramesFollowReplayContract verifies false is omitted and true is explicitly declared.
func TestRuntimeStartedFramesFollowReplayContract(t *testing.T) {
	const environmentID = "123e4567-e89b-42d3-a456-426614174000"
	connection := newTestConnection()
	runtime, err := NewRuntime(RuntimeOptions{
		EnvironmentID:     environmentID,
		Connections:       fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, environmentID),
	})
	if err != nil {
		t.Fatal(err)
	}
	active := runtime.attachConnection(connection)
	defer runtime.dropConnection(active)
	if started := runtime.journal.Start("fresh-call", "echo"); started.Err != nil {
		t.Fatal(started.Err)
	}
	if started := runtime.journal.Start("replayed-call", "echo"); started.Err != nil {
		t.Fatal(started.Err)
	}
	settings := &protocol.Envelope{
		MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr(environmentID),
		Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}},
	}
	if err := runtime.handleSettings(settings); err != nil {
		t.Fatal(err)
	}
	if err := runtime.handleEnvironmentConfig(context.Background(), &protocol.Envelope{
		MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr(environmentID),
		Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{
			Version: int64Ptr(1), Config: &protocol.DaemonConfiguration{Lsp: &protocol.LspConfiguration{}},
		}},
	}); err != nil {
		t.Fatal(err)
	}
	if err := runtime.sendStarted("fresh-call", false); err != nil {
		t.Fatal(err)
	}
	if err := runtime.sendStarted("replayed-call", true); err != nil {
		t.Fatal(err)
	}

	connection.mu.Lock()
	outbound := append([]*protocol.Envelope(nil), connection.out...)
	connection.mu.Unlock()
	frames := make([]*protocol.Envelope, 0, 2)
	for _, frame := range outbound {
		if frame.MessageType == protocol.MessageType_STARTED {
			frames = append(frames, frame)
		}
	}
	if len(frames) != 2 {
		t.Fatalf("got %d STARTED frames, want two (all frames=%v)", len(frames), outbound)
	}
	for i, frame := range frames {
		if _, err := protocol.MarshalEnvelope(frame); err != nil {
			t.Fatalf("STARTED frame %d violates protocol: %v", i, err)
		}
	}
	if frames[0].GetStarted().Replayed != nil {
		t.Fatal("fresh STARTED frame must omit replayed")
	}
	if frames[1].GetStarted().Replayed == nil || !frames[1].GetStarted().GetReplayed() {
		t.Fatal("replayed STARTED frame must declare replayed=true")
	}
}
