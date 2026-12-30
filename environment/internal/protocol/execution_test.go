package protocol

import (
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

// The working directory may belong to another operating system, but it must be absolute.
func TestExecutionIdentityCWDValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: 9007199254740995, ControlId: 9007199254740996}
	for _, cwd := range []string{"/workspace", `C:\workspace`, `\\server\share\workspace`} {
		identity.Cwd = cwd
		if err := validateExecutionIdentity(identity, "execution"); err != nil {
			t.Errorf("foreign absolute path %q rejected: %v", cwd, err)
		}
	}
	for _, cwd := range []string{"", "workspace", `C:workspace`, `\\server`, "/workspace\x00/tmp", "中:/src", `é:\src`, "K:/src", "ｃ:/src"} {
		identity.Cwd = cwd
		if err := validateExecutionIdentity(identity, "execution"); err == nil {
			t.Errorf("invalid cwd %q accepted", cwd)
		}
	}
}

func TestInvokeExecutionCWDValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: 9007199254740995, ControlId: 9007199254740996, Cwd: "/session"}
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
	identity := &ExecutionIdentity{ExecutionId: 9007199254740995, ControlId: 9007199254740996, Cwd: "/workspace"}
	valid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{Execution: identity, Operation: "space.show"}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatalf("valid execution call rejected: %v", err)
	}
	unnamed := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{Execution: identity, Operation: " "}})
	if _, err := MarshalEnvelope(unnamed); err == nil || !strings.Contains(err.Error(), "executionCall.operation must not be blank") {
		t.Errorf("unnamed execution call error = %v, want operation rejection", err)
	}
	missingID := testEnvelope(MessageType_EXECUTION_RESULT, "", &Envelope_ExecutionResult{ExecutionResult: &ExecutionResult{Outcome: &ExecutionResult_ResultJson{ResultJson: `{}`}}})
	if _, err := MarshalEnvelope(missingID); err == nil {
		t.Fatal("uncorrelated execution result accepted")
	}
}

func TestMCPExecutionBoundsAndCoordinates(t *testing.T) {
	for _, invalid := range [][]string{
		{"user:a.b.c"}, {"user:", "--tool", "c"},
		{"user:a", "--tool", "b.c", "--tool", "other"},
		{"user:a", "--tool", "b.c", "--args", "{}", "--x", "1"},
		{"user:a", "--tool", "b.c", "--x", strings.Repeat("x", 4097)},
	} {
		if ValidateExecutionArguments("mcp.call", invalid) == nil {
			t.Fatal("invalid MCP arguments accepted")
		}
	}
	if err := ValidateExecutionArguments("mcp.call", []string{"user:a", "--tool", "b.c", "--x", strings.Repeat("x", 4096)}); err != nil {
		t.Fatal(err)
	}
}

func TestPluginTransferExecutionValidation(t *testing.T) {
	identity := &ExecutionIdentity{ExecutionId: 9007199254740995, ControlId: 9007199254740996, Cwd: "/workspace"}
	transfer := &PluginTransfer{OperationId: "dddddddd-dddd-4ddd-8ddd-dddddddddddd", Phase: PluginTransferPhase_PLUGIN_TRANSFER_RESERVE}
	validArgs := []string{"user:team.server", "--tool", "send", `{"key":"file"}`}
	valid := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{ExecutionCall: &ExecutionCall{
		Execution: identity, Operation: "mcp.call", Args: validArgs, PluginTransfer: transfer,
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
		{name: "invalid operation id", transfer: &PluginTransfer{OperationId: "not-a-uuid", Phase: PluginTransferPhase_PLUGIN_TRANSFER_RESERVE}, operation: "mcp.call", args: validArgs},
		{name: "invalid phase", transfer: &PluginTransfer{OperationId: transfer.OperationId, Phase: PluginTransferPhase(99)}, operation: "mcp.call", args: validArgs},
		{name: "missing reserve metadata", transfer: transfer, operation: "mcp.call", args: []string{"user:team.server", "--tool", "send"}},
		{name: "non plugin operation", transfer: transfer, operation: "space.show"},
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
