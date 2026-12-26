package protocol

import (
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

// The new control messages require correlation and reject operations outside the CLI contract.
func TestExecutionIdentityCWDValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", TurnId: "cccccccc-4ccc-4ccc-8ccc-cccccccccccc"}
	for _, cwd := range []string{"/workspace", `C:\workspace`, `\\server\share\workspace`} {
		identity.Cwd = cwd
		if err := validateExecutionIdentity(identity, "execution"); err != nil {
			t.Errorf("foreign absolute path %q rejected: %v", cwd, err)
		}
	}
	for _, cwd := range []string{"", "workspace", `C:workspace`, `\\server`, "/workspace\x00/tmp"} {
		identity.Cwd = cwd
		if err := validateExecutionIdentity(identity, "execution"); err == nil {
			t.Errorf("invalid cwd %q accepted", cwd)
		}
	}
}

func TestInvokeExecutionCWDValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", TurnId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc", Cwd: "/session"}
	invoke := &Invoke{CapabilityId: proto.String("process.exec"), ArgumentsJson: proto.String(`{"command":"true"}`), TimeoutMillis: proto.Int64(0), Execution: identity}
	valid := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: invoke})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatalf("valid process execution invoke rejected: %v", err)
	}
	identity.Cwd = "relative"
	if _, err := MarshalEnvelope(valid); err == nil {
		t.Fatal("relative invoke cwd accepted")
	}
}

func TestExecutionEnvelopeValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", TurnId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc", Cwd: "/workspace"}
	valid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{Execution: identity, Operation: "env.list"}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatalf("valid execution call rejected: %v", err)
	}
	for _, op := range []string{"arbitrary.call", "mcp.list", "mcp.call", "lsp.goto-definition", "lsp.workspace-symbols", "lsp.java-decompile"} {
		invalid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{Execution: identity, Operation: op}})
		if _, err := MarshalEnvelope(invalid); err == nil || !strings.Contains(err.Error(), "executionCall.operation is not allowed") {
			t.Errorf("execution operation %s: error=%v, want operation rejection", op, err)
		}
	}
	missingID := testEnvelope(MessageType_EXECUTION_RESULT, "", &Envelope_ExecutionResult{ExecutionResult: &ExecutionResult{Outcome: &ExecutionResult_ResultJson{ResultJson: `{}`}}})
	if _, err := MarshalEnvelope(missingID); err == nil {
		t.Fatal("uncorrelated execution result accepted")
	}
}

func TestPluginTransferExecutionValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", TurnId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc", Cwd: "/workspace"}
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
