package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
)

// Runs the compiled CLI as the process.exec child and verifies its scoped loopback request,
// identity-only handler boundary, JSON output, and rejection after the invocation grant is revoked.
func TestCompiledEnvListUsesRevocableExecutionIPC(t *testing.T) {
	binary := buildCLIForTest(t)
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: "execution-1", TurnID: "turn-1", CWD: t.TempDir()}
	handle, err := registry.Issue(identity, executionipc.EnvList)
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	server, err := executionipc.Listen(registry, func(_ context.Context, got executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		calls.Add(1)
		if got != identity || request.Operation != executionipc.EnvList || len(request.Args) != 0 {
			t.Errorf("unexpected scoped call identity=%#v request=%#v", got, request)
		}
		return json.RawMessage(`[{"id":"local","name":"Local"}]`), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()

	runCLI := func(bearer string, args ...string) ([]byte, error) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if len(args) == 0 {
			args = []string{"env", "list"}
		}
		command := exec.CommandContext(ctx, binary, args...)
		command.Env = append(os.Environ(), executionipc.AddressEnv+"="+server.Addr(), executionipc.HandleEnv+"="+bearer)
		return command.CombinedOutput()
	}

	output, err := runCLI(handle)
	if err != nil {
		t.Fatalf("compiled kk-cli env list failed: %v, output=%q", err, output)
	}
	if string(output) != "[{\"id\":\"local\",\"name\":\"Local\"}]\n" {
		t.Fatalf("compiled kk-cli output = %q", output)
	}
	if calls.Load() != 1 {
		t.Fatalf("handler calls = %d, want one", calls.Load())
	}

	// An issued env.list grant cannot cross the operation boundary to env.cp.
	output, err = runCLI(handle, "env", "cp", "--from", "33333333-3333-4333-8333-333333333333", "--to", "44444444-4444-4444-8444-444444444444", "/a", "/b")
	if err == nil || !strings.Contains(string(output), "not permitted") {
		t.Fatalf("out-of-scope operation error=%v, output=%q", err, output)
	}
	if calls.Load() != 1 {
		t.Fatalf("handler calls after out-of-scope request = %d, want one", calls.Load())
	}

	registry.Revoke(handle)
	for _, bearer := range []struct {
		name  string
		token string
	}{
		{name: "revoked", token: handle},
		{name: "absent"},
	} {
		t.Run(bearer.name, func(t *testing.T) {
			output, err := runCLI(bearer.token)
			var exit *exec.ExitError
			if !errors.As(err, &exit) || exit.ExitCode() == 0 {
				t.Fatalf("CLI error=%v, output=%q, want non-zero rejection", err, output)
			}
			if !strings.Contains(string(output), "execution handle") {
				t.Fatalf("rejection output=%q, want execution-handle diagnostic", output)
			}
		})
	}
	if calls.Load() != 1 {
		t.Fatalf("handler calls after rejected handles = %d, want one", calls.Load())
	}

	// Confirm the generated binary is a standalone artifact rather than the in-process test runner.
	if info, err := os.Stat(binary); err != nil || info.Size() == 0 {
		t.Fatalf("compiled CLI binary stat = %v, err=%v", info, err)
	}
}
