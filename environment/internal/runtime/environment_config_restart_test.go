package runtime

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestStartupIgnoresUnrecognizedCacheAndFreshConfigReplacesIt(t *testing.T) {
	const environmentID = testEnvironmentID
	const origin, key = "https://studio.example", "key"
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	initial, err := config.LoadCardConfig(dataDir, distribution, environmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	unrecognized := `{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"7","configuration":{"proxyUrl":"http://cached-proxy.example:8080"},"daemonConfig":{"lsp":{}},"mcpServers":[{"command":"must-not-be-loaded"}]}`
	if err := native.WritePrivateFile(initial.ConfigPath, []byte(unrecognized)); err != nil {
		t.Fatal(err)
	}

	startup, err := config.LoadCardConfig(dataDir, distribution, environmentID, testDeploymentID, origin, key)
	if err != nil || startup.ConfigVersion != -1 || startup.ProxyURL != nil {
		t.Fatalf("unrecognized cache was not ignored at startup: %+v, %v", startup, err)
	}
	bash, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	proxy := "http://fresh-proxy.example:8080"
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: startup,
		Prepare: (&testConfigurationPreparer{}).prepare,
	})
	if err != nil {
		t.Fatal(err)
	}
	result, err := manager.Submit(context.Background(), 0, &protocol.DaemonConfiguration{BashExecutable: &bash, ProxyUrl: &proxy})
	if err != nil || result.Kind != ConfigApplied {
		manager.Close()
		t.Fatalf("fresh Studio configuration did not replace the cache: %+v, %v", result, err)
	}
	manager.Close()

	cached, err := os.ReadFile(startup.ConfigPath)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(cached), "daemonConfig") || strings.Contains(string(cached), "mcpServers") || strings.Contains(string(cached), "must-not-be-loaded") {
		t.Fatalf("unrecognized cache was not replaced: %s", cached)
	}
	if err := native.VerifyPrivateFile(startup.ConfigPath); err != nil {
		t.Fatalf("replacement cache lost private-file protections: %v", err)
	}
	reloaded, err := config.LoadCardConfig(dataDir, distribution, environmentID, testDeploymentID, origin, key)
	if err != nil || reloaded.ConfigVersion != 0 || reloaded.ProxyURL == nil || *reloaded.ProxyURL != proxy {
		t.Fatalf("fresh cache did not load after restart: %+v, %v", reloaded, err)
	}
}

func TestUnsafeCachePathDoesNotBlockConfigurationApply(t *testing.T) {
	const environmentID = testEnvironmentID
	const origin, key = "https://studio.example", "key"
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	base, err := config.LoadCardConfig(dataDir, distribution, environmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	targetDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(targetDir); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(targetDir, "target.json")
	const targetContents = "must remain untouched"
	if err := native.WritePrivateFile(target, []byte(targetContents)); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, base.ConfigPath); err != nil {
		const privilegeNotHeld = syscall.Errno(1314)
		if runtime.GOOS == "windows" && (errors.Is(err, os.ErrPermission) || errors.Is(err, privilegeNotHeld)) {
			t.Skipf("symlink creation requires additional privileges: %v", err)
		}
		t.Fatal(err)
	}

	initial, err := config.LoadCardConfig(dataDir, distribution, environmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	if !initial.SkipConfigCacheWrites {
		t.Fatal("untrusted cache path did not disable cache writes")
	}
	bash, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Prepare: (&testConfigurationPreparer{}).prepare,
	})
	if err != nil {
		t.Fatal(err)
	}
	result, err := manager.Submit(context.Background(), 0, &protocol.DaemonConfiguration{BashExecutable: &bash})
	manager.Close()
	if err != nil || result.Kind != ConfigApplied || !manager.HasAppliedConfiguration() {
		t.Fatalf("configuration apply failed for unsafe cache path: %+v, %v", result, err)
	}
	info, err := os.Lstat(base.ConfigPath)
	if err != nil || info.Mode()&os.ModeSymlink == 0 {
		t.Fatalf("unsafe cache path was unexpectedly replaced: %v", err)
	}
	contents, err := os.ReadFile(target)
	if err != nil || string(contents) != targetContents {
		t.Fatalf("symlink target was changed: %q, %v", contents, err)
	}
}

func TestEnvironmentConfigCachePersistsFoundationAndRestoresProxyOnRestart(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	base, err := config.LoadCardConfig(dataDir, distribution, testEnvironmentID, testDeploymentID, "https://studio.example", "key")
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
	reloaded, err := config.LoadCardConfig(dataDir, distribution, testEnvironmentID, testDeploymentID, "https://studio.example", "key")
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
	base, err := config.LoadCardConfig(dataDir, t.TempDir(), testEnvironmentID, testDeploymentID, "https://studio.example", "key")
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
