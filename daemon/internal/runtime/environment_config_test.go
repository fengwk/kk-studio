package runtime

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/proto"
)

// Passes nil as the preparation predecessor until the first cache candidate is applied.
func TestEnvironmentConfigInitialPreparationUsesNilPrevious(t *testing.T) {
	initial := initialRuntimeConfig()
	preparer := &testConfigurationPreparer{}
	manager := newTestEnvironmentConfigRuntime(t, initial, preparer.prepare, &testCacheWriter{})
	result, err := manager.Submit(context.Background(), initial.ConfigVersion, initial.ConfigurationSnapshot())
	if err != nil || result.Kind != ConfigApplied {
		t.Fatalf("initial submission = %+v, %v", result, err)
	}
	preparer.mu.Lock()
	defer preparer.mu.Unlock()
	if len(preparer.previous) != 1 || preparer.previous[0] != nil {
		t.Fatalf("initial preparation previous snapshots = %+v, want one nil", preparer.previous)
	}
}

// Platform snapshots confirm the startup cache despite protobuf presence differences.
func TestEnvironmentConfigTreatsEmptyLSPRepresentationsAsSameContent(t *testing.T) {
	t.Run("empty LSP block with nullable proxy", func(t *testing.T) {
		initial := initialRuntimeConfig()
		initial, err := config.BuildEnvironmentConfig(initial, initial.ConfigVersion, &protocol.DaemonConfiguration{BashExecutable: cloneConfigString(initial.BashExecutableSetting)})
		if err != nil {
			t.Fatal(err)
		}
		manager := newTestEnvironmentConfigRuntime(t, initial, (&testConfigurationPreparer{}).prepare, &testCacheWriter{})
		cachedResult, err := manager.Submit(context.Background(), initial.ConfigVersion, initial.ConfigurationSnapshot())
		if err != nil || cachedResult.Kind != ConfigApplied {
			t.Fatalf("startup cache snapshot = %+v, %v", cachedResult, err)
		}
		platformSnapshot := &protocol.DaemonConfiguration{
			BashExecutable: cloneConfigString(initial.BashExecutableSetting),
			Lsp:            &protocol.LspConfiguration{},
		}
		result, err := manager.Submit(context.Background(), initial.ConfigVersion, platformSnapshot)
		if err != nil || result.Kind != ConfigConfirmed {
			t.Fatalf("same-version platform snapshot = %+v, %v", result, err)
		}
		result, err = manager.Submit(context.Background(), initial.ConfigVersion, platformSnapshot)
		if err != nil || result.Kind != ConfigConfirmed {
			t.Fatalf("repeated same-version platform snapshot = %+v, %v", result, err)
		}
	})

	t.Run("LSP entries with empty repeated lists", func(t *testing.T) {
		initial := initialRuntimeConfig()
		wire := &protocol.DaemonConfiguration{
			BashExecutable: cloneConfigString(initial.BashExecutableSetting),
			Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
				Id: "go", Command: append([]string(nil), initial.LSP[0].Command...), Extensions: []string{".go"},
			}}},
		}
		initial, err := config.BuildEnvironmentConfig(initial, initial.ConfigVersion, wire)
		if err != nil {
			t.Fatal(err)
		}
		manager := newTestEnvironmentConfigRuntime(t, initial, (&testConfigurationPreparer{}).prepare, &testCacheWriter{})
		cachedResult, err := manager.Submit(context.Background(), initial.ConfigVersion, initial.ConfigurationSnapshot())
		if err != nil || cachedResult.Kind != ConfigApplied {
			t.Fatalf("startup cache snapshot = %+v, %v", cachedResult, err)
		}
		platformSnapshot := &protocol.DaemonConfiguration{
			BashExecutable: cloneConfigString(initial.BashExecutableSetting),
			Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
				Id: "go", Command: append([]string(nil), initial.LSP[0].Command...), Extensions: []string{".go"}, RootMarkers: []string{}, FirstMatchMarkers: []string{},
			}}},
		}
		result, err := manager.Submit(context.Background(), initial.ConfigVersion, platformSnapshot)
		if err != nil || result.Kind != ConfigConfirmed {
			t.Fatalf("same-version platform snapshot with LSP entry = %+v, %v", result, err)
		}
		result, err = manager.Submit(context.Background(), initial.ConfigVersion, platformSnapshot)
		if err != nil || result.Kind != ConfigConfirmed {
			t.Fatalf("repeated same-version platform snapshot with LSP entry = %+v, %v", result, err)
		}
	})
}

