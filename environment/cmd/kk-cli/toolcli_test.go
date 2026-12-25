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

func TestToolCLIUsesExecutionIPCAndNormalizesArguments(t *testing.T) {
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: "execution-tools", TurnID: "turn-tools", CWD: t.TempDir()}
	handle, err := registry.Issue(identity, executionipc.MCPList, executionipc.MCPCall)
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
			return json.RawMessage(`{"tools":[{"target":"local","name":"echo","description":"Echo","inputSchema":{"type":"object","properties":{}}}]}`), nil
		}
		return json.RawMessage(`{"contents":[{"type":"text","text":"ok"}],"error":false}`), nil
	})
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
	listRequest := <-requests
	if listRequest.Operation != executionipc.MCPList || !reflect.DeepEqual(listRequest.Args, []string{"local"}) {
		t.Fatalf("list wire request = %#v", listRequest)
	}
	if !strings.Contains(out.String(), "local.echo(): Promise<unknown>") || strings.Contains(out.String(), "inputSchema") {
		t.Fatalf("list should render a TypeScript signature, not wire JSON: %s", out.String())
	}

	out.Reset()
	if err := run(ctx, []string{"mcp", "call", "local.echo", "--count", "12", "--label=001"}, &out, nil); err != nil {
		t.Fatal(err)
	}
	callRequest := <-requests
	want := []string{"local.echo", "count=12", "label=001"}
	if callRequest.Operation != executionipc.MCPCall || !reflect.DeepEqual(callRequest.Args, want) {
		t.Fatalf("call wire request = %#v, want args %q", callRequest, want)
	}
	if out.String() != "ok\n" {
		t.Fatalf("call should render direct text, got: %q", out.String())
	}
}

func TestToolCLIUsesJSONArgumentFormAndReturnsStructuredErrors(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, err := registry.Issue(executionipc.Identity{ExecutionID: "exec", TurnID: "turn", CWD: t.TempDir()}, executionipc.PluginCall)
	if err != nil {
		t.Fatal(err)
	}
	requests := make(chan executionipc.Request, 1)
	server, err := executionipc.Listen(registry, func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if request.Operation != executionipc.PluginCall {
			t.Errorf("unexpected operation %q", request.Operation)
		}
		requests <- request
		return json.RawMessage(`{"contents":[{"type":"text","text":"secret provider failure detail"}],"error":true}`), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var out strings.Builder
	err = run(ctx, []string{"plugin", "call", "demo.run", "--args", `{"enabled":true}`}, &out, nil)
	var failure *toolcli.CLIError
	if !errors.As(err, &failure) || failure.Target != "demo" || failure.Tool != "run" || failure.Issue != "secret provider failure detail" {
		t.Fatalf("tool failure should report the tool's own issue, got %#v (%v)", failure, err)
	}
	request := <-requests
	if !reflect.DeepEqual(request.Args, []string{"demo.run", "--args", `{"enabled":true}`}) {
		t.Fatalf("JSON args should be forwarded canonically: %#v", request.Args)
	}
	if !strings.Contains(string(failure.JSON()), "secret provider failure detail") || out.Len() != 0 {
		t.Fatalf("tool issue was not reported to the caller: %s / %s", failure.JSON(), out.String())
	}

	secret := strings.Repeat("s", (1<<20)+1024)
	err = run(ctx, []string{"plugin", "call", "demo.run", "text=" + secret}, &out, nil)
	var cliErr *toolcli.CLIError
	if !errors.As(err, &cliErr) || cliErr.Target != "demo" || cliErr.Tool != "run" || cliErr.Issue != "tool arguments exceed the local execution request limit" {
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
			handle, err := registry.Issue(executionipc.Identity{ExecutionID: "exec", TurnID: "turn", CWD: t.TempDir()}, executionipc.PluginCall)
			if err != nil {
				t.Fatal(err)
			}
			server, err := executionipc.Listen(registry, func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
				return json.RawMessage(tc.result), nil
			})
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			t.Setenv(executionipc.AddressEnv, server.Addr())
			t.Setenv(executionipc.HandleEnv, handle)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			var out strings.Builder
			err = run(ctx, []string{"plugin", "call", "demo.run"}, &out, nil)
			var failure *toolcli.CLIError
			if !errors.As(err, &failure) || failure.Target != "demo" || failure.Tool != "run" || failure.Issue != tc.issue || out.Len() != 0 {
				t.Fatalf("tool call error = %#v, stdout %q", failure, out.String())
			}
		})
	}
}
