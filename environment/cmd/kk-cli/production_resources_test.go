package main

import (
	"context"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"google.golang.org/protobuf/proto"
)

// A broken login profile does not prevent startup; foundation and LSP capability updates remain independent.
func TestProductionStartupRecoversFromLoginEnvironmentFailure(t *testing.T) {
	ctx := context.Background()
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", "")
	dir := filepath.Join(t.TempDir(), "daemon")
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		t.Fatal(err)
	}
	initial := config.DaemonConfig{
		EnvironmentID: e2eEnvironmentID, ConfigPath: filepath.Join(dir, "daemon.json"), DataDir: dir,
		BashExecutableSetting: &executable,
	}
	attempts := 0
	load := func(context.Context, string) ([]string, error) {
		attempts++
		if attempts <= 2 {
			return nil, errors.New("sample Bash login environment: missing output marker")
		}
		return []string{"PATH=" + filepath.Dir(executable)}, nil
	}
	var runErr error
	var loginPath localAgentPath
	mcpManager := hostmcp.New(ctx, nil, loginTestSupervisor(t))
	mcpManager.SetAuthority(func() hostmcp.AuthorityStatus {
		return hostmcp.AuthorityStatus{Ready: true, Changed: make(chan struct{})}
	})
	defer mcpManager.Close()
	facade, cleanupLSP, err := startLanguageServers(ctx, &initial, nil, load, &loginPath, &runErr, mcpManager)
	if err != nil {
		t.Fatalf("startup did not tolerate a failed login sample: %v", err)
	}
	defer func() {
		cleanupLSP()
		if runErr != nil {
			t.Error(runErr)
		}
	}()
	if facade.Support("test.cached").Available {
		t.Fatal("LSP capability must start unconfigured")
	}
	mcpExecutable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	mcpManager.Publish([]*protocol.McpServer{{
		Id: "fixture",
		Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{
			Command: []string{mcpExecutable, "-test.run=^TestCapabilityConfigMCPServer$"},
			Env:     map[string]string{capabilityConfigMCPFixtureEnv: "1"},
		}},
	}})
	if _, err := mcpManager.HandleAuthorized(ctx, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"fixture"}}, func(context.Context) error { return nil }); !errors.Is(err, executionipc.ErrUnavailable) {
		t.Fatalf("MCP before login environment sample = %v, want unavailable", err)
	}
	networks, cleanupNetworks, err := startNetworks(initial, &runErr)
	if err != nil {
		t.Fatal(err)
	}
	defer cleanupNetworks()
	lspSettings := &lspConfigurationState{}
	manager, err := startEnvironmentConfig(initial, facade, networks, load, &loginPath, lspSettings, mcpManager)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	snapshot := &protocol.DaemonConfiguration{
		BashExecutable: &executable,
	}
	result, err := manager.Submit(ctx, 1, snapshot)
	if err != nil || result.Kind != daemonruntime.ConfigFailed || result.Code != "VALIDATION_FAILED" {
		t.Fatalf("failed sample was not reported as a configuration failure: %v, %v", result.Kind, err)
	}
	if facade.Support("test.sampled").Available || loginPath.load() != "" {
		t.Fatal("failed application enabled LSP or published a LocalAgent PATH")
	}
	result, err = manager.Submit(ctx, 2, snapshot)
	if err != nil || result.Kind != daemonruntime.ConfigApplied || facade.Support("test.sampled").Available {
		t.Fatalf("successful foundation re-sample unexpectedly changed LSP: %v, %v", result.Kind, err)
	}
	if _, err := mcpManager.HandleAuthorized(ctx, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"fixture"}}, func(context.Context) error { return nil }); err != nil {
		t.Fatalf("MCP did not recover after login environment succeeded: %v", err)
	}
	payload, err := proto.Marshal(&protocol.LspConfiguration{Servers: []*protocol.LspServer{{Id: "sampled", Command: []string{filepath.Base(executable)}, Extensions: []string{".sampled"}}}})
	if err != nil {
		t.Fatal(err)
	}
	applier := &capabilityConfigurationApplier{}
	if code, field := configureLSP(ctx, 2, payload, applier, lspSettings, facade, manager.AwaitSettled, load, &loginPath); code != "" || field != "" {
		t.Fatalf("independent LSP configuration = %q %q", code, field)
	}
	if !facade.Support("test.sampled").Available {
		t.Fatal("LSP capability configuration did not enable the configured server")
	}
	// LocalAgent consumes the published login PATH after the foundation sample.
	if loginPath.load() != filepath.Dir(executable) {
		t.Fatal("successful re-sample did not publish PATH for LocalAgent")
	}
}

