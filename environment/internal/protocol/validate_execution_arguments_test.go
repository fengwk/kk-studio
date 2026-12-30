package protocol

import (
	"strings"
	"testing"
)

const (
	executionArgumentID     = "9007199254740993"
	executionArgumentTarget = "9007199254740994"
	executionArgumentFrom   = "9007199254740995"
)

// The daemon accepts only the operation grammar emitted by the exec/copy CLI clients.
func TestValidateExecutionArgumentsCommands(t *testing.T) {
	valid := []struct {
		operation string
		args      []string
	}{
		{"env.exec", []string{"start", testUUID, executionArgumentTarget, "/work"}},
		{"env.exec", []string{"status", executionArgumentID}},
		{"env.exec", []string{"status", testUUID}},
		{"env.exec", []string{"not-started", testUUID}},
		{"env.cp", []string{"status", testUUID}},
		{"env.cp", []string{"not-started", testUUID}},
		{"env.exec", []string{"not-started", executionArgumentID}},
		{"env.cp", []string{"start", testUUID, executionArgumentFrom, executionArgumentTarget, "/src", "/dst"}},
		{"env.cp", []string{"status", executionArgumentID}},
		{"env.cp", []string{"not-started", executionArgumentID}},
		{"env.cp", []string{"publish-local", executionArgumentID}},
		{"mcp.call", []string{"user:tool", "--tool", "name", "--text", "line one\nline two"}},
		{"resource.download", []string{"resource://files/" + testUUID}},
	}
	for _, tc := range valid {
		t.Run(tc.operation+"/"+tc.args[0], func(t *testing.T) {
			if err := ValidateExecutionArguments(tc.operation, tc.args); err != nil {
				t.Fatalf("valid command rejected: %v", err)
			}
		})
	}

	invalid := []struct {
		operation string
		args      []string
	}{
		{"env.exec", nil},
		{"env.exec", []string{"start", executionArgumentID, executionArgumentTarget, "/work"}},
		{"env.exec", []string{"start", testUUID, executionArgumentTarget}},
		{"env.exec", []string{"start", "bad-id", executionArgumentTarget, "/work"}},
		{"env.exec", []string{"start", testUUID, "bad-target", "/work"}},
		{"env.exec", []string{"start", testUUID, executionArgumentTarget, ""}},
		{"env.exec", []string{"start", testUUID, executionArgumentTarget, "relative"}},
		{"env.exec", []string{"status"}},
		{"env.exec", []string{"status", "not-a-key"}},
		{"env.cp", []string{"publish-local", testUUID}},
		{"env.exec", []string{"status", "01"}},
		{"env.exec", []string{"status", "9223372036854775808"}},
		{"env.exec", []string{"not-started", executionArgumentID, "extra"}},
		{"env.exec", []string{"relocate", "ticket-ref"}},
		{"env.exec", []string{"publish-local", executionArgumentID}},
		{"env.exec", []string{"unexpected", executionArgumentID}},
		{"env.cp", nil},
		{"env.cp", []string{"start", executionArgumentID, executionArgumentFrom, executionArgumentTarget, "/src", "/dst"}},
		{"env.cp", []string{"start", testUUID, executionArgumentFrom, executionArgumentTarget, "/src"}},
		{"env.cp", []string{"start", testUUID, "bad-source", executionArgumentTarget, "/src", "/dst"}},
		{"env.cp", []string{"start", testUUID, executionArgumentFrom, executionArgumentTarget, "", "/dst"}},
		{"env.cp", []string{"start", testUUID, executionArgumentFrom, executionArgumentFrom, "/src", "/dst"}},
		{"env.cp", []string{"status", "bad-id"}},
		{"env.cp", []string{"not-started", executionArgumentID, "extra"}},
		{"env.cp", []string{"publish-local"}},
		{"env.cp", []string{"relocate", "ticket-ref"}},
		{"env.cp", []string{"unknown", executionArgumentID}},
		{"resource.download", []string{"resource://files/" + executionArgumentID}},
		{"resource.download", []string{"resource://files/" + testUUID + "/extra"}},
		{"resource.download", []string{"resource://files/" + testUUID, "extra"}},
		{"env.list", nil},
		{"session.history", nil},
		{"thread.execute-unregistered", nil},
	}
	for _, tc := range invalid {
		t.Run(tc.operation+"/"+strings.Join(tc.args, ","), func(t *testing.T) {
			if err := ValidateExecutionArguments(tc.operation, tc.args); err == nil {
				t.Fatalf("invalid command accepted: %q", tc.args)
			}
		})
	}
}

// Command grammar validation retains the shared wire bounds and control-character policy.
func TestValidateExecutionArgumentsBoundsStillApply(t *testing.T) {
	if err := ValidateExecutionArguments("env.exec", []string{"status", executionArgumentID, strings.Repeat("x", 4097)}); err == nil {
		t.Fatal("overlong argument accepted")
	}
	if err := ValidateExecutionArguments("env.cp", []string{"start", testUUID, executionArgumentFrom, executionArgumentTarget, "/src\nwith-control", "/dst"}); err == nil {
		t.Fatal("control character accepted in source path")
	}
}

func TestCurrentCapabilitiesRequest(t *testing.T) {
	if ValidateExecutionArguments("cli.capabilities", nil) != nil || ValidateExecutionArguments("cli.capabilities", []string{"READ"}) == nil {
		t.Fatal("capabilities requires no arguments")
	}
}