// A newer version with the same content still prepares resources; replays do not.
func TestEnvironmentConfigSameContentPreparesEachNewVersion(t *testing.T) {
	initial := initialRuntimeConfig()
	preparer, cache := &testConfigurationPreparer{}, &testCacheWriter{}
	manager := newTestEnvironmentConfigRuntime(t, initial, preparer.prepare, cache)
	if result, err := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot()); err != nil || result.Kind != ConfigApplied {
		t.Fatalf("initial apply = %+v, %v", result, err)
	}
	if result, err := manager.Submit(context.Background(), 2, initial.ConfigurationSnapshot()); err != nil || result.Kind != ConfigApplied {
		t.Fatalf("version advance = %+v, %v", result, err)
	}
	preparer.mu.Lock()
	prepareCalls := len(preparer.previous)
	preparer.mu.Unlock()
	cache.mu.Lock()
	writes := len(cache.writes)
	cache.mu.Unlock()
	if prepareCalls != 2 || writes != 2 || manager.Current().ConfigVersion != 2 {
		t.Fatalf("prepares=%d writes=%d currentVersion=%d", prepareCalls, writes, manager.Current().ConfigVersion)
	}
	if result, err := manager.Submit(context.Background(), 2, initial.ConfigurationSnapshot()); err != nil || result.Kind != ConfigConfirmed {
		t.Fatalf("same-version confirmation = %+v, %v", result, err)
	}
	if result, err := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot()); err != nil || result.Kind != ConfigStale {
		t.Fatalf("stale version = %+v, %v", result, err)
	}
	if _, err := manager.Submit(context.Background(), 2, changedConfiguration(initial, "http://proxy-drift.example:8080")); err == nil || err.Error() != "the same environment config version must not change its content" {
		t.Fatalf("same-version content drift error = %v", err)
	}
}

// Applies authenticated MCP data omitted from the bootstrap cache without persisting its credentials.
func TestEnvironmentConfigSameVersionBootstrapAppliesMCPWithoutCachingSecrets(t *testing.T) {
	initial := initialRuntimeConfig()
	cache := &testCacheWriter{}
	var published []*protocol.DaemonConfiguration
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Cache:   cache,
		Prepare: (&testConfigurationPreparer{}).prepare,
		Status:  NewStatusTracker(),
		PublishMCP: func(servers []*protocol.McpServer) {
			published = append(published, proto.Clone(&protocol.DaemonConfiguration{McpServers: servers}).(*protocol.DaemonConfiguration))
		},
	})
	if err != nil {
		t.Fatal(err)
	}

	// The restart cache has the same version but intentionally has no MCP fields.
	bootstrap := initial.ConfigurationSnapshot()
	if len(bootstrap.GetMcpServers()) != 0 {
		t.Fatalf("bootstrap configuration unexpectedly contains MCP servers: %+v", bootstrap.GetMcpServers())
	}
	const secret = "mcp-test-secret-do-not-cache"
	authenticated := proto.Clone(bootstrap).(*protocol.DaemonConfiguration)
	authenticated.McpServers = []*protocol.McpServer{{
		Id: "private-tools",
		Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{
			Url:     "https://mcp.example/tools",
			Headers: map[string]string{"Authorization": "Bearer " + secret},
		}},
	}}
	wantMCP := proto.Clone(authenticated).(*protocol.DaemonConfiguration)

	result, err := manager.Submit(context.Background(), initial.ConfigVersion, authenticated)
	if err != nil || result.Kind != ConfigApplied {
		t.Fatalf("same-version authenticated MCP configuration = %+v, %v", result, err)
	}
	if len(published) != 1 || !proto.Equal(published[0], &protocol.DaemonConfiguration{McpServers: wantMCP.GetMcpServers()}) {
		t.Fatal("published MCP configuration did not match the authenticated snapshot")
	}

	cache.mu.Lock()
	if len(cache.writes) != 1 {
		cache.mu.Unlock()
		t.Fatalf("cache writes = %d, want 1", len(cache.writes))
	}
	cacheBytes := append([]byte(nil), cache.writes[0]...)
	cache.mu.Unlock()
	if bytes.Contains(cacheBytes, []byte(secret)) || bytes.Contains(cacheBytes, []byte("mcpServers")) {
		t.Fatal("bootstrap cache contains MCP configuration or its secret")
	}

	result, err = manager.Submit(context.Background(), initial.ConfigVersion, authenticated)
	if err != nil || result.Kind != ConfigConfirmed {
		t.Fatalf("same-version MCP confirmation = %+v, %v", result, err)
	}
	if len(published) != 1 {
		t.Fatalf("PublishMCP calls after confirmation = %d, want 1", len(published))
	}

	changed := proto.Clone(authenticated).(*protocol.DaemonConfiguration)
	changed.McpServers[0].GetHttp().Headers["Authorization"] = "Bearer changed-mcp-test-secret"
	if _, err := manager.Submit(context.Background(), initial.ConfigVersion, changed); err == nil {
		t.Fatal("same-version MCP secret change was accepted")
	}
	if len(published) != 1 {
		t.Fatalf("PublishMCP calls after rejected secret change = %d, want 1", len(published))
	}
}

