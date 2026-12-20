package transport

import (
	"testing"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestLocalTurnControlTimeoutMatchesSkillsReadAndWriteBudgets(t *testing.T) {
	for _, action := range []string{"list", "discover", "check"} {
		control := &p.LocalTurnControl{
			Action: &p.LocalTurnControl_Skills{
				Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"` + action + `"}`},
			},
		}
		if got := localTurnControlTimeout(control); got != 30*time.Second {
			t.Fatalf("%s timeout = %v", action, got)
		}
	}
	for _, action := range []string{"add", "update", "remove"} {
		control := &p.LocalTurnControl{
			Action: &p.LocalTurnControl_Skills{
				Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"` + action + `"}`},
			},
		}
		if got := localTurnControlTimeout(control); got != 120*time.Second {
			t.Fatalf("%s timeout = %v", action, got)
		}
	}
	invalid := &p.LocalTurnControl{
		Action: &p.LocalTurnControl_Skills{
			Skills: &p.LocalSkillsRequest{RequestJson: `not-json`},
		},
	}
	if got := localTurnControlTimeout(invalid); got != 30*time.Second {
		t.Fatalf("invalid skills timeout = %v", got)
	}
	if got := localTurnControlTimeout(&p.LocalTurnControl{}); got != 65*time.Second {
		t.Fatalf("default timeout = %v", got)
	}
}
