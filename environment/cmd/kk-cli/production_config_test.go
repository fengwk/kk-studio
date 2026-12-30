package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"runtime"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

func TestCapabilityConfigurationApplierRetriesFailureAndSkipsReconnectReplay(t *testing.T) {
	var applier capabilityConfigurationApplier
	payload := &protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(8)}
	var applies atomic.Int32
	code, field := applier.apply(context.Background(), "lsp", payload, func() (string, string) {
		applies.Add(1)
		return "VALIDATION_FAILED", "lsp.servers"
	})
	if code != "VALIDATION_FAILED" || field != "lsp.servers" || applies.Load() != 1 {
		t.Fatalf("failed config result = %q %q; applications=%d", code, field, applies.Load())
	}
	code, field = applier.apply(context.Background(), "lsp", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	})
	if code != "" || field != "" || applies.Load() != 2 {
		t.Fatalf("repaired config result = %q %q; applications=%d", code, field, applies.Load())
	}
	code, field = applier.apply(context.Background(), "lsp", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	})
	if code != "" || field != "" || applies.Load() != 2 {
		t.Fatalf("identical reconnect replay = %q %q; applications=%d", code, field, applies.Load())
	}
	if code, field = applier.apply(context.Background(), "local-agent", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	}); code != "" || field != "" || applies.Load() != 3 {
		t.Fatalf("separate capability application = %q %q; applications=%d", code, field, applies.Load())
	}
}

func TestCapabilityConfigurationReplayIgnoresMCPMapWireOrdering(t *testing.T) {
	configuration := &protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "tools", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{
		Url: "https://mcp.example/tools", Headers: map[string]string{"Authorization": "secret", "X-Workspace": "sample"},
	}}}}}
	first, err := proto.Marshal(configuration)
	if err != nil {
		t.Fatal(err)
	}
	var reordered []byte
	for range 128 {
		candidate, err := proto.Marshal(configuration)
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(first, candidate) {
			reordered = candidate
			break
		}
	}
	if reordered == nil {
		t.Fatal("MCP map serialization did not produce alternate entry ordering")
	}
	var firstMessage, reorderedMessage protocol.McpConfiguration
	if err := proto.Unmarshal(first, &firstMessage); err != nil {
		t.Fatal(err)
	}
	if err := proto.Unmarshal(reordered, &reorderedMessage); err != nil {
		t.Fatal(err)
	}
	if !proto.Equal(&firstMessage, &reorderedMessage) {
		t.Fatal("map-entry order changed the decoded MCP configuration")
	}
	var applier capabilityConfigurationApplier
	var applies atomic.Int32
	for _, message := range []*protocol.McpConfiguration{&firstMessage, &reorderedMessage} {
		code, field := applier.apply(context.Background(), "mcp", message, func() (string, string) {
			applies.Add(1)
			return "", ""
		})
		if code != "" || field != "" {
			t.Fatalf("MCP replay = %q %q", code, field)
		}
	}
	if applies.Load() != 1 {
		t.Fatalf("equivalent MCP map payloads applied %d times, want once", applies.Load())
	}
}

func TestConfigureLocalAgentValidatesAndSkipsIdenticalConfiguration(t *testing.T) {
	var applier capabilityConfigurationApplier
	var limit atomic.Int64
	invalid, err := proto.Marshal(&protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(129)})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureLocalAgent(context.Background(), invalid, &applier, &limit); code != "VALIDATION_FAILED" || field != "localAgent.maxConcurrentSessions" {
		t.Fatalf("invalid local-agent configuration = %q %q", code, field)
	}
	if limit.Load() != 0 {
		t.Fatalf("invalid configuration changed concurrency limit: %d", limit.Load())
	}
	payload, err := proto.Marshal(&protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(12)})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if code, field := configureLocalAgent(context.Background(), payload, &applier, &limit); code != "" || field != "" {
			t.Fatalf("local-agent configuration = %q %q", code, field)
		}
	}
	if limit.Load() != 12 {
		t.Fatalf("applied concurrency limit = %d, want 12", limit.Load())
	}
}

func TestConfigureMCPValidatesAndAcceptsIdenticalReplay(t *testing.T) {
	manager := hostmcp.New(context.Background(), nil, nil)
	defer manager.Close()
	var applier capabilityConfigurationApplier
	invalid, err := proto.Marshal(&protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "missing-transport"}}})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureMCP(context.Background(), invalid, &applier, manager); code != "VALIDATION_FAILED" || field != "mcp.servers" {
		t.Fatalf("invalid MCP configuration = %q %q", code, field)
	}
	valid, err := proto.Marshal(&protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "stdio", Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{Command: []string{"mcp-server"}}}}}})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if code, field := configureMCP(context.Background(), valid, &applier, manager); code != "" || field != "" {
			t.Fatalf("MCP configuration = %q %q", code, field)
		}
	}
}

