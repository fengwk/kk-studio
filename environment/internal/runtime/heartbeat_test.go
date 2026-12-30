package runtime

import (
	"context"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// Heartbeat publication requires a bound environment but not a completed READY handshake.
func TestRuntimeHeartbeatsAfterEnvironmentBinding(t *testing.T) {
	c := newTestConnection()
	options := runtimeOptionsForTest(t)
	options.Connections = fixedConnectionFactory{connection: c}
	options.HeartbeatInterval = 5 * time.Millisecond
	r, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	time.Sleep(20 * time.Millisecond)
	if c.sent(protocol.MessageType_HEARTBEAT) {
		cancel()
		t.Fatal("heartbeat sent before SETTINGS bound the environment")
	}
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}})
	c.waitFor(t, func(frames []*protocol.Envelope) bool {
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_HEARTBEAT {
				return true
			}
		}
		return false
	})
	initial := options.EnvironmentConfig.Current()
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(initial.ConfigVersion), Config: initial.ProtocolConfiguration()}}})
	c.waitFor(t, func(frames []*protocol.Envelope) bool {
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_READY {
				return true
			}
		}
		return false
	})
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
