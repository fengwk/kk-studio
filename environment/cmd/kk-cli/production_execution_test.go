package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"testing"
	"time"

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

// Local capability selection gates each family independently without affecting other calls.
func TestProductionMCPAndLSPCapabilitiesAreIndependent(t *testing.T) {
	for _, active := range []string{"mcp", "lsp"} {
		t.Run(active, func(t *testing.T) {
			next := func(_ context.Context, _ executionipc.Identity, r executionipc.Request) (json.RawMessage, error) {
				return json.Marshal(r.Operation)
			}
			handler := withCapability(next, func(id string) bool { return id == active }, "mcp", executionipc.MCPList, executionipc.MCPCall)
			connected := make(chan struct{})
			handler = withLSPQueries(handler, func(id string) <-chan struct{} {
				if id != active {
					return nil
				}
				return connected
			}, func(_ context.Context, op executionipc.Operation, _ []string) (string, error) {
				return string(op), nil
			})
			for _, op := range []executionipc.Operation{executionipc.MCPList, executionipc.MCPCall, executionipc.LSPGotoDefinition,
				executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile, executionipc.SessionHistory} {
				result, err := handler(t.Context(), executionipc.Identity{}, executionipc.Request{Operation: op})
				switch {
				case op == executionipc.SessionHistory || (op.IsLSPQuery() == (active == "lsp")):
					if err != nil || string(result) != `"`+string(op)+`"` {
						t.Errorf("%s: result=%s error=%v, want the enabled operation", op, result, err)
					}
				default:
					if len(result) != 0 || !errors.Is(err, executionipc.ErrUnavailable) {
						t.Errorf("%s: result=%s error=%v, want unavailable", op, result, err)
					}
				}
			}
		})
	}
}

// Local LSP queries cannot outlive their control generation or handle.
func TestProductionLSPQueryAuthority(t *testing.T) {
	for _, loss := range []string{"disconnect", "revoke"} {
		t.Run(loss, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			defer cancel()
			registry := new(executionipc.Registry)
			handle, err := registry.Issue(executionipc.Identity{ExecutionID: "exec", TurnID: "turn", CWD: t.TempDir()})
			if err != nil {
				t.Fatal(err)
			}
			disconnected := make(chan struct{})
			started := make(chan struct{})
			queryCanceled := make(chan error, 1)
			handler := withLSPQueries(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
				t.Error("LSP query was forwarded to Studio")
				return nil, executionipc.ErrForbidden
			}, func(id string) <-chan struct{} {
				if id != "lsp" {
					return nil
				}
				return disconnected
			}, func(queryCtx context.Context, _ executionipc.Operation, _ []string) (string, error) {
				close(started)
				select {
				case <-queryCtx.Done():
					queryCanceled <- queryCtx.Err()
				case <-ctx.Done():
					queryCanceled <- ctx.Err()
				}
				return "late result", nil
			})
			server, err := executionipc.Listen(registry, handler)
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			results := make(chan error, 1)
			go func() {
				result, err := executionipc.Call(ctx, server.Addr(), handle, executionipc.Request{Operation: executionipc.LSPGotoDefinition})
				if len(result) != 0 {
					t.Errorf("query returned late result: %q", result)
				}
				results <- err
			}()
			want := executionipc.ErrUnavailable
			select {
			case <-started:
			case <-ctx.Done():
				t.Fatal("query did not start")
			}
			if loss == "disconnect" {
				close(disconnected)
			} else {
				registry.Revoke(handle)
				want = executionipc.ErrExecutionRequired
			}
			if err := <-queryCanceled; !errors.Is(err, context.Canceled) {
				t.Fatalf("in-flight query context = %v, want canceled", err)
			}
			if err := <-results; !errors.Is(err, want) {
				t.Fatalf("query error = %v, want %v", err, want)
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
