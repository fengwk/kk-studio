package runtime

import (
	"context"
	"os"
	"path/filepath"
	"sync"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestEnvironmentConfigAppliesAndConfirmsFoundationConfig(t *testing.T) {
	initial := initialRuntimeConfig(t)
	preparer := &testConfigurationPreparer{}
	manager := newTestEnvironmentConfigRuntime(t, initial, preparer.prepare)
	defer manager.Close()

	result, err := manager.Submit(context.Background(), 1, initial.ProtocolConfiguration())
	if err != nil || result.Kind != ConfigApplied || result.Config.ConfigVersion != 1 {
		t.Fatalf("initial foundation configuration = %+v, %v", result, err)
	}
	result, err = manager.Submit(context.Background(), 1, initial.ProtocolConfiguration())
	if err != nil || result.Kind != ConfigConfirmed {
		t.Fatalf("identical configuration replay = %+v, %v", result, err)
	}
	preparer.mu.Lock()
	calls := len(preparer.previous)
	preparer.mu.Unlock()
	if calls != 1 {
		t.Fatalf("preparation calls after replay = %d, want 1", calls)
	}
	if manager.Current().ProxyURL != nil {
		t.Fatalf("foundation config unexpectedly contains capability settings: %+v", manager.Current())
	}
}

func TestEnvironmentConfigFailureDoesNotPublishCandidate(t *testing.T) {
	initial := initialRuntimeConfig(t)
	var reports int
	manager := newTestEnvironmentConfigRuntime(t, initial, func(context.Context, config.DaemonConfig, *config.DaemonConfig) (PreparedConfiguration, error) {
		return nil, &config.EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "bashExecutable"}
	}, func(err error) { reports++ })
	defer manager.Close()

	wire := initial.ProtocolConfiguration()
	result, err := manager.Submit(context.Background(), 2, wire)
	if err != nil || result.Kind != ConfigFailed || result.Code != "VALIDATION_FAILED" || result.Field != "bashExecutable" {
		t.Fatalf("rejected foundation configuration = %+v, %v", result, err)
	}
	if manager.Current().ConfigVersion != initial.ConfigVersion || manager.HasAppliedConfiguration() || reports != 1 {
		t.Fatalf("failed configuration changed state: current=%+v applied=%t reports=%d", manager.Current(), manager.HasAppliedConfiguration(), reports)
	}
}

func TestEnvironmentConfigRejectsSameVersionContentDrift(t *testing.T) {
	initial := initialRuntimeConfig(t)
	manager := newTestEnvironmentConfigRuntime(t, initial, (&testConfigurationPreparer{}).prepare)
	defer manager.Close()
	if result, err := manager.Submit(context.Background(), 1, initial.ProtocolConfiguration()); err != nil || result.Kind != ConfigApplied {
		t.Fatalf("initial apply = %+v, %v", result, err)
	}
	changed := changedConfiguration(initial, "http://different.example:8080")
	if _, err := manager.Submit(context.Background(), 1, changed); err == nil || err.Error() != "the same environment config version must not change its content" {
		t.Fatalf("same-version drift = %v", err)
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

func newTestEnvironmentConfigRuntime(t *testing.T, initial config.DaemonConfig, prepare ConfigurationPreparer, extras ...any) *EnvironmentConfigRuntime {
	t.Helper()
	var report func(error)
	var cache ConfigCacheWriter = &testCacheWriter{}
	for _, extra := range extras {
		switch candidate := extra.(type) {
		case func(error):
			report = candidate
		case ConfigCacheWriter:
			cache = candidate
		}
	}
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{Initial: initial, Cache: cache, Prepare: prepare, Status: NewStatusTracker(), Report: report})
	if err != nil {
		t.Fatal(err)
	}
	return manager
}

func initialRuntimeConfig(t *testing.T) config.DaemonConfig {
	t.Helper()
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	base, err := config.LoadCardConfig(dataDir, filepath.Dir(executable), testEnvironmentID, testDeploymentID, "https://card-origin.example", "test-key")
	if err != nil {
		t.Fatal(err)
	}
	bash := executable
	initial, err := config.BuildEnvironmentConfig(base, 1, &protocol.DaemonConfiguration{BashExecutable: &bash})
	if err != nil {
		t.Fatal(err)
	}
	return initial
}

func changedConfiguration(initial config.DaemonConfig, proxyURL string) *protocol.DaemonConfiguration {
	wire := initial.ProtocolConfiguration()
	wire.ProxyUrl = &proxyURL
	return wire
}
