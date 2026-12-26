package executionipc

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"testing"
)

// A call grant becomes unusable immediately when its context is canceled.
func TestIssueForCallRevokesOnCancellation(t *testing.T) {
	registry := new(Registry)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	handle, revoke, err := IssueForCall(ctx, registry, Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	defer revoke()
	server, err := Listen(registry, func(context.Context, Identity, Request) (json.RawMessage, error) {
		t.Error("canceled handle reached the call handler")
		return nil, ErrUnavailable
	}, func(context.Context, Identity, ExecRequest, io.Writer, io.Writer) (ExecResult, error) {
		t.Error("canceled handle reached the exec handler")
		return ExecResult{}, ErrUnavailable
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	cancel()
	assertInactiveHandle(t, server.Addr(), handle)
}

func assertInactiveHandle(t *testing.T, addr, handle string) {
	t.Helper()
	for _, op := range []Operation{SpaceInspect, SessionHistory, SessionExport, EnvList, EnvCopy, MCPList, MCPCall,
		PluginList, PluginCall, LSPGotoDefinition, LSPWorkspaceSymbols, LSPJavaDecompile} {
		if _, err := Call(t.Context(), addr, handle, Request{Operation: op}); !errors.Is(err, ErrExecutionRequired) {
			t.Errorf("%s with inactive handle = %v, want execution required", op, err)
		}
	}
	request := ExecRequest{Target: "target", Workdir: testCWD(t), Argv: []string{"command"}}
	if _, err := CallExec(t.Context(), addr, handle, request, io.Discard, io.Discard); !errors.Is(err, ErrExecutionRequired) {
		t.Errorf("env.exec with inactive handle = %v, want execution required", err)
	}
}