func TestConfigureLSPPublishesSettingsOnceAndRejectsInvalidConfiguration(t *testing.T) {
	binary, err := os.Executable()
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
	facade := lsp.NewFacade(processes, lsp.PoolOptions{})
	defer func() {
		if err := facade.Close(); err != nil {
			t.Error(err)
		}
	}()
	initial := config.DaemonConfig{EnvironmentID: e2eEnvironmentID, DeploymentID: e2eDeploymentID, ConfigVersion: 1}
	var loginSamples atomic.Int32
	load := func(context.Context, string) ([]string, error) {
		loginSamples.Add(1)
		return []string{"PATH=" + filepath.Dir(binary)}, nil
	}
	var loginPath localAgentPath
	state := &lspConfigurationState{}
	var applier capabilityConfigurationApplier
	invalid, err := proto.Marshal(&protocol.LspConfiguration{Servers: []*protocol.LspServer{{Id: "go", Command: []string{binary}, Extensions: []string{"../go"}}}})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureLSP(context.Background(), initial.ConfigVersion, invalid, &applier, state, facade, func(context.Context, int64) (config.DaemonConfig, error) { return initial, nil }, load, &loginPath); code != "VALIDATION_FAILED" || field != "lsp.servers.go.extensions" {
		t.Fatalf("invalid LSP configuration = %q %q", code, field)
	}
	valid, err := proto.Marshal(&protocol.LspConfiguration{Servers: []*protocol.LspServer{{Id: "fixture", Command: []string{binary}, Extensions: []string{".fixture"}}}})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if code, field := configureLSP(context.Background(), initial.ConfigVersion, valid, &applier, state, facade, func(context.Context, int64) (config.DaemonConfig, error) { return initial, nil }, load, &loginPath); code != "" || field != "" {
			t.Fatalf("LSP configuration = %q %q", code, field)
		}
	}
	if support := facade.Support("sample.fixture"); !support.Available || !support.Supported || support.Language == nil || *support.Language != "fixture" {
		t.Fatalf("applied LSP settings unavailable: %+v", support)
	}
	if loginPath.load() != filepath.Dir(binary) {
		t.Fatalf("published login PATH = %q", loginPath.load())
	}
	if loginSamples.Load() != 1 {
		t.Fatalf("identical LSP replay reloaded login environment %d times, want once", loginSamples.Load())
	}
}

func TestConfigureLSPOverlaysServerEnvForResolutionAndPreservesEnvAcrossReload(t *testing.T) {
	overrideDir := t.TempDir()
	commandName := "custom-lsp-bin"
	if runtime.GOOS == "windows" {
		commandName += ".exe"
	}
	targetPath := filepath.Join(overrideDir, commandName)
	if err := os.WriteFile(targetPath, []byte("stub"), 0700); err != nil {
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
	facade := lsp.NewFacade(processes, lsp.PoolOptions{})
	defer func() {
		if err := facade.Close(); err != nil {
			t.Error(err)
		}
	}()
	baseDir := t.TempDir()
	initial := config.DaemonConfig{EnvironmentID: e2eEnvironmentID, DeploymentID: e2eDeploymentID, ConfigVersion: 1}
	load := func(context.Context, string) ([]string, error) {
		return []string{"PATH=" + baseDir}, nil
	}
	var loginPath localAgentPath
	state := &lspConfigurationState{}
	var applier capabilityConfigurationApplier
	payload, err := proto.Marshal(&protocol.LspConfiguration{Servers: []*protocol.LspServer{{
		Id:         "custom",
		Command:    []string{commandName},
		Extensions: []string{".custom"},
		Env:        map[string]string{"PATH": overrideDir, "CUSTOM_FLAG": "1"},
	}}})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureLSP(context.Background(), initial.ConfigVersion, payload, &applier, state, facade, func(context.Context, int64) (config.DaemonConfig, error) { return initial, nil }, load, &loginPath); code != "" || field != "" {
		t.Fatalf("configureLSP with server.Env PATH = %q %q, want success", code, field)
	}
	if support := facade.Support("sample.custom"); !support.Available {
		t.Fatalf("LSP server resolved via server.Env unavailable: %+v", support)
	}
	if len(state.servers) != 1 || state.servers[0].Env["PATH"] != overrideDir || state.servers[0].Env["CUSTOM_FLAG"] != "1" {
		t.Fatalf("state.servers lost Env: %+v", state.servers)
	}
	// Reloading the foundation environment must retain server.Env when re-preparing LSP.
	prepare := prepareProductionEnvironment(facade, nil, load, &loginPath, state, nil)
	prepared, err := prepare(context.Background(), initial, &initial)
	if err != nil {
		t.Fatalf("prepareProductionEnvironment failed: %v", err)
	}
	cleanup, err := prepared.Publish()
	if err != nil {
		t.Fatalf("prepared.Publish failed: %v", err)
	}
	if cleanup != nil {
		cleanup()
	}
	if support := facade.Support("sample.custom"); !support.Available {
		t.Fatalf("LSP server lost server.Env after foundation reload: %+v", support)
	}
}
