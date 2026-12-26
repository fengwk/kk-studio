package coding

import (
	"context"
	"encoding/json"
	"io"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// Injects only the per-invocation grant and prepends the distribution to PATH after login startup.
func TestProcessExecutionInjectsScopedCLIGrant(t *testing.T) {
	registry := new(executionipc.Registry)
	executionCWD := t.TempDir()
	server, err := executionipc.Listen(registry, func(_ context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if identity.ExecutionID != "execution" || identity.TurnID != "turn" || identity.CWD != executionCWD ||
			(request.Operation != executionipc.EnvList && request.Operation != executionipc.SpaceInspect && !request.Operation.IsLSPQuery()) {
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
		for _, op := range []executionipc.Operation{executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile} {
			if _, err := executionipc.Call(context.Background(), server.Addr(), handle, executionipc.Request{Operation: op}); err != nil {
				t.Fatalf("active invocation grant rejected %s: %v", op, err)
			}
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

// The issued handle must not reach progress or the captured output, whether the
// preview is inline or spilled and wherever a read splits the handle.
func TestProcessExecutionRedactsHandleAcrossReadChunks(t *testing.T) {
	for _, tc := range []struct {
		name   string
		filler string
	}{
		{name: "inline"},
		{name: "spilled", filler: strings.Repeat("ordinary output\n", inlineOutputLines)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			workdir := t.TempDir()
			var handle, want, prefix, suffix string
			supervisor := startSupervisor{start: func(_ context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
				for _, entry := range spec.Env {
					if value, ok := strings.CutPrefix(entry, executionipc.HandleEnv+"="); ok {
						handle = value
					}
				}
				if len(handle) < 6 {
					t.Fatal("execution handle missing from process environment")
				}
				prefix = "before [REDACTED]\n"
				suffix = "\nafter [REDACTED] near match " + handle[:5]
				want = prefix + tc.filler + suffix
				stream := io.NopCloser(io.MultiReader(
					strings.NewReader("before "+handle[:5]),
					strings.NewReader(handle[5:]+"\n"+tc.filler+"\nafter "+handle[:7]),
					strings.NewReader(handle[7:]+" near match "+handle[:5]),
				))
				process := &fakeProcess{
					stdout: stream, stderr: io.NopCloser(strings.NewReader("")),
					wait: func(context.Context) (native.ProcessExit, error) { return testProcessExit(0), nil },
				}
				if tc.filler != "" {
					process.stdout, process.stderr = process.stderr, process.stdout
				}
				return process, nil
			}}
			var progress strings.Builder
			provider := testProvider(t)
			result, err := provider.executeProcess(context.Background(), runtime.CapabilityCall{InvocationID: "redact"}, runtime.CapabilityContext{
				Processes: supervisor,
				Progress: func(r runtime.CapabilityResult) error {
					progress.WriteString(r.Contents[0].Text)
					return nil
				},
				Execution: runtime.ExecutionIdentity{ExecutionID: "execution", TurnID: "turn", CWD: workdir}, ExecutionRegistry: new(executionipc.Registry),
				ExecutionIPCAddress: "127.0.0.1:1", CLIExecutable: filepath.Join(workdir, "kk-cli"),
			}, "true", workdir)
			if err != nil || result.Error {
				t.Fatal("shell execution failed")
			}
			if progress.String() != want {
				t.Error("progress did not redact only the full handle")
			}
			preview := result.Contents[0].Text
			if strings.Contains(preview, handle) || !strings.HasPrefix(preview, prefix) || !strings.Contains(preview, suffix) {
				t.Error("preview did not redact the handle or preserve surrounding output")
			}
			if tc.filler != "" {
				var details struct {
					TextOutput struct{ Path string }
				}
				if json.Unmarshal(result.Details, &details) != nil || details.TextOutput.Path == "" {
					t.Fatal("shell output did not spill")
				}
				if readManagedText(t, provider, workdir, details.TextOutput.Path) != want {
					t.Error("temp capture did not redact only the full handle")
				}
			}
		})
	}
}
