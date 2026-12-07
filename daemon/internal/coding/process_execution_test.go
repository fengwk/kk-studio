package coding

import (
	"context"
	"encoding/json"
	"io"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/runtime"
)

// Injects only the per-invocation grant and prepends the distribution to PATH after login startup.
func TestProcessExecutionInjectsScopedCLIGrant(t *testing.T) {
	registry := new(executionipc.Registry)
	executionCWD := t.TempDir()
	server, err := executionipc.Listen(registry, func(_ context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if identity.ExecutionID != "execution" || identity.TurnID != "turn" || identity.CWD != executionCWD || (request.Operation != executionipc.EnvList && request.Operation != executionipc.SpaceInspect) {
			t.Errorf("IPC request identity=%#v request=%#v", identity, request)
		}
		return json.RawMessage(`{"ok":true}`), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	workdir := t.TempDir()
	cliDir := filepath.Join(t.TempDir(), "cli dir")
	var captured native.ProcessSpec
	process := &fakeProcess{
		stdout: io.NopCloser(strings.NewReader("")), stderr: io.NopCloser(strings.NewReader("")),
		wait: func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil }, spec: &captured,
	}
	supervisor := startSupervisor{start: func(_ context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
		if len(spec.Env) != 2 || !strings.HasPrefix(spec.Env[1], executionipc.HandleEnv+"=") {
			t.Fatal("process environment is missing its execution overrides")
		}
		handle := strings.TrimPrefix(spec.Env[1], executionipc.HandleEnv+"=")
		if _, err := executionipc.Call(context.Background(), server.Addr(), handle, executionipc.Request{Operation: executionipc.EnvList}); err != nil {
			t.Fatalf("active invocation grant rejected its permitted operation: %v", err)
		}
		if _, err := executionipc.Call(context.Background(), server.Addr(), handle, executionipc.Request{Operation: executionipc.SpaceInspect}); err != nil {
			t.Fatalf("active invocation grant rejected its other permitted operation: %v", err)
		}
		return fakeSupervisor{process}.Start(context.Background(), spec)
	}}
	provider := testProvider(t)
	_, err = provider.executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "invocation"}, runtime.CapabilityContext{
		Config: config.DaemonConfig{DataDir: t.TempDir()}, Processes: supervisor,
		Execution: runtime.ExecutionIdentity{ExecutionID: "execution", TurnID: "turn", CWD: executionCWD}, ExecutionRegistry: registry,
		ExecutionIPCAddress: server.Addr(), CLIExecutable: filepath.Join(cliDir, "kk-cli"),
	}, "true", workdir)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(captured.Args[1], `export PATH="$kk_cli_dir:$PATH"`) || captured.Args[4] != filepath.ToSlash(cliDir) {
		t.Fatalf("login-safe PATH prefix missing from shell command: %q", captured.Args[1])
	}
	var handle string
	for _, value := range captured.Env {
		if strings.HasPrefix(value, executionipc.HandleEnv+"=") {
			handle = strings.TrimPrefix(value, executionipc.HandleEnv+"=")
		}
		if strings.HasPrefix(value, "Bearer ") {
			t.Fatal("bearer was exposed as a process environment value")
		}
	}
	if handle == "" {
		t.Fatal("execution grant handle was not injected")
	}
	if _, err := executionipc.Call(context.Background(), server.Addr(), handle, executionipc.Request{Operation: executionipc.EnvList}); err == nil {
		t.Fatal("invocation grant remained usable after process.exec returned")
	}
}
