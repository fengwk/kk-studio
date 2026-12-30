package main

import (
	"bytes"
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
func TestCompiledSpaceShowUsesRevocableExecutionIPC(t *testing.T) {
	binary := buildCLIForTest(t)
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
	handle, revoke, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	server, err := executionipc.Listen(registry, func(_ context.Context, got executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		calls.Add(1)
		if got != identity || request.Operation != executionipc.SpaceShow || len(request.Args) != 0 {
			t.Errorf("unexpected scoped call identity=%#v request=%#v", got, request)
		}
		return json.RawMessage(`[{"id":"9007199254740995","name":"Local"}]`), nil
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()

	runCLI := func(bearer string) ([]byte, []byte, error) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		command := exec.CommandContext(ctx, binary, "--json", "space", "profile", "show")
		command.Env = append(os.Environ(), executionipc.AddressEnv+"="+server.Addr(), executionipc.HandleEnv+"="+bearer)
		var stderr bytes.Buffer
		command.Stderr = &stderr
		output, err := command.Output()
		return output, stderr.Bytes(), err
	}

	output, stderr, err := runCLI(handle)
	if err != nil {
		t.Fatalf("compiled kk-cli space profile show failed: %v, output=%q", err, output)
	}
	if string(output) != "[{\"id\":\"9007199254740995\",\"name\":\"Local\"}]\n" || len(stderr) != 0 {
		t.Fatalf("compiled kk-cli output = %q", output)
	}
	if calls.Load() != 1 {
		t.Fatalf("handler calls = %d, want one", calls.Load())
	}

	revoke()
	for _, bearer := range []struct {
		name  string
		token string
	}{
		{name: "revoked", token: handle},
		{name: "absent"},
	} {
		t.Run(bearer.name, func(t *testing.T) {
			output, stderr, err := runCLI(bearer.token)
			var exit *exec.ExitError
			if !errors.As(err, &exit) || exit.ExitCode() != 1 || len(output) != 0 {
				t.Fatalf("CLI error=%v, stdout=%q, want status 1 and no output", err, output)
			}
			var diagnostic struct{ Code, Outcome, Message string }
			if json.Unmarshal(stderr, &diagnostic) != nil || diagnostic.Code != "EXECUTION_REQUIRED" ||
				diagnostic.Outcome != "NOT_STARTED" || !strings.Contains(diagnostic.Message, "execution handle") {
				t.Fatalf("rejection stderr=%q, want structured execution-handle diagnostic", stderr)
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
	identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
	handle, _, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	const (
		localID  int64 = 333
		targetID       = "444"
	)
	target := json.RawMessage(`{"operationId":"9007199254740995","target":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`)
	copyRuntime := &unavailableCopyRuntime{target: json.RawMessage(`{"operationId":"9007199254740996","write":{"environmentId":"` + targetID + `","daemonInstanceId":"daemon-instance","publicKey":"peer-key","p2p":{"stunUrls":["stun:example.invalid"],"daemonUdpPort":3478}}}`)}
	copyHandler := withDaemonCopy(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		return nil, errors.New("unexpected non-copy execution request")
	}, copyRuntime, localID)
	var execCalls, nonStarts atomic.Int32
	execHandler := execDaemon{
		forward: func(_ context.Context, _ executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
			if len(req.Args) == 2 && req.Args[0] == "not-started" && req.Args[1] == "9007199254740995" {
				nonStarts.Add(1)
				return json.RawMessage(`{"confirmed":true}`), nil
			}
			if len(req.Args) != 4 || req.Args[0] != "start" || req.Args[2] != targetID {
				t.Errorf("unexpected exec control call: %v", req.Args)
			}
			execCalls.Add(1)
			return target, nil
		},
		openPeer: func(context.Context, transport.PeerTarget) (*mux.Session, func(), error) {
			return nil, nil, executionipc.ErrUnavailable
		},
	}.execute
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
		{name: "exec", args: []string{"environment", "exec", "444", "--cwd", "/workspace", "--", "command"}},
		{name: "copy", args: []string{"environment", "copy", "--from", "333", "--to", "444", "--src", "/source", "--dst", "/destination"}},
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
	if got := nonStarts.Load(); got != 1 {
		t.Fatalf("exec not-started evidence count = %d, want one", got)
	}
	if len(copyRuntime.requests) != 2 || copyRuntime.requests[0].Args[0] != "start" || len(copyRuntime.requests[1].Args) != 2 || copyRuntime.requests[1].Args[0] != "not-started" || copyRuntime.requests[1].Args[1] != "9007199254740996" {
		t.Fatalf("copy execution requests = %#v; want start then not-started evidence", copyRuntime.requests)
	}
}
