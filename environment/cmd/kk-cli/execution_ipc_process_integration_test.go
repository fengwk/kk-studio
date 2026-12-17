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

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/transport"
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

// Runs the compiled CLI against the real execution IPC listener to preserve ErrUnavailable across both command routes.
func TestCompiledEnvExecAndCopyPreserveUnavailable(t *testing.T) {
	binary := buildCLIForTest(t)
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: "execution-unavailable", TurnID: "turn-unavailable", CWD: t.TempDir()}
	handle, err := registry.Issue(identity, executionipc.EnvExec, executionipc.EnvCopy)
	if err != nil {
		t.Fatal(err)
	}
	const (
		localID  = "33333333-3333-4333-8333-333333333333"
		targetID = "44444444-4444-4444-8444-444444444444"
	)
	target := json.RawMessage(`{"target":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`)
	copyRuntime := &unavailableCopyRuntime{target: json.RawMessage(`{"write":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`)}
	copyHandler := withCapability(withDaemonCopy(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		return nil, errors.New("unexpected non-copy execution request")
	}, copyRuntime, localID), func(string) bool { return true }, "file", executionipc.EnvCopy)
	var execCalls atomic.Int32
	execHandler := withExecCapability(execDaemon{
		forward: func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
			execCalls.Add(1)
			return target, nil
		},
		openPeer: func(context.Context, transport.PeerTarget) (*mux.Session, func(), error) {
			return nil, nil, executionipc.ErrUnavailable
		},
	}.execute, func(string) bool { return true })
	server, err := executionipc.Listen(registry, copyHandler, execHandler)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()

	runCLI := func(args ...string) ([]byte, error) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		command := exec.CommandContext(ctx, binary, args...)
		command.Env = append(os.Environ(), executionipc.AddressEnv+"="+server.Addr(), executionipc.HandleEnv+"="+handle)
		return command.CombinedOutput()
	}
	for _, test := range []struct {
		name string
		args []string
	}{
		{name: "exec", args: []string{"env", "exec", "--env", "44444444-4444-4444-8444-444444444444", "--workdir", "/workspace", "--", "command"}},
		{name: "copy", args: []string{"env", "cp", "--from", "33333333-3333-4333-8333-333333333333", "--to", "44444444-4444-4444-8444-444444444444", "/source", "/destination"}},
	} {
		t.Run(test.name, func(t *testing.T) {
			output, err := runCLI(test.args...)
			var exit *exec.ExitError
			if !errors.As(err, &exit) || exit.ExitCode() == 0 {
				t.Fatalf("CLI error=%v, output=%q; want a non-zero unavailable result", err, output)
			}
			if !strings.Contains(string(output), executionipc.ErrUnavailable.Error()) {
				t.Fatalf("CLI output=%q; want %q", output, executionipc.ErrUnavailable)
			}
		})
	}
	if got := execCalls.Load(); got != 1 {
		t.Fatalf("exec target requests = %d, want one", got)
	}
	if len(copyRuntime.requests) != 2 || copyRuntime.requests[0].Args[0] != "start" || copyRuntime.requests[1].Args[0] != "not-started" {
		t.Fatalf("copy execution requests = %#v; want start then not-started evidence", copyRuntime.requests)
	}
}
