package protocol

import (
	"testing"
)

// The new control messages require correlation and reject operations outside the CLI contract.
func TestExecutionEnvelopeValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", TurnId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc"}
	valid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{Execution: identity, Operation: "env.list"}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatalf("valid execution call rejected: %v", err)
	}
	invalid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{Execution: identity, Operation: "arbitrary.call"}})
	if _, err := MarshalEnvelope(invalid); err == nil {
		t.Fatal("unsupported execution operation accepted")
	}
	missingID := testEnvelope(MessageType_EXECUTION_RESULT, "", &Envelope_ExecutionResult{ExecutionResult: &ExecutionResult{Outcome: &ExecutionResult_ResultJson{ResultJson: `{}`}}})
	if _, err := MarshalEnvelope(missingID); err == nil {
		t.Fatal("uncorrelated execution result accepted")
	}
}
