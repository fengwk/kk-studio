package toolcli

import "encoding/json"

// CLIError is the safe, machine-readable failure envelope for tool commands.
type CLIError struct {
	Target string `json:"target"`
	Tool   string `json:"tool"`
	Issue  string `json:"issue"`
}

func (e *CLIError) Error() string { return "tool command failed" }

func (e *CLIError) JSON() []byte {
	data, _ := json.Marshal(e)
	return data
}
