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
