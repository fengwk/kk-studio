package executionipc

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

// Query diagnostics cross IPC without leaking ordinary handler errors or returning partial output.
func TestLSPQueryIPCFailure(t *testing.T) {
	registry := new(Registry)
	handle, err := registry.Issue(Identity{ExecutionID: "execution", TurnID: "turn", CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, func(_ context.Context, _ Identity, request Request) (json.RawMessage, error) {
		switch request.Args[0] {
		case "timeout":
			return json.RawMessage(`"partial"`), LSPQueryError("Operation timed out")
		case "oversized":
			return json.Marshal(strings.Repeat("a", maxResponse))
		default:
			return nil, errors.New("private language server error")
		}
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })
	for arg, want := range map[string]string{
		"timeout":   "Operation timed out",
		"oversized": "LSP query result exceeds the local execution response limit",
		"failure":   "local execution request failed",
	} {
		result, err := Call(t.Context(), server.Addr(), handle, Request{Operation: LSPGotoDefinition, Args: []string{arg}})
		if len(result) != 0 || err == nil || err.Error() != want {
			t.Errorf("%s: result bytes=%d error=%v, want no result and %q", arg, len(result), err, want)
		}
	}
}
