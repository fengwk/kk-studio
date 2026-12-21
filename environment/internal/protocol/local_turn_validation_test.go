package protocol

import (
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestLocalTurnReceiptOnlyShape(t *testing.T) {
	answer := &LocalTurnControl{TurnId: "turn", RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_Answer{Answer: &LocalTurnAnswer{}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: answer}}); err != nil {
		t.Fatalf("receipt-only answer rejected: %v", err)
	}
	start := &LocalTurnControl{TurnId: "turn", RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_Start{Start: &LocalTurnStart{}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: start}}); err == nil {
		t.Fatal("receipt-only START accepted")
	}
}

func TestLocalModelListWithoutTurnID(t *testing.T) {
	query := &LocalTurnControl{RequestId: "request", Action: &LocalTurnControl_ListModels{ListModels: &LocalModelQuery{Runtime: "unknown", Cwd: "/workspace"}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err != nil {
		t.Fatalf("model list without turn ID rejected: %v", err)
	}
	query.TurnId = "turn"
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
		t.Fatal("model list accepted a turn ID")
	}
	query.TurnId = ""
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
	control := &LocalTurnControl{TurnId: "turn", RequestId: "request", Action: &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: names}}}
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

func TestLocalSkillsControlAndResultValidation(t *testing.T) {
	control := &LocalTurnControl{TurnId: "turn", RequestId: "request", Action: &LocalTurnControl_Skills{Skills: &LocalSkillsRequest{RequestJson: `{"action":"list"}`}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err != nil {
		t.Fatalf("valid skills control rejected: %v", err)
	}
	envelope := &Envelope{
		MessageType:   MessageType_LOCAL_TURN_CONTROL,
		EnvironmentId: proto.String("11111111-1111-4111-8111-111111111111"),
		Payload:       &Envelope_LocalTurnControl{LocalTurnControl: control},
	}
	encoded, err := MarshalEnvelope(envelope)
	if err != nil {
		t.Fatalf("marshal skills control: %v", err)
	}
	decoded, err := UnmarshalEnvelope(encoded)
	if err != nil || !proto.Equal(envelope, decoded) {
		t.Fatalf("skills control roundtrip = %v, %v", decoded, err)
	}
	control.Action = &LocalTurnControl_Skills{Skills: &LocalSkillsRequest{RequestJson: `[]`}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("skills control accepted non-object request JSON")
	}
	control.Action = &LocalTurnControl_Skills{Skills: nil}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("skills control accepted a missing request")
	}

	result := &LocalTurnResult{TurnId: "turn", RequestId: "request", Skills: &LocalSkillsResult{ResultJson: `{"items":[]}`}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("valid skills result rejected: %v", err)
	}
	resultEnvelope := &Envelope{
		MessageType:   MessageType_LOCAL_TURN_RESULT,
		EnvironmentId: proto.String("11111111-1111-4111-8111-111111111111"),
		Payload:       &Envelope_LocalTurnResult{LocalTurnResult: result},
	}
	encodedResult, err := MarshalEnvelope(resultEnvelope)
	if err != nil {
		t.Fatalf("marshal skills result: %v", err)
	}
	decodedResult, err := UnmarshalEnvelope(encodedResult)
	if err != nil || !proto.Equal(resultEnvelope, decodedResult) {
		t.Fatalf("skills result roundtrip = %v, %v", decodedResult, err)
	}
	result.Skills = &LocalSkillsResult{ErrorCode: "SOURCE_CHANGED", ErrorMessage: "branch moved"}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("valid skills failure rejected: %v", err)
	}
	result.Skills = &LocalSkillsResult{ErrorCode: "SOURCE_CHANGED", ErrorMessage: "branch moved", ResultJson: `{"items":[]}`}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("skills result accepted both result JSON and error code")
	}
	result.Skills = &LocalSkillsResult{ErrorCode: "bad-code", ErrorMessage: "branch moved"}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("skills result accepted invalid error code")
	}
	result.Skills = &LocalSkillsResult{ResultJson: `[]`}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("skills result accepted non-object result JSON")
	}
}

func TestLocalTurnNoStartProofConsistency(t *testing.T) {
	result := &LocalTurnResult{TurnId: "turn", RequestId: "request", State: LocalTurnState_LOCAL_TURN_NOT_STARTED, NoStartEvidence: LocalNoStartEvidence_LOCAL_NO_START_SEALED}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("sealed no-start proof rejected: %v", err)
	}
	result.State = LocalTurnState_LOCAL_TURN_ACCEPTED
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("no-start proof was accepted with accepted state")
	}
}
