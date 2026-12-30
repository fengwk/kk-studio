package protocol

import (
	"reflect"
	"testing"
)

func TestValidateDelegateExecutionArguments(t *testing.T) {
	const id1 = "9007199254740993"
	const id2 = "9007199254740994"
	const id3 = "9007199254740995"
	const id4 = "9007199254740996"
	valid := []struct {
		op   string
		args []string
	}{
		{"workspace.inspect", []string{"--thread", id1}},
		{"workspace.checkpoint", []string{"--entry", id2, "--thread", id1}},
		{"workspace.diff", []string{"--thread", id1, "--from", id2, "--to", id3}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "Title", "--message", "line one\nline two", "--workspace-mode", "MANAGED"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "Title", "--message", "body", "--workspace-mode", "EXISTING", "--cwd", `C:\work`}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "Title", "--message", "body", "--workspace-mode", "EXISTING", "--cwd", "/work"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id4}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--entry", id4}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "M", "--head", id3, "--agent", id4}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "M", "--control", id3}},
		{"thread.stop", []string{"--key", testUUID, "--thread", id2, "--control", id3}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "1"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "12", "--timeout", "0"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "12", "--timeout", "15"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "Title", "--message", "line1\r\n\tline2\n", "--workspace-mode", "MANAGED"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "a\nb\tc", "--entry", id4}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "a\r\nb\tc", "--control", id3}},
	}
	for _, tc := range valid {
		if err := ValidateExecutionArguments(tc.op, tc.args); err != nil {
			t.Errorf("valid %s %q rejected: %v", tc.op, tc.args, err)
			continue
		}
		identity := &ExecutionIdentity{ExecutionId: 9007199254740993, ControlId: 9007199254740994, Cwd: "/work"}
		envelope := testEnvelope(MessageType_EXECUTION_CALL, testInvocationID, &Envelope_ExecutionCall{
			ExecutionCall: &ExecutionCall{Execution: identity, Operation: tc.op, Args: tc.args},
		})
		data, err := MarshalEnvelope(envelope)
		if err != nil {
			t.Errorf("%s wire marshal failed: %v", tc.op, err)
			continue
		}
		decoded, err := UnmarshalEnvelope(data)
		if err != nil || !reflect.DeepEqual(decoded.GetExecutionCall().GetArgs(), tc.args) {
			t.Errorf("%s wire roundtrip failed: %v", tc.op, err)
		}
	}

	invalid := []struct {
		op   string
		args []string
	}{
		{"workspace.inspect", nil},
		{"workspace.inspect", []string{"--thread", id1, "--entry", id2}},
		{"workspace.inspect", []string{"--thread", testUUID}},
		{"workspace.inspect", []string{"--thread", id1, "--thread", id1}},
		{"workspace.checkpoint", []string{"--thread", id1}},
		{"workspace.diff", []string{"--thread", id1, "--from", id2}},
		{"workspace.diff", []string{id1, "--thread", id1, "--from", id2, "--to", id3}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--cwd", "/tmp/work"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "managed"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "OTHER"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", ""}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "MANAGED", "--cwd", "/tmp/work"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "MANAGED", "--cwd", ""}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "EXISTING"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--workspace-mode", "MANAGED"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", " ", "--message", "M", "--workspace-mode", "MANAGED"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "EXISTING", "--cwd", "relative"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "EXISTING", "--cwd", " /tmp/work"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "MANAGED", "--head", id4}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "bad\x00message", "--workspace-mode", "MANAGED"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id1, "--entry", id2}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id4, "--use-current-files", "true"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--entry", id4, "--use-current-files", "true"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id4, "--use-current-files", "false"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--use-current-files", "true"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id4, "--use-current-files"}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "M", "--head", id3}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "M", "--agent", id4}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "M", "--control", id3, "--head", id1, "--agent", id2}},
		{"thread.send", []string{"--key", testUUID, "--thread", id2, "--message", "M", "--control", id3, "--entry", id4}},
		{"thread.stop", []string{"--key", testUUID, "--thread", id2}},
		{"thread.stop", []string{"--key", id1, "--thread", id2, "--control", id3}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "-1"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "0"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "0", "--timeout", "5"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "1", "--timeout", "16"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "1", "--timeout", "-1"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "line1\nline2", "--message", "M", "--workspace-mode", "MANAGED"}},
		{"session.create", []string{"--key", testUUID, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "EXISTING", "--cwd", "/tmp/a\tb"}},
		{"thread.branch", []string{"--key", testUUID, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M\v"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "01"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "9223372036854775808"}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "1", "--entry", id2}},
		{"thread.wait", []string{"--thread", id1, "--sequence", "1.5"}},
	}
	for _, tc := range invalid {
		if err := ValidateExecutionArguments(tc.op, tc.args); err == nil {
			t.Errorf("invalid %s %q accepted", tc.op, tc.args)
		}
	}
	if err := ValidateExecutionArguments("plugin.call", []string{"tool.name", "payload"}); err != nil {
		t.Fatalf("plugin.call rejected: %v", err)
	}
}
