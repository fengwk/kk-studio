package protocol

import "testing"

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
