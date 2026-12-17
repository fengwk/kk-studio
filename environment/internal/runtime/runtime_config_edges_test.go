package runtime

import (
	"context"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// Covers malformed, stale, duplicated, rejected, and applied snapshots through the config manager.
func TestRuntimeEnvironmentConfigControlEdges(t *testing.T) {
	base := runtimeOptionsForTest(t)
	t.Cleanup(base.EnvironmentConfig.Close)
	connection := newTestConnection()
	base.Connections = fixedConnectionFactory{connection: connection}
	r, err := NewRuntime(base)
	if err != nil {
		t.Fatal(err)
	}
	r.attachConnection(connection)
	if err := r.handleSettings(settingsEnvelope()); err != nil {
		t.Fatal(err)
	}
	wire := base.EnvironmentConfig.Current().ProtocolConfiguration()
	if err := r.handleEnvironmentConfig(context.Background(), environmentConfigEdgeEnvelope(1, wire)); err != nil || !connection.sent(protocol.MessageType_READY) {
		t.Fatalf("initial configuration did not reach READY: %v", err)
	}
	if err := r.handleEnvironmentConfig(context.Background(), &protocol.Envelope{}); err != nil {
		t.Fatal(err)
	}
	if err := r.handleEnvironmentConfig(context.Background(), &protocol.Envelope{Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(-1), Config: wire}}}); err != nil {
		t.Fatal(err)
	}
	if err := r.handleEnvironmentConfig(context.Background(), environmentConfigEdgeEnvelope(0, wire)); err != nil {
		t.Fatalf("stale configuration = %v", err)
	}
	if err := r.handleEnvironmentConfig(context.Background(), environmentConfigEdgeEnvelope(1, wire)); err != nil {
		t.Fatalf("idempotent configuration = %v", err)
	}
	changed := wire
	changed.BashExecutable = stringPtr(" ")
	if err := r.handleEnvironmentConfig(context.Background(), environmentConfigEdgeEnvelope(2, changed)); err != nil {
		t.Fatalf("validation failure should be reported on the connection, got %v", err)
	}
	if !connection.sent(protocol.MessageType_RUNTIME_STATUS) {
		t.Fatal("validation failure was not reported on the connection")
	}
	valid := base.EnvironmentConfig.Current().ProtocolConfiguration()
	if err := r.handleEnvironmentConfig(context.Background(), environmentConfigEdgeEnvelope(2, valid)); err != nil {
		t.Fatalf("valid replacement = %v", err)
	}
	if r.config.ConfigVersion != 2 {
		t.Fatalf("configuration snapshot not updated: %+v", r.config)
	}
	if err := r.handleEnvironmentConfig(context.Background(), environmentConfigEdgeEnvelope(2, changed)); err == nil || err.Error() != "the same environment config version must not change its content" {
		t.Fatalf("same-version drift = %v", err)
	}
}

func environmentConfigEdgeEnvelope(version int64, wire *protocol.DaemonConfiguration) *protocol.Envelope {
	return &protocol.Envelope{Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(version), Config: wire}}}
}

// Only a proxy change affects the control connection; other applied settings stay in-session.
func TestEndpointsChangedOnlyTracksProxy(t *testing.T) {
	previous := config.DaemonConfig{ConfigVersion: 1, BashExecutable: stringPtr("/bin/bash")}
	next := previous
	next.ConfigVersion = 2
	next.BashExecutable = stringPtr("/usr/bin/bash")
	if endpointsChanged(previous, next) {
		t.Fatal("non-proxy configuration change requested a reconnect")
	}
	next.ProxyURL = stringPtr("http://proxy.example:8080")
	if !endpointsChanged(previous, next) {
		t.Fatal("proxy configuration change did not request a reconnect")
	}
}
