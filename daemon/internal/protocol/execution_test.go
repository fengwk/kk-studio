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

func TestPluginTransferExecutionValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", TurnId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc"}
	transfer := &PluginTransfer{OperationId: "dddddddd-dddd-4ddd-8ddd-dddddddddddd", Phase: PluginTransferPhase_PLUGIN_TRANSFER_RESERVE}
	validArgs := []string{"team.server.send", `{"key":"file"}`}
	valid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{
		Execution: identity, Operation: "plugin.call", Args: validArgs, PluginTransfer: transfer,
	}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatalf("valid plugin transfer rejected: %v", err)
	}
	cases := []struct {
		name      string
		transfer  *PluginTransfer
		operation string
		args      []string
	}{
		{name: "invalid operation id", transfer: &PluginTransfer{OperationId: "not-a-uuid", Phase: PluginTransferPhase_PLUGIN_TRANSFER_RESERVE}, operation: "plugin.call", args: validArgs},
		{name: "invalid phase", transfer: &PluginTransfer{OperationId: transfer.OperationId, Phase: PluginTransferPhase(99)}, operation: "plugin.call", args: validArgs},
		{name: "missing reserve metadata", transfer: transfer, operation: "plugin.call", args: []string{"team.server.send"}},
		{name: "non plugin operation", transfer: transfer, operation: "env.list", args: validArgs},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			envelope := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{
				Execution: identity, Operation: tc.operation, Args: tc.args, PluginTransfer: tc.transfer,
			}})
			if _, err := MarshalEnvelope(envelope); err == nil {
				t.Fatal("invalid plugin transfer accepted")
			}
		})
	}
}
