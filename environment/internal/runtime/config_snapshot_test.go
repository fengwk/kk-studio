package runtime

import (
	"context"
	"fmt"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// Freeze config snapshots and preserve each INVOKE's independent output budget.
func TestRuntimeFreezesConfigurationPerInvocation(t *testing.T) {
	c := newTestConnection()
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}})
	firstID, secondID := "123e4567-e89b-42d3-a456-426614174000", "223e4567-e89b-42d3-a456-426614174000"
	firstBudget, secondBudget := int64(17_000_000), int64(16_777_217)
	firstStarted, releaseFirst := make(chan struct{}), make(chan struct{})
	var releaseOnce sync.Once
	release := func() { releaseOnce.Do(func() { close(releaseFirst) }) }
	defer release()
	status := NewStatusTracker()
	manager := runtimeEnvironmentConfigForTest(t, testEnvironmentID, status)
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(1), Config: manager.Current().ProtocolConfiguration()}}})
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_INVOKE, EnvironmentId: int64Ptr(testEnvironmentID), InvocationId: &firstID, Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{CapabilityId: stringPtr("echo"), ArgumentsJson: stringPtr(`{}`), TimeoutMillis: int64Ptr(0), MaxOutputBytes: int64Ptr(firstBudget), ImageInputTier: imageTierPtr(protocol.ImageInputTier_P720)}}})
	observed := make(chan string, 2)
	budgets := make(chan struct {
		id    string
		bytes int64
	}, 2)
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: testEnvironmentID, Connections: fixedConnectionFactory{connection: c}, EnvironmentConfig: manager, Status: status, Capabilities: map[string]CapabilityExecutor{"echo": func(callCtx context.Context, call CapabilityCall, cc CapabilityContext) (CapabilityResult, error) {
		observed <- fmt.Sprint(cc.Config.ConfigVersion)
		budgets <- struct {
			id    string
			bytes int64
		}{id: call.InvocationID, bytes: call.MaxOutputBytes}
		if call.InvocationID == firstID {
			close(firstStarted)
			select {
			case <-releaseFirst:
			case <-callCtx.Done():
				return CapabilityResult{}, callCtx.Err()
			}
		}
		return CapabilityResult{CallID: call.InvocationID}, nil
	}}})
	if err != nil {
		t.Fatal(err)
	}
	// Register after NewRuntime so its hook updates r.config before we signal.
	secondConfigApplied := make(chan struct{})
	manager.AddSessionHooks(nil, nil, func(_, next config.DaemonConfig) {
		if next.ConfigVersion == 2 {
			close(secondConfigApplied)
		}
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	select {
	case <-firstStarted:
	case <-time.After(time.Second):
		cancel()
		t.Fatal("first invocation did not start")
	}
	updated := manager.Current().ProtocolConfiguration()
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(2), Config: updated}}})
	select {
	case <-secondConfigApplied:
	case <-time.After(time.Second):
		release()
		cancel()
		t.Fatal("updated configuration was not applied")
	}
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_INVOKE, EnvironmentId: int64Ptr(testEnvironmentID), InvocationId: &secondID, Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{CapabilityId: stringPtr("echo"), ArgumentsJson: stringPtr(`{}`), TimeoutMillis: int64Ptr(0), MaxOutputBytes: int64Ptr(secondBudget), ImageInputTier: imageTierPtr(protocol.ImageInputTier_P720)}}})
	select {
	case got := <-observed:
		if got != "1" {
			release()
			cancel()
			t.Fatalf("first invocation snapshot = %q", got)
		}
	case <-time.After(time.Second):
		release()
		cancel()
		t.Fatal("second invocation did not start")
	}
	select {
	case got := <-observed:
		if got != "2" {
			release()
			cancel()
			t.Fatalf("second invocation snapshot = %q", got)
		}
	case <-time.After(time.Second):
		release()
		cancel()
		t.Fatal("second invocation did not start")
	}
	gotBudgets := make(map[string]int64, 2)
	for i := 0; i < 2; i++ {
		seen := <-budgets
		gotBudgets[seen.id] = seen.bytes
	}
	if gotBudgets[firstID] != firstBudget || gotBudgets[secondID] != secondBudget {
		release()
		cancel()
		t.Fatalf("per-invocation output budgets = %v, want %d and %d", gotBudgets, firstBudget, secondBudget)
	}
	release()
	c.waitFor(t, func(frames []*protocol.Envelope) bool {
		n := 0
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_COMPLETED {
				n++
			}
		}
		return n == 2
	})
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
