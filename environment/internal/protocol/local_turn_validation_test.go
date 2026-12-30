package protocol

import (
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestLocalTurnReceiptOnlyShape(t *testing.T) {
	answer := &LocalTurnControl{RunId: proto.Int64(9007199254740994), RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_Answer{Answer: &LocalTurnAnswer{ExecutionId: 5, QuestionId: "question", AnswerJson: `{"kind":"declined"}`}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: answer}}); err != nil {
		t.Fatalf("receipt-only answer rejected: %v", err)
	}
	steer := proto.CloneOf(answer)
	steer.Action = &LocalTurnControl_Steer{Steer: &LocalTurnSteer{ExecutionId: 5, Input: "more"}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: steer}}); err != nil {
		t.Fatalf("receipt-only steer rejected: %v", err)
	}
	approve := proto.CloneOf(answer)
	approve.Action = &LocalTurnControl_Approve{Approve: &LocalTurnApprove{ExecutionId: 5, ApprovalId: "approval", Decision: LocalTurnApprove_DENY}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: approve}}); err == nil {
		t.Fatal("receipt-only APPROVE accepted")
	}
	start := &LocalTurnControl{RunId: proto.Int64(9007199254740994), RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_Start{Start: &LocalTurnStart{Authorization: &LocalLaunchAuthorization{ExecutionId: 5, ControlId: 6}}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: start}}); err == nil {
		t.Fatal("receipt-only START accepted")
	}
	stopJob := &LocalTurnControl{RunId: proto.Int64(9007199254740994), RequestId: "request", ReceiptOnly: true, Action: &LocalTurnControl_StopJob{StopJob: &LocalTurnStopJob{JobId: "job", ExecutionId: 5}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: stopJob}}); err == nil {
		t.Fatal("receipt-only STOP_JOB accepted")
	}
}

func TestLocalTurnApproveShapeAndUTF8Limits(t *testing.T) {
	atLimit := strings.Repeat("界", 85) + "a"
	reason := strings.Repeat("界", 1365) + "a"
	for _, tc := range []struct {
		name     string
		id       string
		decision LocalTurnApprove_Decision
		reason   string
		valid    bool
	}{
		{"allow without reason", atLimit, LocalTurnApprove_ALLOW, "", true},
		{"deny with reason", atLimit, LocalTurnApprove_DENY, reason, true},
		{"missing id", "", LocalTurnApprove_ALLOW, "", false},
		{"long id", atLimit + "a", LocalTurnApprove_ALLOW, "", false},
		{"missing decision", atLimit, LocalTurnApprove_DECISION_UNSPECIFIED, "", false},
		{"unknown decision", atLimit, 99, "", false},
		{"long reason", atLimit, LocalTurnApprove_DENY, reason + "a", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			q := &LocalTurnControl{RunId: proto.Int64(9007199254740994), RequestId: "decision", Action: &LocalTurnControl_Approve{
				Approve: &LocalTurnApprove{ExecutionId: 5, ApprovalId: tc.id, Decision: tc.decision, Reason: tc.reason},
			}}
			if _, err := MarshalEnvelope(testEnvelope(MessageType_LOCAL_TURN_CONTROL, "", &Envelope_LocalTurnControl{LocalTurnControl: q})); (err == nil) != tc.valid {
				t.Fatalf("valid=%v, got %v", tc.valid, err)
			}
		})
	}
}

func TestLocalModelListWithoutControlID(t *testing.T) {
	query := &LocalTurnControl{RequestId: "request", Action: &LocalTurnControl_ListModels{ListModels: &LocalModelQuery{Runtime: "unknown", Cwd: "/workspace"}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err != nil {
		t.Fatalf("model list without turn ID rejected: %v", err)
	}
	query.RunId = proto.Int64(0)
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
		t.Fatal("model list accepted a turn ID")
	}
	query.RunId = nil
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
	control := &LocalTurnControl{RequestId: "request", Action: &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: names}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err != nil {
		t.Fatalf("full runtime probe rejected: %v", err)
	}
	control.RunId = proto.Int64(1)
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("runtime probe accepted a run ID")
	}
	control.RunId = nil
	control.Action = &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: append(append([]string(nil), names...), "extra")}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("runtime probe accepted more than the catalog limit")
	}
	control.Action = &LocalTurnControl_Probe{Probe: &LocalRuntimeProbe{Runtimes: []string{""}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: control}}); err == nil {
		t.Fatal("runtime probe accepted a blank runtime")
	}
}

func TestLocalTurnNumericIdentity(t *testing.T) {
	for _, tc := range []struct {
		run       *int64
		execution int64
		valid     bool
	}{
		{proto.Int64(9007199254740994), 9007199254740995, true},
		{nil, 1, false},
		{proto.Int64(0), 1, false},
		{proto.Int64(1), -1, false},
	} {
		q := &LocalTurnControl{RunId: tc.run, RequestId: "request", Action: &LocalTurnControl_StopJob{
			StopJob: &LocalTurnStopJob{ExecutionId: tc.execution, JobId: "12345"},
		}}
		if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: q}}); (err == nil) != tc.valid {
			t.Errorf("valid=%v, got %v", tc.valid, err)
		}
	}
}

func TestLocalTurnNoStartProofConsistency(t *testing.T) {
	result := &LocalTurnResult{RunId: proto.Int64(9007199254740994), RequestId: "request", State: LocalTurnState_LOCAL_TURN_NOT_STARTED, NoStartEvidence: LocalNoStartEvidence_LOCAL_NO_START_SEALED}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("sealed no-start proof rejected: %v", err)
	}
	result.State = LocalTurnState_LOCAL_TURN_ACCEPTED
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("no-start proof was accepted with accepted state")
	}
	result.State = LocalTurnState_LOCAL_TURN_NOT_STARTED
	result.NoStartEvidence = LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE
	result.StreamEpoch, result.AckedCursor, result.LastCursor = "epoch", 1, 2
	result.Terminal = &LocalTurnTerminal{EventJson: `{"type":"ended"}`}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("pre-process proof with retained terminal event rejected: %v", err)
	}
	result.AckedCursor = 3
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("cursor acknowledged past last cursor accepted")
	}
}
