package runtime

import (
	"context"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// A fresh daemon accepts Studio's initial version-zero snapshot even when its local baseline differs.
func TestEnvironmentConfigInitialVersionZeroReplacesFreshBaseline(t *testing.T) {
	cache := &testCacheWriter{}
	initial, err := config.LoadCardConfig(t.TempDir(), t.TempDir(), "env", "https://card-origin.example", "test-key")
	if err != nil {
		t.Fatal(err)
	}
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Cache:   cache,
		Prepare: (&testConfigurationPreparer{}).prepare,
		Status:  NewStatusTracker(),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()

	result, err := manager.Submit(context.Background(), 0, &protocol.DaemonConfiguration{})
	if err != nil {
		t.Fatal(err)
	}
	if result.Kind != ConfigApplied || result.Config.ConfigVersion != 0 {
		t.Fatalf("initial version-zero snapshot result = %+v", result)
	}
	if !manager.HasAppliedConfiguration() || manager.Current().ConfigVersion != 0 {
		t.Fatalf("version-zero snapshot was not initialized: %+v", manager.Current())
	}
	cache.mu.Lock()
	writes := len(cache.writes)
	cache.mu.Unlock()
	if writes != 1 {
		t.Fatalf("version-zero snapshot cache writes = %d, want 1", writes)
	}
}

// Keeps the session CONNECTING after initial validation failure and becomes READY after a repaired snapshot.
func TestRuntimeReportsInitialConfigurationFailureBeforeReady(t *testing.T) {
	initial := initialRuntimeConfig()
	status := NewStatusTracker()
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Cache:   &testCacheWriter{},
		Prepare: (&testConfigurationPreparer{}).prepare,
		Status:  status,
	})
	if err != nil {
		t.Fatal(err)
	}
	connection := newTestConnection()
	r, err := NewRuntime(RuntimeOptions{
		EnvironmentID:     "env",
		Connections:       &sequenceConnectionFactory{connections: []Connection{connection}},
		EnvironmentConfig: manager,
		Status:            status,
	})
	if err != nil {
		t.Fatal(err)
	}
	r.attachConnection(connection)
	if err := r.handleSettings(&protocol.Envelope{
		MessageType:   protocol.MessageType_SETTINGS,
		EnvironmentId: stringPtr("env"),
		Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{
			ResourceBudgets: &protocol.ResourceBudgets{},
		}},
	}); err != nil {
		t.Fatal(err)
	}
	invalid := configurationOf(initial)
	invalid.BashExecutable = stringPtr(" ")
	if err := r.handle(context.Background(), &protocol.Envelope{
		MessageType:   protocol.MessageType_ENVIRONMENT_CONFIG,
		EnvironmentId: stringPtr("env"),
		Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{
			Version: int64Ptr(2),
			Config:  invalid,
		}},
	}); err != nil {
		t.Fatal(err)
	}
	frames := connection.frames()
	if len(frames) != 1 || frames[0].MessageType != protocol.MessageType_RUNTIME_STATUS {
		t.Fatalf("initial configuration failure frames = %v, want one RUNTIME_STATUS", frames)
	}
	failure := frames[0].GetRuntimeStatus().GetRuntimeStatus().GetStatus().GetConfiguration().GetError()
	if failure == nil || failure.GetVersion() != 2 || failure.GetCode() != "VALIDATION_FAILED" {
		t.Fatalf("initial configuration failure status = %v", failure)
	}
}

func TestRuntimeSignalsConfigurationFailureAndAllowsRepair(t *testing.T) {
	initial := initialRuntimeConfig()
	status := NewStatusTracker()
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Cache:   &testCacheWriter{},
		Prepare: (&testConfigurationPreparer{}).prepare,
		Status:  status,
	})
	if err != nil {
		t.Fatal(err)
	}
	connection, reconnected := newTestConnection(), newTestConnection()
	connection.in <- &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{}}}}
	first := configurationOf(initial)
	connection.in <- &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(1), Config: first}}}
	invalid := configurationOf(initial)
	invalid.BashExecutable = stringPtr(" ")
	connection.in <- &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(2), Config: invalid}}}
	// The repair restores the initial portable Bash path and publishes a changed proxy.
	repaired := configurationOf(initial)
	repaired.ProxyUrl = stringPtr("http://repaired-proxy.example:8080")
	connection.in <- &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(3), Config: repaired}}}
	reconnected.in <- &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{}}}}
	reconnected.in <- &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(3), Config: repaired}}}
	factory := &sequenceConnectionFactory{connections: []Connection{connection, reconnected}}
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: "env", Connections: factory, InitialReconnectDelay: time.Millisecond, MaxReconnectDelay: 10 * time.Millisecond, EnvironmentConfig: manager, Status: status})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	connection.waitFor(t, func(frames []*protocol.Envelope) bool {
		var ready, failure bool
		for _, frame := range frames {
			switch frame.MessageType {
			case protocol.MessageType_READY:
				ready = true
			case protocol.MessageType_RUNTIME_STATUS:
				errorStatus := frame.GetRuntimeStatus().GetRuntimeStatus().GetStatus().GetConfiguration().GetError()
				failure = failure || errorStatus != nil && errorStatus.GetField() == "bashExecutable"
			}
		}
		return ready && failure
	})
	deadline := time.After(time.Second)
	for {
		frames := reconnected.frames()
		ready := false
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_READY && frame.GetReady().GetRuntimeStatus().GetStatus().GetConfiguration().GetAppliedVersion() == 3 {
				ready = true
			}
		}
		if ready {
			break
		}
		select {
		case err := <-done:
			t.Fatalf("runtime stopped before READY after reconnect: %v; first=%v second=%v", err, connection.frames(), frames)
		case <-deadline:
			t.Fatalf("reconnected session did not become READY; first=%v second=%v", connection.frames(), frames)
		case <-time.After(time.Millisecond):
		}
	}
	if current := manager.Current(); current.ConfigVersion != 3 || current.ProxyURL == nil || *current.ProxyURL != "http://repaired-proxy.example:8080" {
		t.Fatalf("repaired configuration was not published: %+v", current)
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
