package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"fmt"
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
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

func TestProcessVariablesAreVolatileAndProtected(t *testing.T) {
	var a capabilityConfigurationApplier
	card := t.TempDir()
	cli := filepath.Join(card, "bin", "kk-cli")
	snapshot := a.sessionEnvironment(cli, card)
	apply := func(vars map[string]string, expected string) {
		t.Helper()
		data, err := proto.Marshal(&protocol.ProcessConfiguration{Variables: vars})
		if err != nil {
			t.Fatal(err)
		}
		if code, _ := a.configureProcess(t.Context(), 1, data); code != expected {
			t.Fatalf("unexpected code %q", code)
		}
	}
	apply(map[string]string{"TEST_SESSION_ONLY": "fixture"}, "")
	for _, key := range []string{"kk_CLI", "PaTH", "KK_EXECUTION_HANDLE", "BASH_ENV", "LD_PRELOAD", "A=B"} {
		apply(map[string]string{key: "invalid"}, "VALIDATION_FAILED")
	}
	env := snapshot()
	if env["TEST_SESSION_ONLY"] != "fixture" || env["KK_CLI"] != cli || env["KK_CLI_SKILL"] != filepath.Join(card, "builtin", "kk-cli", "SKILL.md") || os.Getenv("TEST_SESSION_ONLY") != "" {
		t.Fatal("incorrect process variable isolation")
	}
	apply(nil, "")
	if len(snapshot()) != 2 || len(env) != 3 {
		t.Fatal("clearing must not mutate existing launches")
	}
}

func TestCapabilityConfigurationApplierRetriesFailureAndSkipsReconnectReplay(t *testing.T) {
	var applier capabilityConfigurationApplier
	payload := &protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(8)}
	var applies atomic.Int32
	code, field := applier.apply(context.Background(), "local-agent", payload, func() (string, string) {
		applies.Add(1)
		return "VALIDATION_FAILED", "localAgent.maxConcurrentSessions"
	})
	if code != "VALIDATION_FAILED" || field != "localAgent.maxConcurrentSessions" || applies.Load() != 1 {
		t.Fatalf("failed config result = %q %q; applications=%d", code, field, applies.Load())
	}
	code, field = applier.apply(context.Background(), "local-agent", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	})
	if code != "" || field != "" || applies.Load() != 2 {
		t.Fatalf("repaired config result = %q %q; applications=%d", code, field, applies.Load())
	}
	code, field = applier.apply(context.Background(), "local-agent", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	})
	if code != "" || field != "" || applies.Load() != 2 {
		t.Fatalf("identical reconnect replay = %q %q; applications=%d", code, field, applies.Load())
	}
	if code, field = applier.apply(context.Background(), "mcp", &protocol.McpConfiguration{}, func() (string, string) {
		applies.Add(1)
		return "", ""
	}); code != "" || field != "" || applies.Load() != 3 {
		t.Fatalf("separate capability application = %q %q; applications=%d", code, field, applies.Load())
	}
	if code, field = applier.apply(context.Background(), "local-agent", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	}); code != "" || field != "" || applies.Load() != 3 {
		t.Fatalf("LocalAgent replay after applying MCP = %q %q; applications=%d", code, field, applies.Load())
	}
}