// Prepares resource candidates only when their applied configuration changes.
func TestProductionEnvironmentPreparationUsesResourceDeltas(t *testing.T) {
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	server := config.LSPServerConfig{ID: "text", Command: []string{executable}, Extensions: []string{".txt"}}
	proxyA, proxyB := "http://127.0.0.1:8081", "http://127.0.0.1:8082"
	previous := config.DaemonConfig{BashExecutable: &executable, ProxyURL: &proxyA}
	lspSettings := &lspConfigurationState{servers: []config.LSPServerConfig{server}}
	environment := []string{"KK_SAMPLE=initial"}
	load := func(context.Context, string) ([]string, error) { return environment, nil }
	if _, err := prepareLoginEnvironment(context.Background(), &previous, load); err != nil {
		t.Fatal(err)
	}
	candidate := cloneProductionConfig(previous)
	facade := lsp.NewFacade(nil, lsp.PoolOptions{})
	initialNetwork := networkForTest(t, proxyA)
	networks := newNetworkRuntimeStore(initialNetwork)
	defer func() {
		if err := networks.close(); err != nil {
			t.Errorf("close network store: %v", err)
		}
	}()
	prepare := prepareProductionEnvironment(facade, networks, load, new(localAgentPath), lspSettings, nil)

	prepared, err := prepare(context.Background(), candidate, &previous)
	if err != nil {
		t.Fatal(err)
	}
	noChange := unwrappedPreparedEnvironment(prepared)
	if noChange.network != nil || noChange.lsp != nil {
		t.Fatalf("unchanged resource candidates = network %t, LSP %t", noChange.network != nil, noChange.lsp != nil)
	}
	if err := prepared.Retire(); err != nil {
		t.Fatal(err)
	}

	bash := filepath.Join(t.TempDir(), filepath.Base(executable))
	if err := os.WriteFile(bash, []byte("fixture"), 0700); err != nil {
		t.Fatal(err)
	}
	bashOnly := cloneProductionConfig(previous)
	bashOnly.BashExecutable = &bash
	prepared, err = prepare(context.Background(), bashOnly, &previous)
	if err != nil {
		t.Fatal(err)
	}
	bashChange := unwrappedPreparedEnvironment(prepared)
	if bashChange.network != nil || bashChange.lsp == nil {
		t.Fatalf("bash-only candidates = network %t, LSP %t", bashChange.network != nil, bashChange.lsp != nil)
	}

	if err := prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	environment = []string{"KK_SAMPLE=changed"}
	prepared, err = prepare(context.Background(), candidate, &previous)
	if err != nil {
		t.Fatal(err)
	}
	envChange := unwrappedPreparedEnvironment(prepared)
	if envChange.network != nil || envChange.lsp == nil {
		t.Fatal("login environment change did not rebuild only LSP")
	}
	if err := prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	environment = []string{"KK_SAMPLE=initial"}

	candidate.ProxyURL = &proxyB
	prepared, err = prepare(context.Background(), candidate, &previous)
	if err != nil {
		t.Fatal(err)
	}
	proxyChange := unwrappedPreparedEnvironment(prepared)
	if proxyChange.network == nil || proxyChange.lsp != nil {
		t.Fatalf("proxy-only candidates = network %t, LSP %t", proxyChange.network != nil, proxyChange.lsp != nil)
	}
	if err := prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	if err := proxyChange.network.WithResponse(context.Background(), networkTestRequest(t), func(*http.Response) error { return nil }); err == nil || err.Error() != "outbound network is closed" {
		t.Fatalf("retired proxy candidate exchange error = %v", err)
	}

	// Capability changes are independent from foundation resource preparation.
	candidate = cloneProductionConfig(previous)
	lspSettings.mu.Lock()
	lspSettings.servers = []config.LSPServerConfig{{ID: "text", Command: []string{executable}, Extensions: []string{".md"}}}
	lspSettings.mu.Unlock()
	prepared, err = prepare(context.Background(), candidate, &previous)
	if err != nil {
		t.Fatal(err)
	}
	lspOnly := unwrappedPreparedEnvironment(prepared)
	if lspOnly.network != nil || lspOnly.lsp != nil {
		t.Fatalf("foundation preparation responded to capability-only settings: network %t, LSP %t", lspOnly.network != nil, lspOnly.lsp != nil)
	}

	current, release, err := networks.acquire()
	if err != nil {
		t.Fatal(err)
	}
	defer release()
	if current != initialNetwork {
		t.Fatal("capability-only configuration changed the foundation network")
	}
	if err := prepared.Retire(); err != nil {
		t.Fatal(err)
	}
}

