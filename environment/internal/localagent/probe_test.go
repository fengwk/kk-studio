package localagent

import (
	"context"
	"testing"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

type concurrentProbeHost struct {
	*startTestHost
	started chan string
	release chan struct{}
}

func (h *concurrentProbeHost) Probe(ctx context.Context, runtime string) (ProbeResult, error) {
	select {
	case h.started <- runtime:
	case <-ctx.Done():
		return ProbeResult{}, ctx.Err()
	}
	select {
	case <-h.release:
	case <-ctx.Done():
		return ProbeResult{}, ctx.Err()
	}
	return ProbeResult{Runtime: runtime, Installed: true, Supported: true, Version: "1.0"}, nil
}

func TestProbeRunsCatalogConcurrentlyAndPreservesOrder(t *testing.T) {
	host := &concurrentProbeHost{
		startTestHost: &startTestHost{},
		started:       make(chan string, len(runtimeIDs)),
		release:       make(chan struct{}),
	}
	service := startTestService(t, host, 1)
	released := false
	defer func() {
		if !released {
			close(host.release)
		}
	}()
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	reply := make(chan *p.LocalTurnResult, 1)
	go func() {
		reply <- service.Control(ctx, Route{}, &p.LocalTurnControl{
			TurnId:    uuid.New(),
			RequestId: "probe-all",
			Action: &p.LocalTurnControl_Probe{
				Probe: &p.LocalRuntimeProbe{Runtimes: append([]string(nil), runtimeIDs...)},
			},
		}, true)
	}()

	started := make(map[string]bool, len(runtimeIDs))
	for range runtimeIDs {
		select {
		case runtime := <-host.started:
			started[runtime] = true
		case <-ctx.Done():
			t.Fatal("probe did not start every runtime concurrently")
		}
	}
	close(host.release)
	released = true

	var result *p.LocalTurnResult
	select {
	case result = <-reply:
	case <-ctx.Done():
		t.Fatal("probe did not finish")
	}
	if result.ErrorCode != "" || len(result.Capabilities) != len(runtimeIDs) {
		t.Fatalf("probe result = %v", result)
	}
	for index, runtime := range runtimeIDs {
		if result.Capabilities[index].GetRuntime() != runtime || !started[runtime] {
			t.Fatalf("probe capability %d = %v, started = %v", index, result.Capabilities[index], started)
		}
	}
}

func TestProbeDefaultsToFullCatalogAndRejectsOverLimit(t *testing.T) {
	service := startTestService(t, &startTestHost{}, 1)
	defaultProbe := service.Control(t.Context(), Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "probe-default",
		Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{}},
	}, true)
	if defaultProbe.ErrorCode != "" || len(defaultProbe.Capabilities) != len(runtimeIDs) {
		t.Fatalf("default probe = %v", defaultProbe)
	}

	overLimit := append(append([]string(nil), runtimeIDs...), "claude")
	invalid := service.Control(t.Context(), Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "probe-over-limit",
		Action: &p.LocalTurnControl_Probe{
			Probe: &p.LocalRuntimeProbe{Runtimes: overLimit},
		},
	}, true)
	if invalid.ErrorCode != "INVALID_RUNTIME" {
		t.Fatalf("over-limit probe = %v", invalid)
	}
}
