package toolcli

import "encoding/json"

// CLIError is the machine-readable failure envelope for tool commands; Issue carries the tool
// or Studio explanation.
type CLIError struct {
	Target  string `json:"target"`
	Tool    string `json:"tool"`
	Issue   string `json:"issue"`
	Outcome string `json:"outcome,omitempty"`
}

func (e *CLIError) Error() string { return "tool command failed" }

func (e *CLIError) JSON() []byte {
	data, _ := json.Marshal(e)
	return data
}
