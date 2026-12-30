package main

import (
	"context"
	"encoding/json"
	"errors"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

func TestMCPRouteKeepsSourcesAndDottedCoordinatesSeparate(t *testing.T) {
	identity := executionipc.Identity{ExecutionID: 18}
	var studio, local int
	forward := func(_ context.Context, got executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		studio++
		if got != identity {
			t.Fatal("admitted execution identity changed")
		}
		if request.Operation == executionipc.MCPCall && !reflect.DeepEqual(request.Args, []string{"user:a", "--tool", "b.c"}) {
			t.Fatalf("plugin call coordinates changed: %q", request.Args)
		}
		return nil, executionipc.ErrUnavailable
	}
	host := func(_ context.Context, request executionipc.Request, _ func(context.Context) error) (json.RawMessage, error) {
		local++
		if !reflect.DeepEqual(request.Args, []string{"a.b", "--tool", "c"}) {
			t.Fatalf("environment call coordinates changed: %q", request.Args)
		}
		return nil, executionipc.ErrUnavailable
	}
	for _, request := range []executionipc.Request{
		{Operation: executionipc.MCPList},
		{Operation: executionipc.MCPList, Args: []string{"user:a"}},
		{Operation: executionipc.MCPCall, Args: []string{"user:a", "--tool", "b.c"}},
		{Operation: executionipc.MCPCall, Args: []string{"a.b", "--tool", "c"}},
	} {
		if _, err := routeMCP(t.Context(), identity, request, forward, nil, nil, host); !errors.Is(err, executionipc.ErrUnavailable) {
			t.Fatalf("route error = %v", err)
		}
	}
	if studio != 3 || local != 1 {
		t.Fatalf("studio=%d local=%d; want 3, 1 without fallback", studio, local)
	}
}

func TestMCPArgumentParserRejectsAmbiguousInput(t *testing.T) {
	for _, args := range [][]string{
		{"x=1"}, {"--x", "1", "--x=2"}, {"--tool=b"},
		{"--args", `{"x":{"y":1,"y":2}}`}, {"--x", "@"}, {"--x=@"},
	} {
		for _, personal := range []bool{false, true} {
			if _, _, err := normalizeMCPParameters(args, nil, personal); err == nil {
				t.Fatalf("accepted ambiguous %q (personal=%t)", args, personal)
			}
		}
	}
}

func TestToolCLIUsesExecutionIPCAndNormalizesArguments(t *testing.T) {
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: 18, ControlID: 19, CWD: t.TempDir()}
	handle, _, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	requests := make(chan executionipc.Request, 3)
	server, err := executionipc.Listen(registry, func(_ context.Context, got executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if got != identity {
			t.Error("unexpected identity")
		}
		requests <- request
		if request.Operation == executionipc.MCPList {
			return json.RawMessage(`{"server":"local","tools":[{"name":"echo","description":"Echo","inputSchema":{"type":"object","properties":{}}}]}`), nil
		}
		return json.RawMessage(`{"contents":[{"type":"text","text":"ok"}],"error":false}`), nil
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	var out strings.Builder
	if err := run(ctx, []string{"mcp", "list", "local", "--all-parameters"}, &out, nil); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(out.String(), "kk-cli mcp call") {
		t.Fatal("list permission does not imply call permission")
	}
	listRequest := <-requests
	if listRequest.Operation != executionipc.MCPList || !reflect.DeepEqual(listRequest.Args, []string{"local"}) {
		t.Fatalf("list wire request = %#v", listRequest)
	}
	if !strings.Contains(out.String(), "echo(): Promise<unknown>") || strings.Contains(out.String(), "inputSchema") {
		t.Fatalf("list should render a TypeScript signature, not wire JSON: %s", out.String())
	}

	out.Reset()
	if err := run(ctx, []string{"mcp", "call", "local", "--tool", "echo", "--count", "12", "--label=001"}, &out, nil); err != nil {
		t.Fatal(err)
	}
	callRequest := <-requests
	want := []string{"local", "--tool", "echo", "--count", "12", "--label", "001"}
	if callRequest.Operation != executionipc.MCPCall || !reflect.DeepEqual(callRequest.Args, want) {
		t.Fatalf("call wire request = %#v, want args %q", callRequest, want)
	}
	if out.String() != "ok\n" {
		t.Fatalf("call should render direct text, got: %q", out.String())
	}
}

func TestToolCLIUsesJSONArgumentFormAndReturnsStructuredErrors(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: 18, ControlID: 19, CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	requests := make(chan executionipc.Request, 1)
	server, err := executionipc.Listen(registry, func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if request.Operation != executionipc.MCPCall {
			t.Errorf("unexpected operation %q", request.Operation)
		}
		requests <- request
		return json.RawMessage(`{"contents":[{"type":"text","text":"secret provider failure detail"}],"error":true}`), nil
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var out strings.Builder
	err = run(ctx, []string{"mcp", "call", "user:demo", "--tool", "run", "--args", `{"enabled":true}`}, &out, nil)
	var failure *toolcli.CLIError
	if !errors.As(err, &failure) || failure.Target != "user:demo" || failure.Tool != "run" || failure.Issue != "secret provider failure detail" {
		t.Fatalf("tool failure should report the tool's own issue, got %#v (%v)", failure, err)
	}
	request := <-requests
	if !reflect.DeepEqual(request.Args, []string{"user:demo", "--tool", "run", "--args", `{"enabled":true}`}) {
		t.Fatalf("JSON args should be forwarded canonically: %#v", request.Args)
	}
	if !strings.Contains(string(failure.JSON()), "secret provider failure detail") || out.Len() != 0 {
		t.Fatalf("tool issue was not reported to the caller: %s / %s", failure.JSON(), out.String())
	}

	secret := strings.Repeat("s", (1<<20)+1024)
	err = run(ctx, []string{"mcp", "call", "user:demo", "--tool", "run", "--text", secret}, &out, nil)
	var cliErr *toolcli.CLIError
	if !errors.As(err, &cliErr) || cliErr.Target != "user:demo" || cliErr.Tool != "run" || cliErr.Issue != "tool arguments exceed the local execution request limit" {
		t.Fatalf("oversized IPC request should return a structured size error, got %#v (%v)", cliErr, err)
	}
	if strings.Contains(err.Error(), secret) || strings.Contains(string(cliErr.JSON()), secret) {
		t.Fatal("structured IPC error leaked argument contents")
	}
}

func TestToolCLIReportsEnvelopeIssueAndEmptyToolFailure(t *testing.T) {
	cases := []struct {
		name   string
		result string
		issue  string
	}{
		{"studio issue", `{"issue":"Plugin tool not found"}`, "Plugin tool not found"},
		{"empty tool failure", `{"contents":[],"error":true}`, "tool execution failed"},
		{"multi-line tool failure", `{"contents":[{"type":"text","text":"first"},{"type":"text","text":"second"}],"error":true}`, "first\nsecond"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			registry := new(executionipc.Registry)
			handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: 18, ControlID: 19, CWD: t.TempDir()})
			if err != nil {
				t.Fatal(err)
			}
			server, err := executionipc.Listen(registry, func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
				return json.RawMessage(tc.result), nil
			}, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			t.Setenv(executionipc.AddressEnv, server.Addr())
			t.Setenv(executionipc.HandleEnv, handle)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			var out strings.Builder
			err = run(ctx, []string{"mcp", "call", "user:demo", "--tool", "run"}, &out, nil)
			var failure *toolcli.CLIError
			if !errors.As(err, &failure) || failure.Target != "user:demo" || failure.Tool != "run" || failure.Issue != tc.issue || out.Len() != 0 {
				t.Fatalf("tool call error = %#v, stdout %q", failure, out.String())
			}
		})
	}
}
