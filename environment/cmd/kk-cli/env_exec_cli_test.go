package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"reflect"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestEnvExecStreamsAndReturnsRemoteExit(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, err := registry.Issue(executionipc.Identity{ExecutionID: "execution", TurnID: "turn", CWD: t.TempDir()}, executionipc.EnvExec)
	if err != nil {
		t.Fatal(err)
	}
	server, err := executionipc.Listen(registry, func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		t.Fatal("env exec must use the streaming handler")
		return nil, nil
	}, func(_ context.Context, _ executionipc.Identity, request executionipc.ExecRequest, stdout, stderr io.Writer) (executionipc.ExecResult, error) {
		if request.Target != "target" || request.Workdir != "/workspace" || !reflect.DeepEqual(request.Argv, []string{"tool", "--flag", "value"}) || len(request.Stdin) != 0 {
			t.Errorf("unexpected exec request: %+v", request)
		}
		_, _ = io.WriteString(stdout, "stdout\n")
		_, _ = io.WriteString(stderr, "stderr\n")
		code := uint32(7)
		return executionipc.ExecResult{OperationID: "operation-7", Status: executionipc.ExecExited, ExitCode: &code}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var stdout, stderr bytes.Buffer
	err = runEnvExec(ctx, []string{"--env", "target", "--workdir", "/workspace", "--", "tool", "--flag", "value"}, &stdout, &stderr)
	var exitErr *remoteExitError
	if !errors.As(err, &exitErr) || exitErr.code != 7 {
		t.Fatalf("error=%v, want remote exit 7", err)
	}
	if stdout.String() != "stdout\n" || stderr.String() != "stderr\n" {
		t.Fatalf("stdout=%q stderr=%q", stdout.String(), stderr.String())
	}
}

func TestEnvExecRejectsMissingCommand(t *testing.T) {
	err := runEnvExec(context.Background(), []string{"--env", "target", "--workdir", "/workspace", "--"}, io.Discard, io.Discard)
	if err == nil {
		t.Fatal("missing command was accepted")
	}
}
