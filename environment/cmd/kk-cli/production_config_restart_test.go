package main

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"google.golang.org/protobuf/proto"
)

func TestFoundationConfigurationRestartRestoresProxyWithoutCapabilitySettings(t *testing.T) {
	const origin, key = "https://studio.example", "studio-test-key"
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	initial, err := config.LoadCardConfig(dataDir, distribution, e2eEnvironmentID, e2eDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	bash, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	proxy := "http://proxy.example:8080"
	wire := &protocol.DaemonConfiguration{BashExecutable: &bash, ProxyUrl: &proxy}
	manager, err := daemonruntime.NewEnvironmentConfigRuntime(daemonruntime.EnvironmentConfigOptions{
		Initial: initial,
		Prepare: func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (daemonruntime.PreparedConfiguration, error) {
			return &preparedEnvironment{config: candidate}, nil
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	result, err := manager.Submit(context.Background(), 1, wire)
	if err != nil || result.Kind != daemonruntime.ConfigApplied {
		t.Fatalf("foundation config apply = %+v, %v", result, err)
	}
	manager.Close()

	cached, err := os.ReadFile(initial.ConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(cached), "mcp") || strings.Contains(string(cached), "lsp") || strings.Contains(string(cached), "localAgent") {
		t.Fatalf("capability settings were persisted: %s", cached)
	}
	reloaded, err := config.LoadCardConfig(dataDir, distribution, e2eEnvironmentID, e2eDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	if reloaded.ConfigVersion != 1 || reloaded.ProxyURL == nil || *reloaded.ProxyURL != proxy || reloaded.BashExecutableSetting == nil || *reloaded.BashExecutableSetting != bash {
		t.Fatalf("foundation cache not restored: %+v", reloaded)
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
	facade := lsp.NewFacade(processes, lsp.PoolOptions{})
	defer func() {
		if err := facade.Close(); err != nil {
			t.Error(err)
		}
	}()
	applier := &capabilityConfigurationApplier{}
	settings := &lspConfigurationState{}
	loginPath := &localAgentPath{}
	load := func(context.Context, string) ([]string, error) { return []string{"PATH=" + filepath.Dir(bash)}, nil }
	lspPayload, err := proto.Marshal(&protocol.LspConfiguration{Servers: []*protocol.LspServer{{Id: "test", Command: []string{bash}, Extensions: []string{".test"}}}})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureLSP(context.Background(), reloaded.ConfigVersion, lspPayload, applier, settings, facade, func(context.Context, int64) (config.DaemonConfig, error) { return reloaded, nil }, load, loginPath); code != "" || field != "" {
		t.Fatalf("LSP capability application = %q %q", code, field)
	}
	var sessions atomic.Int64
	localPayload, err := proto.Marshal(&protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(8)})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureLocalAgent(context.Background(), localPayload, applier, &sessions); code != "" || field != "" {
		t.Fatalf("Local Agent capability application = %q %q", code, field)
	}
	mcp := hostmcp.New(context.Background(), nil, nil)
	defer mcp.Close()
	mcpPayload, err := proto.Marshal(&protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "fixture", Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{Command: []string{bash}}}}}})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureMCP(context.Background(), mcpPayload, applier, mcp); code != "" || field != "" {
		t.Fatalf("MCP capability application = %q %q", code, field)
	}
	afterCapabilitySettings, err := os.ReadFile(initial.ConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(afterCapabilitySettings) != string(cached) {
		t.Fatalf("capability config changed foundation cache: before=%s after=%s", cached, afterCapabilitySettings)
	}
}
