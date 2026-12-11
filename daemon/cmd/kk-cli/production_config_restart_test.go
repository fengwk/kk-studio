package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/hostmcp"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"google.golang.org/protobuf/proto"
)

// Restart the production configuration assembly with only the card and its private file retained.
func TestProductionConfigurationRestartReachesReady(t *testing.T) {
	const origin, key = "https://studio.example", "studio-test-key"
	const marker = "mcp-fixture-only"
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	// DaemonConfigProtocolMapper always supplies Local Agent even if no native runtime is used.
	snapshot := &protocol.DaemonConfiguration{
		LocalAgent: &protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(8)},
		ProxyUrl:   proto.String("http://proxy.example:8080"),
		Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
			Id: "test", Command: []string{executable}, Extensions: []string{".test"},
		}}},
		McpServers: []*protocol.McpServer{{Id: "private-tools", Transport: &protocol.McpServer_Http{
			Http: &protocol.McpHttp{Url: "https://mcp.example/tools", Headers: map[string]string{"Authorization": marker}},
		}}},
	}
	frame := func(version int64, cfg *protocol.DaemonConfiguration) *protocol.Envelope {
		return &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: proto.String(e2eEnvironmentID),
			Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: proto.Int64(version), Config: cfg}}}
	}
	run := func(frames ...*protocol.Envelope) (config.DaemonConfig, config.DaemonConfig, []*protocol.Envelope, error) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		initial, err := config.LoadCardConfig(dataDir, distribution, e2eEnvironmentID, origin, key)
		if err != nil {
			t.Fatal(err)
		}
		processes, err := native.NewSupervisor()
		if err != nil {
			t.Fatal(err)
		}
		defer func() {
			if err := processes.Close(context.Background()); err != nil {
				t.Error(err)
			}
		}()
		load := func(ctx context.Context, bash string) ([]string, error) {
			return loadLoginEnvironment(ctx, processes, bash)
		}
		var cleanupErr error
		defer func() {
			if cleanupErr != nil {
				t.Error(cleanupErr)
			}
		}()
		networks, closeNetworks, err := startNetworks(initial, &cleanupErr)
		if err != nil {
			t.Fatal(err)
		}
		defer closeNetworks()
		var loginPath localAgentPath
		facade, closeLSP, err := startLanguageServers(ctx, &initial, processes, load, &loginPath, &cleanupErr)
		if err != nil {
			t.Fatal(err)
		}
		defer closeLSP()
		mcp := hostmcp.New(ctx, networks)
		defer mcp.Close()
		manager, err := startEnvironmentConfig(initial, facade, networks, load, &loginPath, mcp.Publish)
		if err != nil {
			t.Fatal(err)
		}
		defer manager.Close()
		var peer finiteConfigPeer
		var attempts int
		var disconnected error
		core, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
			EnvironmentID: e2eEnvironmentID, EnvironmentConfig: manager, Status: manager.StatusTracker(),
			Connections: connectionFactory(func(context.Context, daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
				attempts++
				peer = finiteConfigPeer{newProductionCapabilityConnection()}
				peer.send(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: proto.String(e2eEnvironmentID),
					Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}})
				for _, frame := range frames {
					peer.send(frame)
				}
				return peer, nil
			}),
			ReportError: func(err error) {
				// First application changes the outbound proxy and intentionally reconnects.
				if initial.ConfigVersion == -1 && attempts == 1 && manager.HasAppliedConfiguration() && err.Error() == "control connection is disconnected" {
					return
				}
				disconnected = err
				cancel()
			},
		})
		if err != nil {
			t.Fatal(err)
		}
		if err := core.Run(ctx); err != nil {
			t.Fatal(err)
		}
		return initial, manager.Current(), peer.frames(), disconnected
	}
	assertReady := func(frames []*protocol.Envelope, version int64, disconnect error) {
		t.Helper()
		for _, frame := range frames {
			if frame.GetReady() != nil && frame.GetReady().GetRuntimeStatus().GetStatus().GetConfiguration().GetAppliedVersion() == version {
				return
			}
		}
		t.Fatalf("connection did not reach READY at version %d: %v; frames: %v", version, disconnect, frames)
	}
	_, applied, first, disconnect := run(frame(1, snapshot))
	assertReady(first, 1, disconnect)
	if !errors.Is(disconnect, io.EOF) {
		t.Fatalf("first connection: %v", disconnect)
	}
	cache, err := os.ReadFile(applied.ConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(cache, []byte(marker)) || bytes.Contains(cache, []byte("private-tools")) {
		t.Fatal("MCP configuration was written to the bootstrap cache")
	}

	versionTwo := proto.Clone(snapshot).(*protocol.DaemonConfiguration)
	versionTwo.LocalAgent.MaxConcurrentSessions = proto.Uint32(12)
	drift := proto.Clone(versionTwo).(*protocol.DaemonConfiguration)
	drift.LocalAgent.MaxConcurrentSessions = proto.Uint32(13)
	bootstrap, applied, second, disconnect := run(frame(1, snapshot), frame(2, versionTwo), frame(2, drift))
	assertReady(second, 1, disconnect)
	if bootstrap.LocalAgentMaxConcurrentSessions != 8 || bootstrap.ProxyURL == nil || *bootstrap.ProxyURL != snapshot.GetProxyUrl() || len(bootstrap.LSP) != 1 {
		t.Fatal("private cache did not restore the declared Local Agent, proxy and LSP before the handshake")
	}
	if applied.ConfigVersion != 2 || applied.LocalAgentMaxConcurrentSessions != 12 {
		t.Fatalf("new configuration not applied: version=%d, concurrency=%d", applied.ConfigVersion, applied.LocalAgentMaxConcurrentSessions)
	}
	if disconnect == nil || disconnect.Error() != "the same environment config version must not change its content" {
		t.Fatalf("same-version content drift was not rejected: %v", disconnect)
	}
}

// Deliver a finite Studio transcript without invoking a real external agent or MCP service.
type finiteConfigPeer struct {
	*productionCapabilityConnection
}

func (c finiteConfigPeer) ReceiveManagement(ctx context.Context) (*protocol.Envelope, error) {
	if len(c.management) == 0 && len(c.business) == 0 {
		return nil, io.EOF
	}
	return c.productionCapabilityConnection.ReceiveManagement(ctx)
}

func (c finiteConfigPeer) ReceiveBusiness(ctx context.Context) (*protocol.Envelope, error) {
	return c.productionCapabilityConnection.ReceiveBusiness(ctx)
}
