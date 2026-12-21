package localagent

import (
	"testing"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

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
