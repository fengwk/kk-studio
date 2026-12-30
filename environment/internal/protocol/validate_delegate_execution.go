package protocol

import (
	"encoding/json"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
)

// ValidExecutionValue checks an operand without trimming or interpreting it as a different ID.
func ValidExecutionValue(kind, value string) bool {
	if !nonBlank(value) {
		return false
	}
	switch kind {
	case "ID", "LINE", "CHARACTER":
		return id.Valid(value)
	case "CURSOR":
		millis, interaction, ok := strings.Cut(value, ":")
		return ok && nonNegativeInt64(millis) && id.Valid(interaction)
	case "VERSION":
		return nonNegativeInt64(value)
	case "SPACE_TARGET":
		return value == "topics" || value == "agents" || value == "environments" || id.Valid(value)
	case "USER_TARGET":
		return value == "agents" || value == "environments"
	case "THREAD_SCOPE":
		return value == "topics" || id.Valid(value)
	case "PARENT":
		return value == "root" || id.Valid(value)
	case "UUID":
		return canonicalUUID.MatchString(value)
	case "LIMIT", "SECONDS":
		n, err := strconv.Atoi(value)
		if err != nil || !nonNegativeInt64(value) {
			return false
		}
		if kind == "LIMIT" {
			return n >= 1 && n <= 100
		}
		return n <= 15
	case "MODE":
		return value == "MANAGED" || value == "EXISTING"
	case "TARGET":
		return value == "CONTINUE" || value == "BRANCH" || value == "NEW_SESSION"
	case "ABS_PATH":
		return absolutePath(value)
	case "BOOL":
		return value == "true" || value == "false"
	case "SWITCH":
		return value == "true"
	case "JSON":
		return jsonField(value, "executionCall.args", 4096*4, true) == nil
	case "ANSWERS":
		if !ValidExecutionValue("JSON", value) {
			return false
		}
		var fields map[string]json.RawMessage
		if json.Unmarshal([]byte(value), &fields) != nil || len(fields) != 1 {
			return false
		}
		answers := fields["answers"]
		return len(answers) != 0 && (answers[0] == '{' || answers[0] == '[')
	case "IDS":
		for _, part := range strings.Split(value, ",") {
			if !id.Valid(part) {
				return false
			}
		}
	}
	return true
}

func validateStudioArguments(operation string, spec executionipc.ExecutionSyntax, args []string) error {
	bad := invalid(operation + " arguments are invalid")
	if spec.Subject != "" {
		kind, optional := strings.CutSuffix(spec.Subject, "?")
		if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
			if !ValidExecutionValue(kind, args[0]) {
				return bad
			}
			args = args[1:]
		} else if !optional || ((operation == "space.list" || operation == "user.list") && len(args) > 0) {
			return bad
		}
	}
	if len(args)%2 != 0 {
		return bad
	}
	flags := make(map[string]string, len(args)/2)
	for i := 0; i < len(args); i += 2 {
		name, ok := strings.CutPrefix(args[i], "--")
		if !ok || flags[name] != "" || args[i+1] == "" {
			return bad
		}
		flags[name] = args[i+1]
	}
	matched := 0
	for _, field := range strings.Fields(spec.Options) {
		name, kind, _ := strings.Cut(field, ":")
		kind, optional := strings.CutSuffix(kind, "?")
		value, ok := flags[name]
		if !ok {
			// A write key is optional at the CLI, but mandatory on the wire.
			if !optional || name == "key" {
				return bad
			}
			continue
		}
		if !ValidExecutionValue(kind, value) {
			return bad
		}
		matched++
	}
	if matched != len(flags) || (flags["before"] != "" && flags["after"] != "") ||
		(operation == "thread.history" && flags["from"] != "" && flags["around"] != "") {
		return bad
	}
	if mode := flags["workspace-mode"]; (mode == "EXISTING") != (flags["cwd"] != "") {
		return bad
	}
	switch operation {
	case "thread.send":
		if flags["control"] != "" {
			if flags["head"] != "" || flags["agent"] != "" || flags["model"] != "" {
				return bad
			}
		} else if flags["head"] == "" || flags["agent"] == "" {
			return bad
		}
	case "thread.merge":
		if flags["from"] == flags["to"] {
			return bad
		}
	case "schedule.create", "schedule.modify":
		if len(flags) == 1 {
			return bad
		}
		target := flags["target"]
		if (target == "CONTINUE" || target == "BRANCH") != (flags["thread"] != "") ||
			(target == "NEW_SESSION" && (flags["environment"] == "" || flags["workspace-mode"] == "")) ||
			(target != "NEW_SESSION" && (flags["parent"] != "" || flags["environment"] != "" || flags["workspace-mode"] != "")) {
			return bad
		}
	}
	return nil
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
