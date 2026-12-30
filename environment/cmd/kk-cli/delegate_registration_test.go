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
	operations := executionipc.StudioExecutionOperations()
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
	handler := executionTools(forward, nil, nil, nil, nil, nil, nil)
	identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
	validArgs := map[executionipc.Operation][]string{
		executionipc.WorkspaceInspect: {"1"},
		executionipc.ThreadWait:       {"1", "--key", "11111111-1111-4111-8111-111111111111"},
		"schedule.disable":            {"3", "--expect-version", "7"},
	}
	for op, args := range validArgs {
		if _, err := handler(t.Context(), identity, executionipc.Request{Operation: op, Args: args}); err != nil {
			t.Errorf("%s forward failed: %v", op, err)
		}
		if _, err := handler(t.Context(), identity, executionipc.Request{Operation: op, Args: []string{"--bad", "1"}}); !errors.Is(err, executionipc.ErrInvalidArguments) {
			t.Errorf("%s invalid args error = %v", op, err)
		}
	}
	if calls != len(validArgs) {
		t.Fatalf("forward calls = %d, want %d", calls, len(validArgs))
	}
}
