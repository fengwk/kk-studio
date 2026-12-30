package protocol

import (
	"encoding/json"

	"github.com/fengwk/kk-studio/environment/internal/id"
)

// The capability still checks operation-specific field presence and the rest of its schema.
func validateArgumentIDs(capability, arguments string) error {
	if capability != "host.workspace" {
		return nil
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal([]byte(arguments), &fields); err != nil || fields == nil {
		return invalid("invoke.argumentsJson must be an object")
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