// Merges concurrent first-version work and retains only the highest pending snapshot.
func TestEnvironmentConfigInitialQueueKeepsHighestPendingVersion(t *testing.T) {
	initial := initialRuntimeConfig()
	started, release := make(chan struct{}), make(chan struct{})
	var mu sync.Mutex
	var preparedVersions []int64
	prepare := func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (PreparedConfiguration, error) {
		mu.Lock()
		preparedVersions = append(preparedVersions, candidate.ConfigVersion)
		mu.Unlock()
		if candidate.ConfigVersion == 1 {
			close(started)
			<-release
		}
		return &testPreparedConfiguration{config: candidate}, nil
	}
	manager := newTestEnvironmentConfigRuntime(t, initial, prepare, &testCacheWriter{})
	firstDone := make(chan ConfigApplyResult, 1)
	go func() {
		result, _ := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot())
		firstDone <- result
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("first configuration preparation did not start")
	}
	sameVersionDone := make(chan ConfigApplyResult, 1)
	go func() {
		result, _ := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot())
		sameVersionDone <- result
	}()
	secondDone := make(chan ConfigApplyResult, 1)
	go func() {
		result, _ := manager.Submit(context.Background(), 2, changedConfiguration(initial, "http://proxy-v2.example:8080"))
		secondDone <- result
	}()
	waitForPendingVersion(t, manager, 2)
	thirdDone := make(chan ConfigApplyResult, 1)
	go func() {
		result, _ := manager.Submit(context.Background(), 3, changedConfiguration(initial, "http://proxy-v3.example:8080"))
		thirdDone <- result
	}()
	waitForPendingVersion(t, manager, 3)
	close(release)
	for _, done := range []<-chan ConfigApplyResult{firstDone, sameVersionDone, secondDone, thirdDone} {
		select {
		case result := <-done:
			if result.Kind != ConfigApplied {
				t.Fatalf("coalesced configuration result = %+v", result)
			}
		case <-time.After(time.Second):
			t.Fatal("coalesced configuration request did not settle")
		}
	}
	mu.Lock()
	gotVersions := append([]int64(nil), preparedVersions...)
	mu.Unlock()
	if len(gotVersions) != 2 || gotVersions[0] != 1 || gotVersions[1] != 3 {
		t.Fatalf("prepared versions=%v, want [1 3]", gotVersions)
	}
	if manager.Current().ConfigVersion != 3 {
		t.Fatalf("current config version=%d, want 3", manager.Current().ConfigVersion)
	}
}

// Retains the applied snapshot after validation failure and records a repairable configuration error.
func TestEnvironmentConfigValidationFailureKeepsCurrentSnapshot(t *testing.T) {
	initial := initialRuntimeConfig()
	manager := newTestEnvironmentConfigRuntime(t, initial, (&testConfigurationPreparer{}).prepare, &testCacheWriter{})
	if result, err := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot()); err != nil || result.Kind != ConfigApplied {
		t.Fatalf("initial apply = %+v, %v", result, err)
	}
	invalid := initial.ConfigurationSnapshot()
	invalid.BashExecutable = stringPtr(" ")
	result, err := manager.Submit(context.Background(), 2, invalid)
	if err != nil || result.Kind != ConfigFailed || result.Code != "VALIDATION_FAILED" || result.Field != "bashExecutable" {
		t.Fatalf("invalid candidate = %+v, %v", result, err)
	}
	if manager.Current().ConfigVersion != 1 {
		t.Fatalf("failed candidate changed current version to %d", manager.Current().ConfigVersion)
	}
	failure, ok := manager.options.Status.ConfigurationError()
	if !ok || failure.Version != 2 || failure.Field != "bashExecutable" {
		t.Fatalf("configuration status error = %+v, present=%t", failure, ok)
	}
}

