package protocol

import (
	"encoding/json"

	"github.com/fengwk/kk-studio/environment/internal/id"
)

// The capability still checks operation-specific field presence and the rest of its schema.
func validateArgumentIDs(capability, arguments string) error {
	if capability != "agent.context" && capability != "host.workspace" {
		return nil
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal([]byte(arguments), &fields); err != nil || fields == nil {
		return invalid("invoke.argumentsJson must be an object")
	}
	if capability == "agent.context" {
		if raw, present := fields["skillIds"]; present {
			var ids []string
			if err := json.Unmarshal(raw, &ids); err != nil || ids == nil {
				return invalid("invoke.argumentsJson.skillIds must be an array of positive decimal IDs")
			}
			for _, value := range ids {
				if !id.Valid(value) {
					return invalid("invoke.argumentsJson.skillIds must contain positive decimal IDs")
				}
			}
		}
		return nil
	}
	for _, name := range []string{"sessionId", "threadId"} {
		if raw, present := fields[name]; present {
			var value string
			if err := json.Unmarshal(raw, &value); err != nil || !id.Valid(value) {
				return invalid("invoke.argumentsJson." + name + " must be a positive decimal ID")
			}
		}
	}
	return nil
}
