package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"reflect"
	"runtime"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestEnvExecStreamsAndReturnsRemoteExit(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: "execution", ControlID: "turn", CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	server, err := executionipc.Listen(registry, func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		t.Fatal("env exec must use the streaming handler")
		return nil, nil
	}, func(_ context.Context, _ executionipc.Identity, request executionipc.ExecRequest, stdout, stderr io.Writer) (executionipc.ExecResult, error) {
		if request.Target != "123" || request.Workdir != "/workspace" || !reflect.DeepEqual(request.Argv, []string{"tool", "--flag", "value"}) {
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
	err = runCommand(ctx, []string{"env", "exec", "123", "--cwd", "/workspace", "--", "tool", "--flag", "value"}, false, &stdout, &stderr, nil)
	var exitErr *remoteExitError
	if !errors.As(err, &exitErr) || exitErr.code != 7 {
		t.Fatalf("error=%v, want remote exit 7", err)
	}
	if stdout.String() != "stdout\n" || stderr.String() != "stderr\n" {
		t.Fatalf("stdout=%q stderr=%q", stdout.String(), stderr.String())
	}
}

// A POSIX exit status keeps only the low 8 bits, so passing on code 256 would report success.
func TestEnvExecReportsExitCodeThatLocalStatusCannotHold(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: "execution", ControlID: "turn", CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	code := uint32(0)
	server, err := executionipc.Listen(registry, nil, func(context.Context, executionipc.Identity, executionipc.ExecRequest, io.Writer, io.Writer) (executionipc.ExecResult, error) {
		return executionipc.ExecResult{OperationID: "operation-8", Status: executionipc.ExecExited, ExitCode: &code}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	for _, tc := range []struct {
		code    uint32
		message string
	}{
		{code: 255},
		{code: 256, message: "remote command exited with status 256 (operationId operation-8)"},
		{code: 3221225477, message: "remote command exited with status 3221225477 (operationId operation-8)"},
	} {
		code = tc.code
		err := runCommand(t.Context(), []string{"env", "exec", "123", "--cwd", "/workspace", "--", "tool"}, false, io.Discard, io.Discard, nil)
		var exitErr *remoteExitError
		if tc.message == "" || runtime.GOOS == "windows" {
			if !errors.As(err, &exitErr) || exitErr.code != tc.code {
				t.Errorf("remote exit %d: error = %v, want it passed on", tc.code, err)
			}
			continue
		}
		if err == nil || errors.As(err, &exitErr) || err.Error() != tc.message {
			t.Errorf("remote exit %d: error = %v, want %q", tc.code, err, tc.message)
		}
	}
}

func TestEnvExecRejectsMissingCommand(t *testing.T) {
	err := runCommand(context.Background(), []string{"env", "exec", "123", "--cwd", "/workspace", "--"}, false, io.Discard, io.Discard, nil)
	if err == nil {
		t.Fatal("missing command was accepted")
	}
}