// Retires prepared resources when the preparation result carries a different version.
func TestEnvironmentConfigPreparedVersionMismatchRetiresCandidate(t *testing.T) {
	initial := initialRuntimeConfig()
	candidate := initial
	candidate.ConfigVersion = 99
	prepared := &testPreparedConfiguration{config: candidate}
	manager := newTestEnvironmentConfigRuntime(t, initial, func(_ context.Context, _ config.DaemonConfig, _ *config.DaemonConfig) (PreparedConfiguration, error) {
		return prepared, nil
	}, &testCacheWriter{})
	result, err := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot())
	if err != nil || result.Kind != ConfigFailed || result.Code != "VALIDATION_FAILED" || result.Field != "" {
		t.Fatalf("mismatched prepared version = %+v, %v", result, err)
	}
	if prepared.publishCalls != 0 || prepared.retireCalls != 1 || manager.HasAppliedConfiguration() {
		t.Fatalf("published=%d retired=%d initialized=%t", prepared.publishCalls, prepared.retireCalls, manager.HasAppliedConfiguration())
	}
}

// Does not publish a prepared candidate if private cache persistence fails.
func TestEnvironmentConfigPersistenceFailureRetiresCandidate(t *testing.T) {
	initial := initialRuntimeConfig()
	prepared := &testPreparedConfiguration{config: initial}
	preparer := &testConfigurationPreparer{prepared: prepared}
	cache := &testCacheWriter{err: errors.New("disk unavailable")}
	manager := newTestEnvironmentConfigRuntime(t, initial, preparer.prepare, cache)
	result, err := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot())
	if err != nil || result.Kind != ConfigFailed || result.Code != "PERSIST_FAILED" {
		t.Fatalf("cache failure = %+v, %v", result, err)
	}
	if prepared.publishCalls != 0 || prepared.retireCalls != 1 || manager.HasAppliedConfiguration() {
		t.Fatalf("published=%d retired=%d initialized=%t", prepared.publishCalls, prepared.retireCalls, manager.HasAppliedConfiguration())
	}
}

// Make close wait for active preparation and reject work that has not started.
func TestEnvironmentConfigCloseWaitsAndRejectsPendingWork(t *testing.T) {
	initial := initialRuntimeConfig()
	release, started := make(chan struct{}), make(chan struct{})
	prepared := &testPreparedConfiguration{config: initial}
	preparer := &testConfigurationPreparer{started: started, release: release, prepared: prepared}
	manager := newTestEnvironmentConfigRuntime(t, initial, preparer.prepare, &testCacheWriter{})
	applyDone := make(chan ConfigApplyResult, 1)
	go func() {
		result, _ := manager.Submit(context.Background(), 1, initial.ConfigurationSnapshot())
		applyDone <- result
	}()
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("candidate preparation did not start")
	}
	closeDone := make(chan struct{})
	go func() { manager.Close(); close(closeDone) }()
	waitUntilClosed(t, manager)
	select {
	case <-closeDone:
		t.Fatal("close returned before active preparation settled")
	default:
	}
	result, err := manager.Submit(context.Background(), 2, initial.ConfigurationSnapshot())
	if err != nil || result.Kind != ConfigFatal || result.Message != "configuration runtime is closed" {
		t.Fatalf("submission after close = %+v, %v", result, err)
	}
	close(release)
	select {
	case result := <-applyDone:
		if result.Kind != ConfigFatal || result.Message != "configuration runtime is closed" {
			t.Fatalf("active candidate after close = %+v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("active submission did not settle after release")
	}
	if prepared.publishCalls != 0 || prepared.retireCalls != 1 || manager.HasAppliedConfiguration() {
		t.Fatalf("closed candidate published=%d retired=%d initialized=%t", prepared.publishCalls, prepared.retireCalls, manager.HasAppliedConfiguration())
	}
	select {
	case <-closeDone:
	case <-time.After(time.Second):
		t.Fatal("close did not wait for active candidate to converge")
	}
}

type testCacheWriter struct {
	mu     sync.Mutex
	writes [][]byte
	err    error
}

func (w *testCacheWriter) WritePrivateAtomic(_ context.Context, _ string, data []byte) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.writes = append(w.writes, append([]byte(nil), data...))
	return w.err
}

