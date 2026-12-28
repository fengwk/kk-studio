package protocol

import (
	"testing"
)

func TestLocalTurnReceiptOnlyShape(t *testing.T) {
	answer := &LocalTurnControl{RunId: "turn", RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_Answer{Answer: &LocalTurnAnswer{}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: answer}}); err != nil {
		t.Fatalf("receipt-only answer rejected: %v", err)
	}
	start := &LocalTurnControl{RunId: "turn", RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_Start{Start: &LocalTurnStart{}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: start}}); err == nil {
		t.Fatal("receipt-only START accepted")
	}
	stopJob := &LocalTurnControl{RunId: "turn", RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_StopJob{StopJob: &LocalTurnStopJob{JobId: "job"}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: stopJob}}); err == nil {
		t.Fatal("receipt-only STOP_JOB accepted")
	}
}

func TestLocalModelListWithoutControlID(t *testing.T) {
	query := &LocalTurnControl{RequestId: "request", Action: &LocalTurnControl_ListModels{ListModels: &LocalModelQuery{Runtime: "unknown", Cwd: "/workspace"}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err != nil {
		t.Fatalf("model list without turn ID rejected: %v", err)
	}
	query.RunId = "turn"
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
		t.Fatal("model list accepted a turn ID")
	}
	query.RunId = ""
	query.Action = &LocalTurnControl_ListModels{ListModels: &LocalModelQuery{Runtime: "claude", Cwd: "relative"}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
		t.Fatal("model list accepted a relative cwd")
	}
}

func TestLocalRuntimeProbeValidationLimits(t *testing.T) {
	names := make([]string, maxLocalRuntimeProbeRuntimes)
	for index := range names {
		names[index] = "runtime-" + string(rune('a'+index))
	}
	control := &LocalTurnControl{RunId: "turn", RequestId: "request", Action: &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: names}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err != nil {
		t.Fatalf("full runtime probe rejected: %v", err)
	}
	control.Action = &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: append(append([]string(nil), names...), "extra")}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("runtime probe accepted more than the catalog limit")
	}
	control.Action = &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: []string{""}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("runtime probe accepted a blank runtime")
	}
}

func TestLocalTurnNoStartProofConsistency(t *testing.T) {
	result := &LocalTurnResult{RunId: "turn", RequestId: "request", State: LocalTurnState_LOCAL_TURN_NOT_STARTED, NoStartEvidence: LocalNoStartEvidence_LOCAL_NO_START_SEALED}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("sealed no-start proof rejected: %v", err)
	}
	result.State = LocalTurnState_LOCAL_TURN_ACCEPTED
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("no-start proof was accepted with accepted state")
	}
}
