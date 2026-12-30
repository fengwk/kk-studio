package protocol

import (
	"slices"
	"testing"
)

func TestValidateDelegateExecutionArguments(t *testing.T) {
	const key = "11111111-1111-4111-8111-111111111111"
	for _, tc := range []struct {
		op   string
		args []string
	}{
		{"workspace.inspect", nil},
		{"workspace.inspect", []string{"9223372036854775807"}},
		{"space.list", nil},
		{"cli.capabilities", nil},
		{"user.agent.edit", []string{"1", "--data", "{}", "--expect-version", "0"}},
		{"thread.delete", []string{"1", "--confirmation", key}},
		{"workspace.rebuild", []string{"1", "--confirmation", "opaque"}},
		{"folder.remove", []string{"1", "--space", "2", "--confirmation", key}},
		{"space.transfer", []string{"1", "--expect-version", "0", "--user", "2", "--confirmation", key}},
		{"space.delete", []string{"1", "--expect-version", "0", "--confirmation", key}},
		{"schedule.remove", []string{"1", "--expect-version", "0", "--confirmation", key}},
		{"user.environment.share", []string{"1", "--user", "2", "--confirmation", key}},
		{"user.model-group.delete", []string{"1", "--expect-version", "0", "--confirmation", key}},
		{"workspace.compare", []string{"1", "--head", "2"}},
		{"space.list", []string{"--space", "1", "--from", "2"}},
		{"user.show", nil},
		{"space.list", []string{"3", "--limit", "20"}},
		{"workspace.checkpoint", []string{"--entry", "2"}},
		{"workspace.diff", []string{"1", "--to", "3", "--from", "2"}},
		{"session.create", []string{"--key", key, "--agent", "1", "--environment", "2", "--title", "Title", "--workspace-mode", "MANAGED"}},
		{"session.fork", []string{"1", "--at", "3", "--key", key, "--environment", "2", "--title", "Title", "--workspace-mode", "EXISTING", "--cwd", `C:\work`}},
		{"thread.branch", []string{"1", "--key", key, "--name", "Alternative", "--message", "line one\r\n\tline two", "--at", "4"}},
		{"thread.send", []string{"1", "--key", key, "--message", "M", "--head", "3", "--agent", "4"}},
		{"thread.send", []string{"1", "--key", key, "--message", "--literal", "--control", "3"}},
		{"thread.stop", []string{"1", "--key", key, "--control", "3"}},
		{"thread.wait", []string{"1", "--timeout", "15", "--key", key}},
		{"thread.history", []string{"--detail", "true", "--around", "4"}},
		{"thread.answer", []string{"1", "--interaction", "2", "--key", key, "--answers", `{"answers":{"q":"a"}}`}},
		{"schedule.create", []string{"--key", key, "--title", "T", "--message", "M", "--agent", "2", "--time-zone", "UTC", "--trigger", `{"type":"CRON","cron":"0 8 * * *"}`, "--target", "CONTINUE", "--thread", "4"}},
	} {
		if err := ValidateExecutionArguments(tc.op, tc.args); err != nil {
			t.Fatalf("rejected %s: %v", tc.op, err)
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
		if err != nil || !slices.Equal(decoded.GetExecutionCall().GetArgs(), tc.args) {
			t.Errorf("%s wire roundtrip failed: %v", tc.op, err)
		}
	}

	for _, tc := range []struct {
		op   string
		args []string
	}{
		{"space.list", []string{"--space", "0"}},
		{"user.info", nil},
		{"user.list", nil},
		{"user.inspect", []string{"1"}},
		{"user.find", []string{"name"}},
		{"user.show", []string{"1"}},
		{"user.show", []string{"--limit", "20"}},
		{"space.list", []string{"root"}},
		{"space.list", []string{"agents"}},
		{"cli.capabilities", []string{"1"}},
		{"user.agent.edit", []string{"1", "--data", "{}"}},
		{"user.agent.create", []string{"--data", "[]"}},
		{"thread.delete", []string{"1", "--confirmation", "true"}},
		{"folder.remove", []string{"1", "--confirmation", key, "--space", "2"}},
		{"folder.remove", []string{"1", "--confirmation", key, "--confirmation", key}},
		{"user.agent.share", []string{"1", "--user", "2", "--confirmation", key}},
		{"mcp.call", []string{"user:server", "--tool", "tool", "--confirmation", key}},
		{"schedule.remove", []string{"1", "--confirmation", key}},
		{"workspace.compare", []string{"1"}},
		{"thread.settings", nil},
		{"session.remove", []string{"1"}},
		{"space.find", []string{"example", "--in", "root"}},
		{"workspace.inspect", []string{"--thread", "1"}},
		{"workspace.inspect", []string{key}},
		{"workspace.inspect", []string{"001"}},
		{"workspace.inspect", []string{"9223372036854775808"}},
		{"workspace.checkpoint", []string{"1", "--entry", "2", "--entry", "3"}},
		{"workspace.diff", []string{"1", "--from", "2"}},
		{"session.create", []string{"--agent", "1", "--environment", "2", "--title", "T", "--workspace-mode", "MANAGED"}},
		{"session.create", []string{"--agent", "1", "--environment", "2", "--key", key, "--title", "T", "--workspace-mode", "MANAGED", "--message", "M"}},
		{"session.create", []string{"--agent", "1", "--environment", "2", "--key", key, "--title", "T", "--workspace-mode", "MANAGED", "--cwd", "/work"}},
		{"session.create", []string{"--agent", "1", "--environment", "2", "--key", key, "--title", "T", "--workspace-mode", "EXISTING", "--cwd", "relative"}},
		{"thread.send", []string{"1", "--key", key, "--message", "M", "--control", "3", "--agent", "4"}},
		{"thread.send", []string{"1", "--key", key, "--message", "a\nb\x00c", "--control", "3"}},
		{"thread.send", []string{"1", "--key", key, "--message", "M", "--agent", "3"}},
		{"thread.wait", []string{"1", "--timeout", "16", "--key", key}},
		{"thread.history", []string{"--detail", "false"}},
		{"thread.history", []string{"--from", "2", "--around", "3"}},
		{"thread.history", []string{"--limit", "0"}},
		{"folder.move", []string{"1", "--to", "root", "--expect-parent", "2", "--before", "4", "--after", "5"}},
		{"folder.move", []string{"--to", "root", "--expect-parent", "2", "1"}},
		{"trash.delete", []string{"1", "--confirm", "true"}},
		{"schedule.modify", []string{"1", "--expect-version", "3"}},
		{"thread.answer", []string{"1", "--interaction", "2", "--key", key, "--answers", `{"answers":{"a":1,"a":2}}`}},
		{"thread.answer", []string{"1", "--interaction", "2", "--key", key, "--answers", `{"answers":[],"extra":1}`}},
		{"thread.answer", []string{"1", "--interaction", "2", "--answers", `{"answers":[]}`}},
		{"thread.approve", []string{"1", "--interaction", "2"}},
	} {
		if err := ValidateExecutionArguments(tc.op, tc.args); err == nil {
			t.Errorf("accepted %s %q", tc.op, tc.args)
		}
	}
}