type testConfigurationPreparer struct {
	mu       sync.Mutex
	previous []*config.DaemonConfig
	prepared *testPreparedConfiguration
	started  chan struct{}
	release  chan struct{}
}

func (p *testConfigurationPreparer) prepare(ctx context.Context, candidate config.DaemonConfig, previous *config.DaemonConfig) (PreparedConfiguration, error) {
	p.mu.Lock()
	if previous == nil {
		p.previous = append(p.previous, nil)
	} else {
		copy := cloneDaemonConfig(*previous)
		p.previous = append(p.previous, &copy)
	}
	prepared := p.prepared
	if prepared == nil {
		prepared = &testPreparedConfiguration{config: candidate}
	}
	started, release := p.started, p.release
	p.mu.Unlock()
	if started != nil {
		close(started)
	}
	if release != nil {
		select {
		case <-release:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	return prepared, nil
}

type testPreparedConfiguration struct {
	config       config.DaemonConfig
	publishCalls int
	retireCalls  int
	publishErr   error
	retireErr    error
	cleanup      func() error
}

func (p *testPreparedConfiguration) Config() config.DaemonConfig { return cloneDaemonConfig(p.config) }
func (p *testPreparedConfiguration) Publish() (func() error, error) {
	p.publishCalls++
	return p.cleanup, p.publishErr
}
func (p *testPreparedConfiguration) Retire() error {
	p.retireCalls++
	return p.retireErr
}

func newTestEnvironmentConfigRuntime(t *testing.T, initial config.DaemonConfig, prepare ConfigurationPreparer, cache ConfigCacheWriter) *EnvironmentConfigRuntime {
	t.Helper()
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Cache:   cache,
		Prepare: prepare,
		Status:  NewStatusTracker(),
	})
	if err != nil {
		t.Fatal(err)
	}
	return manager
}

func initialRuntimeConfig() config.DaemonConfig {
	lspExecutable, err := os.Executable()
	if err != nil {
		panic(err)
	}
	dataDir, err := os.MkdirTemp("", "kk-studio-runtime-config-test-")
	if err != nil {
		panic(err)
	}
	base, err := config.LoadCardConfig(dataDir, filepath.Dir(lspExecutable), "env", "https://card-origin.example", "test-key")
	if removeErr := os.RemoveAll(dataDir); removeErr != nil {
		panic(removeErr)
	}
	if err != nil {
		panic(err)
	}
	bash := lspExecutable
	wire := &protocol.DaemonConfiguration{
		BashExecutable: &bash,
		Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
			Id: "go", Command: []string{lspExecutable}, Extensions: []string{".go"},
		}}},
	}
	initial, err := config.BuildEnvironmentConfig(base, 1, wire)
	if err != nil {
		panic(err)
	}
	return initial
}

func changedConfiguration(initial config.DaemonConfig, proxyURL string) *protocol.DaemonConfiguration {
	wire := initial.ConfigurationSnapshot()
	wire.ProxyUrl = &proxyURL
	return wire
}

func waitForPendingVersion(t *testing.T, manager *EnvironmentConfigRuntime, version int64) {
	t.Helper()
	deadline := time.After(time.Second)
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	for {
		manager.mu.Lock()
		pending := manager.pending
		matched := pending != nil && pending.version == version
		manager.mu.Unlock()
		if matched {
			return
		}
		select {
		case <-deadline:
			t.Fatalf("pending version %d was not queued", version)
		case <-ticker.C:
		}
	}
}

func waitUntilClosed(t *testing.T, manager *EnvironmentConfigRuntime) {
	t.Helper()
	deadline := time.After(time.Second)
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	for {
		manager.mu.Lock()
		closed := manager.closed
		manager.mu.Unlock()
		if closed {
			return
		}
		select {
		case <-deadline:
			t.Fatal("configuration runtime close did not begin")
		case <-ticker.C:
		}
	}
}
