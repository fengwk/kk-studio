package protocol

import (
	"strconv"
	"strings"
)

// validateDelegateExecutionArguments enforces the canonical --flag value grammar shared by
// the execution-scoped delegation and workspace operations.
func validateDelegateExecutionArguments(operation string, args []string) error {
	flags, ok := executionFlagValues(args)
	if !ok {
		return invalid("executionCall.args must contain unique --flag value pairs")
	}
	has := func(name string) bool {
		_, present := flags[name]
		return present
	}
	require := func(names ...string) bool {
		for _, name := range names {
			if !has(name) {
				return false
			}
		}
		return true
	}
	uuidFlag := func(name string) bool {
		value, present := flags[name]
		return present && canonicalUUID.MatchString(value)
	}
	switch operation {
	case "workspace.inspect":
		if len(flags) != 1 || !require("--thread") || !uuidFlag("--thread") {
			return invalid("workspace.inspect requires only --thread UUID")
		}
	case "workspace.checkpoint":
		if len(flags) != 2 || !require("--thread", "--entry") || !uuidFlag("--thread") || !uuidFlag("--entry") {
			return invalid("workspace.checkpoint requires only --thread and --entry UUIDs")
		}
	case "workspace.diff":
		if len(flags) != 3 || !require("--thread", "--from", "--to") ||
			!uuidFlag("--thread") || !uuidFlag("--from") || !uuidFlag("--to") {
			return invalid("workspace.diff requires only --thread, --from and --to UUIDs")
		}
	case "session.create":
		mode := flags["--workspace-mode"]
		shape := (mode == "MANAGED" && len(flags) == 6 && !has("--cwd")) ||
			(mode == "EXISTING" && len(flags) == 7 && has("--cwd") &&
				flags["--cwd"] == strings.TrimSpace(flags["--cwd"]) && absolutePath(flags["--cwd"]))
		if !shape ||
			!require("--key", "--agent", "--environment", "--title", "--message", "--workspace-mode") ||
			!uuidFlag("--key") || !uuidFlag("--agent") || !uuidFlag("--environment") ||
			!nonBlank(flags["--title"]) || !nonBlank(flags["--message"]) {
			return invalid("session.create arguments are invalid")
		}
	case "thread.branch":
		if len(flags) != 6 || !require("--key", "--thread", "--agent", "--title", "--message") ||
			!uuidFlag("--key") || !uuidFlag("--thread") || !uuidFlag("--agent") ||
			!nonBlank(flags["--title"]) || !nonBlank(flags["--message"]) ||
			!(has("--head") != has("--entry")) ||
			(has("--head") && !uuidFlag("--head")) || (has("--entry") && !uuidFlag("--entry")) {
			return invalid("thread.branch arguments are invalid")
		}
	case "thread.send":
		control := has("--control")
		head := has("--head")
		agent := has("--agent")
		if !require("--key", "--thread", "--message") ||
			!uuidFlag("--key") || !uuidFlag("--thread") || !nonBlank(flags["--message"]) ||
			(control && (len(flags) != 4 || head || agent || !uuidFlag("--control"))) ||
			(!control && (len(flags) != 5 || !head || !agent || !uuidFlag("--head") || !uuidFlag("--agent"))) {
			return invalid("thread.send arguments are invalid")
		}
	case "thread.stop":
		if len(flags) != 3 || !require("--key", "--thread", "--control") ||
			!uuidFlag("--key") || !uuidFlag("--thread") || !uuidFlag("--control") {
			return invalid("thread.stop requires --key, --thread and --control UUIDs")
		}
	case "thread.wait":
		if (len(flags) != 2 && !(len(flags) == 3 && has("--timeout"))) || !require("--thread", "--sequence") ||
			!uuidFlag("--thread") || !positiveInt64(flags["--sequence"]) ||
			(has("--timeout") && !waitTimeoutSeconds(flags["--timeout"])) {
			return invalid("thread.wait requires --thread UUID, positive --sequence N and optional --timeout seconds 0..15")
		}
	}
	return nil
}

func executionFlagValues(args []string) (map[string]string, bool) {
	if len(args)%2 != 0 {
		return nil, false
	}
	flags := make(map[string]string, len(args)/2)
	for i := 0; i < len(args); i += 2 {
		name, value := args[i], args[i+1]
		if !strings.HasPrefix(name, "--") || len(name) <= 2 || value == "" {
			return nil, false
		}
		if _, exists := flags[name]; exists {
			return nil, false
		}
		flags[name] = value
	}
	return flags, true
}

func positiveInt64(value string) bool {
	return value != "0" && nonNegativeInt64(value)
}

func waitTimeoutSeconds(value string) bool {
	if !nonNegativeInt64(value) {
		return false
	}
	number, err := strconv.ParseUint(value, 10, 63)
	return err == nil && number <= 15
}

func nonBlank(value string) bool {
	return strings.TrimSpace(value) != ""
}

func nonNegativeInt64(value string) bool {
	if value == "" || (len(value) > 1 && value[0] == '0') {
		return false
	}
	for _, c := range value {
		if c < '0' || c > '9' {
			return false
		}
	}
	_, err := strconv.ParseUint(value, 10, 63)
	return err == nil
}

func delegateMultilineValue(operation string, flag string) bool {
	if flag != "--message" {
		return false
	}
	return operation == "session.create" || operation == "thread.branch" || operation == "thread.send"
}
