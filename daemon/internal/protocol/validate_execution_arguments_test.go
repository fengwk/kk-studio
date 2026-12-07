package protocol

import (
	"strings"
	"testing"
)

const (
	executionArgumentID     = "123e4567-e89b-12d3-a456-426614174000"
	executionArgumentTarget = "123e4567-e89b-12d3-a456-426614174001"
	executionArgumentFrom   = "123e4567-e89b-12d3-a456-426614174002"
)

// The daemon accepts only the operation grammar emitted by the exec/copy CLI clients.
func TestValidateExecutionArgumentsCommands(t *testing.T) {
	valid := []struct {
		operation string
		args      []string
	}{
		{"env.exec", []string{"start", executionArgumentID, executionArgumentTarget, "/work"}},
		{"env.exec", []string{"status", executionArgumentID}},
		{"env.exec", []string{"not-started", executionArgumentID}},
		{"env.exec", []string{"relocate", "ticket-ref"}},
		{"env.cp", []string{"start", executionArgumentID, executionArgumentFrom, executionArgumentTarget, "/src", "/dst"}},
		{"env.cp", []string{"status", executionArgumentID}},
		{"env.cp", []string{"not-started", executionArgumentID}},
		{"env.cp", []string{"relocate", "ticket-ref"}},
		{"env.cp", []string{"publish-local", executionArgumentID}},
		{"plugin.call", []string{"tool.name", "line one\nline two"}},
		{"env.list", []string{"some free-form text"}},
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
		{"env.exec", []string{"start", executionArgumentID, executionArgumentTarget}},
		{"env.exec", []string{"start", "bad-id", executionArgumentTarget, "/work"}},
		{"env.exec", []string{"start", executionArgumentID, "bad-target", "/work"}},
		{"env.exec", []string{"start", executionArgumentID, executionArgumentTarget, ""}},
		{"env.exec", []string{"status"}},
		{"env.exec", []string{"status", "bad-id"}},
		{"env.exec", []string{"not-started", executionArgumentID, "extra"}},
		{"env.exec", []string{"relocate"}},
		{"env.exec", []string{"relocate", ""}},
		{"env.exec", []string{"publish-local", executionArgumentID}},
		{"env.exec", []string{"unexpected", executionArgumentID}},
		{"env.cp", nil},
		{"env.cp", []string{"start", executionArgumentID, executionArgumentFrom, executionArgumentTarget, "/src"}},
		{"env.cp", []string{"start", executionArgumentID, "bad-source", executionArgumentTarget, "/src", "/dst"}},
		{"env.cp", []string{"start", executionArgumentID, executionArgumentFrom, executionArgumentTarget, "", "/dst"}},
		{"env.cp", []string{"status", "bad-id"}},
		{"env.cp", []string{"not-started", executionArgumentID, "extra"}},
		{"env.cp", []string{"publish-local"}},
		{"env.cp", []string{"relocate", ""}},
		{"env.cp", []string{"unknown", executionArgumentID}},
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
	if err := ValidateExecutionArguments("env.cp", []string{"relocate", "ref\nwith-control"}); err == nil {
		t.Fatal("control character accepted in ticket reference")
	}
}
