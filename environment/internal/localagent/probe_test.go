package localagent

import (
	"context"
	"errors"
	"testing"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestProbeDefaultsToFullCatalogAndRejectsOverLimit(t *testing.T) {
	service := startTestService(t, &startTestHost{}, 1)
	defaultProbe := service.Control(t.Context(), Route{}, &p.LocalTurnControl{
		RequestId: "probe-default",
		Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{}},
	}, true)
	if defaultProbe.ErrorCode != "" || defaultProbe.RunId != nil || defaultProbe.ExecutionId != nil || defaultProbe.RequestId != "probe-default" || len(defaultProbe.Capabilities) != len(runtimeIDs) {
		t.Fatalf("default probe = %v", defaultProbe)
	}

	overLimit := append(append([]string(nil), runtimeIDs...), "claude")
	invalid := service.Control(t.Context(), Route{}, &p.LocalTurnControl{
		RequestId: "probe-over-limit",
		Action: &p.LocalTurnControl_Probe{
			Probe: &p.LocalRuntimeProbe{Runtimes: overLimit},
		},
	}, true)
	if invalid.ErrorCode != "INVALID_RUNTIME" {
		t.Fatalf("over-limit probe = %v", invalid)
	}
}

func TestProbeSingleRuntimeFailureUsesTheBatchProbeFailedFact(t *testing.T) {
	service := startTestService(t, &runtimeTestHost{probe: func(context.Context, string) (ProbeResult, error) {
		return ProbeResult{}, errors.New("probe timed out")
	}}, 1)
	result := service.Control(t.Context(), Route{}, &p.LocalTurnControl{
		RequestId: "probe-single-failed",
		Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{Runtimes: []string{"claude"}}},
	}, false)
	if result.ErrorCode != "" || len(result.Capabilities) != 1 || !result.Capabilities[0].ProbeFailed || result.Capabilities[0].Runtime != "claude" {
		t.Fatalf("single failed probe = %v, want one probe_failed capability", result)
	}
}