func unwrappedPreparedEnvironment(prepared daemonruntime.PreparedConfiguration) *preparedEnvironment {
	return prepared.(*lspStatePrepared).prepared.(*preparedEnvironment)
}

// Publishes changed resource generations and retires the previous network after leases drain.
func TestProductionEnvironmentPublishesAndRetiresNetworkCandidate(t *testing.T) {
	proxyA, proxyB := "http://127.0.0.1:8081", "http://127.0.0.1:8082"
	initial := networkForTest(t, proxyA)
	networks := newNetworkRuntimeStore(initial)
	defer func() {
		if err := networks.close(); err != nil {
			t.Errorf("close network store: %v", err)
		}
	}()
	previous, releasePrevious, err := networks.acquire()
	if err != nil {
		t.Fatal(err)
	}
	if previous != initial {
		releasePrevious()
		t.Fatal("initial network is not current")
	}
	candidate := networkForTest(t, proxyB)
	prepared := &preparedEnvironment{networks: networks, network: candidate}
	cleanup, err := prepared.Publish()
	if err != nil {
		releasePrevious()
		t.Fatal(err)
	}
	current, releaseCurrent, err := networks.acquire()
	if err != nil {
		releasePrevious()
		t.Fatal(err)
	}
	if current != candidate {
		releaseCurrent()
		releasePrevious()
		t.Fatal("published network candidate is not current")
	}
	releaseCurrent()
	cleanupDone := make(chan error, 1)
	go func() { cleanupDone <- cleanup() }()
	select {
	case err := <-cleanupDone:
		releasePrevious()
		t.Fatalf("previous generation cleanup finished before active lease drained: %v", err)
	case <-time.After(20 * time.Millisecond):
	}
	releasePrevious()
	select {
	case err := <-cleanupDone:
		if err != nil {
			t.Fatalf("retire previous network: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("previous network did not retire after lease release")
	}
	if err := initial.WithResponse(context.Background(), networkTestRequest(t), func(*http.Response) error { return nil }); err == nil || err.Error() != "outbound network is closed" {
		t.Fatalf("previous network exchange error = %v", err)
	}
}

func networkTestRequest(t *testing.T) *http.Request {
	t.Helper()
	request, err := http.NewRequest(http.MethodGet, "http://127.0.0.1:1", nil)
	if err != nil {
		t.Fatal(err)
	}
	return request
}

func cloneProductionConfig(value config.DaemonConfig) config.DaemonConfig {
	value.BashExecutable = cloneProductionString(value.BashExecutable)
	value.ProxyURL = cloneProductionString(value.ProxyURL)
	return value
}

func cloneProductionString(value *string) *string {
	if value == nil {
		return nil
	}
	copy := *value
	return &copy
}
