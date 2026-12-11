package runtime

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

func TestEnvironmentConfigCachePersistsFoundationAndRestoresProxyOnRestart(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	base, err := config.LoadCardConfig(dataDir, distribution, "123e4567-e89b-42d3-a456-426614174000", "https://studio.example", "key")
	if err != nil {
		t.Fatal(err)
	}
	bash, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	proxy := "http://proxy.example:8080"
	wire := &protocol.DaemonConfiguration{BashExecutable: &bash, ProxyUrl: &proxy}
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{Initial: base, Prepare: (&testConfigurationPreparer{}).prepare})
	if err != nil {
		t.Fatal(err)
	}
	result, err := manager.Submit(context.Background(), 1, wire)
	if err != nil || result.Kind != ConfigApplied {
		t.Fatalf("apply foundation config = %+v, %v", result, err)
	}
	manager.Close()

	cache, err := os.ReadFile(base.ConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(cache), "mcp") || strings.Contains(string(cache), "lsp") || strings.Contains(string(cache), "localAgent") {
		t.Fatalf("capability configuration was persisted: %s", cache)
	}
	reloaded, err := config.LoadCardConfig(dataDir, distribution, "123e4567-e89b-42d3-a456-426614174000", "https://studio.example", "key")
	if err != nil {
		t.Fatal(err)
	}
	if reloaded.ConfigVersion != 1 || reloaded.ProxyURL == nil || *reloaded.ProxyURL != proxy {
		t.Fatalf("foundation cache did not restore proxy: %+v", reloaded)
	}
}

func TestEnvironmentConfigPersistenceFailureDoesNotPublish(t *testing.T) {
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	base, err := config.LoadCardConfig(dataDir, t.TempDir(), "123e4567-e89b-42d3-a456-426614174000", "https://studio.example", "key")
	if err != nil {
		t.Fatal(err)
	}
	var prepared *testPreparedConfiguration
	writer := &testCacheWriter{err: os.ErrPermission}
	manager := newTestEnvironmentConfigRuntime(t, base, func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (PreparedConfiguration, error) {
		prepared = &testPreparedConfiguration{config: candidate}
		return prepared, nil
	}, writer)
	defer manager.Close()
	bash, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	result, err := manager.Submit(context.Background(), 1, &protocol.DaemonConfiguration{BashExecutable: &bash})
	if err != nil || result.Kind != ConfigFailed || result.Code != "PERSIST_FAILED" {
		t.Fatalf("cache failure result = %+v, %v", result, err)
	}
	if prepared.publishCalls != 0 || prepared.retireCalls != 1 || manager.HasAppliedConfiguration() {
		t.Fatalf("persistence failure published candidate: prepared=%+v applied=%t", prepared, manager.HasAppliedConfiguration())
	}
	if !filepath.IsAbs(base.ConfigPath) {
		t.Fatalf("configuration cache path is not absolute: %q", base.ConfigPath)
	}
}
