package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestProductionExecutionCapabilityGuards(t *testing.T) {
	identity := executionipc.Identity{ExecutionID: "execution", TurnID: "turn", CWD: t.TempDir()}
	var handled []executionipc.Operation
	next := func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		handled = append(handled, request.Operation)
		return json.RawMessage(`{}`), nil
	}
	capabilities := map[string]bool{"mcp": false, "file": false}
	enabled := func(id string) bool { return capabilities[id] }
	handler := withCapability(next, enabled, "mcp", executionipc.MCPCall, executionipc.MCPList)
	handler = withCapability(handler, enabled, "file", executionipc.EnvCopy)

	for _, operation := range []executionipc.Operation{executionipc.MCPCall, executionipc.MCPList, executionipc.EnvCopy} {
		if _, err := handler(context.Background(), identity, executionipc.Request{Operation: operation}); !errors.Is(err, executionipc.ErrUnavailable) {
			t.Errorf("%s with capability disabled: error = %v, want unavailable", operation, err)
		}
	}
	if len(handled) != 0 {
		t.Fatalf("disabled production operations reached handler: %v", handled)
	}

	// Unrelated operations remain under their existing handler's authority.
	if _, err := handler(context.Background(), identity, executionipc.Request{Operation: executionipc.PluginList}); err != nil {
		t.Fatalf("unrelated operation error = %v", err)
	}
	if len(handled) != 1 || handled[0] != executionipc.PluginList {
		t.Fatalf("unrelated operation calls = %v", handled)
	}

	capabilities["mcp"], capabilities["file"] = true, true
	for _, operation := range []executionipc.Operation{executionipc.MCPCall, executionipc.MCPList, executionipc.EnvCopy} {
		if _, err := handler(context.Background(), identity, executionipc.Request{Operation: operation}); err != nil {
			t.Errorf("%s with capability enabled: %v", operation, err)
		}
	}
	if len(handled) != 4 {
		t.Fatalf("enabled handler calls = %v, want unrelated operation plus three guarded operations", handled)
	}
}

func TestProductionExecCapabilityGuard(t *testing.T) {
	called := false
	next := func(context.Context, executionipc.Identity, executionipc.ExecRequest, io.Writer, io.Writer) (executionipc.ExecResult, error) {
		called = true
		return executionipc.ExecResult{Status: executionipc.ExecExited}, nil
	}
	enabled := false
	handler := withExecCapability(next, func(id string) bool { return id == "exec" && enabled })
	if _, err := handler(context.Background(), executionipc.Identity{}, executionipc.ExecRequest{}, io.Discard, io.Discard); !errors.Is(err, executionipc.ErrUnavailable) {
		t.Fatalf("disabled exec error = %v, want unavailable", err)
	}
	if called {
		t.Fatal("disabled exec reached the production execution handler")
	}

	enabled = true
	result, err := handler(context.Background(), executionipc.Identity{}, executionipc.ExecRequest{}, io.Discard, io.Discard)
	if err != nil || result.Status != executionipc.ExecExited || !called {
		t.Fatalf("enabled exec result = %+v, error = %v, handler called = %t", result, err, called)
	}
}