func TestCapabilityConfigurationReplayIgnoresMCPMapWireOrdering(t *testing.T) {
	// Marshal each header separately so the wire order never depends on Go map iteration.
	marshal := func(message proto.Message) []byte {
		t.Helper()
		data, err := proto.Marshal(message)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	encode := func(a, b []byte) []byte {
		http := marshal(&protocol.McpHttp{Url: "https://mcp.example/tools"})
		http = append(append(http, a...), b...)
		server := marshal(&protocol.McpServer{Id: "1"})
		server = protowire.AppendBytes(protowire.AppendTag(server, 63, protowire.BytesType), http) // McpServer.http
		return protowire.AppendBytes(protowire.AppendTag(nil, 1, protowire.BytesType), server)     // McpConfiguration.servers
	}
	a := marshal(&protocol.McpHttp{Headers: map[string]string{"X-Client": "test"}})
	b := marshal(&protocol.McpHttp{Headers: map[string]string{"X-Workspace": "sample"}})
	first, reordered := encode(a, b), encode(b, a)
	if bytes.Equal(first, reordered) {
		t.Fatal("MCP map serialization did not produce alternate entry ordering")
	}
	var firstMessage, reorderedMessage protocol.McpConfiguration
	if err := proto.Unmarshal(first, &firstMessage); err != nil {
		t.Fatal(err)
	}
	if err := proto.Unmarshal(reordered, &reorderedMessage); err != nil {
		t.Fatal(err)
	}
	if len(firstMessage.GetServers()) != 1 || len(firstMessage.GetServers()[0].GetHttp().GetHeaders()) != 2 || !proto.Equal(&firstMessage, &reorderedMessage) {
		t.Fatal("map-entry order changed the decoded MCP configuration")
	}
	var applier capabilityConfigurationApplier
	var applies atomic.Int32
	for i, message := range []*protocol.McpConfiguration{&firstMessage, &reorderedMessage} {
		code, field := applier.apply(context.Background(), "mcp", message, func() (string, string) {
			applies.Add(1)
			return "", ""
		})
		if code != "" || field != "" || applies.Load() != 1 {
			t.Fatalf("MCP submission %d = %q %q; applications=%d, want one", i+1, code, field, applies.Load())
		}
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

func TestLocalLSPRejectsUnknownServersAndSamplesOnlyOnce(t *testing.T) {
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
	initial := config.DaemonConfig{DataDir: t.TempDir(), BashExecutable: &binary, EnvironmentID: e2eEnvironmentID, DeploymentID: e2eDeploymentID, ConfigVersion: 1}
	var loginSamples atomic.Int32
	load := func(context.Context, string) ([]string, error) {
		loginSamples.Add(1)
		return []string{"PATH=" + filepath.Dir(binary)}, nil
	}
	var loginPath localAgentPath
	var runErr error
	networks, closeNetworks, err := startNetworks(initial, &runErr)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		closeNetworks()
		if runErr != nil {
			t.Error(runErr)
		}
	}()
	servers, closeServers, err := startLanguageServers(t.Context(), &initial, processes, load, &loginPath, &runErr, nil, networks)
	if err != nil {
		t.Fatal(err)
	}
	defer closeServers()
	if _, changed, err := servers.Install(t.Context(), "../go"); err == nil || changed {
		t.Fatal("accepted invalid server ID")
	}
	for range 2 {
		if info, ok, err := servers.StatusForPath(t.Context(), "sample.go"); err != nil || !ok || info.ID != "gopls" {
			t.Fatalf("status: %+v %v", info, err)
		}
	}
	if servers.Support("sample.fixture").Supported {
		t.Fatal("unregistered server became available")
	}
	if loginPath.load() != filepath.Dir(binary) {
		t.Fatalf("published login PATH = %q", loginPath.load())
	}
	if loginSamples.Load() != 1 {
		t.Fatalf("local LSP lookup reloaded login environment %d times, want once", loginSamples.Load())
	}
}

func TestLocalLSPPreservesApprovedSystemServerAcrossReload(t *testing.T) {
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
	targetPath, err = filepath.EvalSymlinks(targetPath)
	if err != nil {
		t.Fatal(err)
	}
	servers, err := lsp.NewLocalService(lsp.LocalOptions{DataDir: t.TempDir(), System: map[string]lsp.SystemVersion{"clangd": {Path: targetPath, Version: "1", SHA256: fmt.Sprintf("%x", sha256.Sum256([]byte("stub")))}}}, processes, lsp.PoolOptions{})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if err := servers.Close(); err != nil {
			t.Error(err)
		}
	}()
	baseDir := t.TempDir()
	initial := config.DaemonConfig{BashExecutable: &targetPath, EnvironmentID: e2eEnvironmentID, DeploymentID: e2eDeploymentID, ConfigVersion: 1}
	load := func(context.Context, string) ([]string, error) {
		return []string{"PATH=" + baseDir}, nil
	}
	var loginPath localAgentPath
	if support := servers.Support("sample.c"); !support.Available {
		t.Fatalf("approved installation unavailable: %+v", support)
	}
	prepare := prepareProductionEnvironment(servers, nil, load, &loginPath, nil)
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
	if support := servers.Support("sample.c"); !support.Available || loginPath.load() != baseDir {
		t.Fatalf("LSP server lost approved installation after foundation reload: %+v", support)
	}
}
