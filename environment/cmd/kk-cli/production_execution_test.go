package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// Each family of local operations follows its own capability; forwarded operations follow none.
func TestLocalOperationsRequireTheirCapability(t *testing.T) {
	families := map[string][]executionipc.Operation{
		"mcp":  {executionipc.MCPList, executionipc.MCPCall},
		"lsp":  {executionipc.LSPList, executionipc.LSPInstall, executionipc.LSPUninstall, executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile},
		"file": {executionipc.EnvCopy, executionipc.ResourceDownload},
	}
	for enabled := range families {
		t.Run(enabled, func(t *testing.T) {
			handler := requireCapabilities(func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
				return json.Marshal(request.Operation)
			}, func(id string) bool { return id == enabled })
			for family, operations := range families {
				for _, operation := range operations {
					result, err := handler(t.Context(), executionipc.Identity{}, executionipc.Request{Operation: operation, Args: []string{"local"}})
					if family == enabled {
						if err != nil || string(result) != `"`+string(operation)+`"` {
							t.Errorf("%s: result=%s error=%v, want it served", operation, result, err)
						}
					} else if result != nil || !errors.Is(err, executionipc.ErrUnavailable) {
						t.Errorf("%s: result=%s error=%v, want unavailable", operation, result, err)
					}
				}
			}
			if result, err := handler(t.Context(), executionipc.Identity{}, executionipc.Request{Operation: executionipc.MCPList}); err != nil || string(result) != `"mcp.list"` {
				t.Errorf("mcp.list: result=%s error=%v, want it forwarded", result, err)
			}
		})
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
