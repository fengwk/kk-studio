package main

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

func TestProductionDelegateOperationsRegisteredAndForwardedOnce(t *testing.T) {
	registrations := productionRegistrations(
		config.DaemonConfig{},
		productionAssembly{},
		transport.NewExecTarget(nil),
		[]capability.Declaration{{ID: "process.exec"}},
		new(transport.ControlConnection))
	byName := make(map[string][]string, len(registrations))
	for _, registration := range registrations {
		byName[registration.Name] = registration.Operations
	}
	operations := []string{
		"workspace.inspect", "workspace.checkpoint", "workspace.diff", "session.create",
		"thread.branch", "thread.send", "thread.stop", "thread.wait",
	}
	for _, operation := range operations {
		for _, name := range []string{"local-agent", "process.exec"} {
			if !slices.Contains(byName[name], operation) {
				t.Errorf("%s must register %s", name, operation)
			}
		}
		for _, name := range []string{"exec", "file"} {
			if slices.Contains(byName[name], operation) {
				t.Errorf("%s must not register %s", name, operation)
			}
		}
	}

	calls := 0
	forward := func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		calls++
		return json.Marshal(map[string]any{"operation": request.Operation})
	}
	handler := executionTools(forward, nil, nil, nil, nil, nil)
	identity := executionipc.Identity{ExecutionID: "e", ControlID: "t", CWD: t.TempDir()}
	validArgs := map[executionipc.Operation][]string{
		executionipc.WorkspaceInspect:    {"--thread", "11111111-1111-4111-8111-111111111111"},
		executionipc.WorkspaceCheckpoint: {"--thread", "11111111-1111-4111-8111-111111111111", "--entry", "22222222-2222-4222-8222-222222222222"},
		executionipc.WorkspaceDiff:       {"--thread", "11111111-1111-4111-8111-111111111111", "--from", "22222222-2222-4222-8222-222222222222", "--to", "33333333-3333-4333-8333-333333333333"},
		executionipc.SessionCreate:       {"--key", "11111111-1111-4111-8111-111111111111", "--agent", "22222222-2222-4222-8222-222222222222", "--environment", "33333333-3333-4333-8333-333333333333", "--title", "T", "--message", "M", "--workspace-mode", "MANAGED"},
		executionipc.ThreadBranch:        {"--key", "11111111-1111-4111-8111-111111111111", "--thread", "22222222-2222-4222-8222-222222222222", "--agent", "33333333-3333-4333-8333-333333333333", "--title", "T", "--message", "M", "--entry", "44444444-4444-4444-8444-444444444444"},
		executionipc.ThreadSend:          {"--key", "11111111-1111-4111-8111-111111111111", "--thread", "22222222-2222-4222-8222-222222222222", "--message", "M", "--control", "44444444-4444-4444-8444-444444444444"},
		executionipc.ThreadStop:          {"--key", "11111111-1111-4111-8111-111111111111", "--thread", "22222222-2222-4222-8222-222222222222", "--control", "44444444-4444-4444-8444-444444444444"},
		executionipc.ThreadWait:          {"--thread", "11111111-1111-4111-8111-111111111111", "--sequence", "1"},
	}
	for op, args := range validArgs {
		if _, err := handler(t.Context(), identity, executionipc.Request{Operation: op, Args: args}); err != nil {
			t.Errorf("%s forward failed: %v", op, err)
		}
		if _, err := handler(t.Context(), identity, executionipc.Request{Operation: op, Args: []string{"--bad", "1"}}); !errors.Is(err, executionipc.ErrInvalidArguments) {
			t.Errorf("%s invalid args error = %v", op, err)
		}
		if err := protocol.ValidateExecutionArguments(string(op), args); err != nil {
			t.Errorf("%s test grammar mismatch: %v", op, err)
		}
	}
	if calls != len(operations) {
		t.Fatalf("forward calls = %d, want %d", calls, len(operations))
	}
}
