package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"slices"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestExecLostAdmissionReconcilesByOriginalKey(t *testing.T) {
	for _, tc := range []struct {
		name    string
		receipt string
		unknown bool
	}{
		{"receipt", `{"operationId":"9007199254740993","status":"NOT_STARTED"}`, false},
		{"unconfirmed", `{}`, true},
		{"invalid numeric reference", `{"operationId":"01","status":"EXITED","exitCode":0}`, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var key string
			var phases []string
			d := execDaemon{forward: func(_ context.Context, _ executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
				phases = append(phases, req.Args[0])
				switch req.Args[0] {
				case "start":
					key = req.Args[1]
					if !uuid.Canonical(key) {
						t.Fatal("missing start request key")
					}
					return nil, context.DeadlineExceeded
				case "not-started", "status":
					if req.Args[1] != key {
						t.Fatal("recovery changed the request key")
					}
					return json.RawMessage(tc.receipt), nil
				default:
					t.Fatal("unexpected recovery phase")
					return nil, nil
				}
			}}
			result, err := d.execute(t.Context(), executionipc.Identity{ExecutionID: 11, ControlID: 12}, executionipc.ExecRequest{Target: "333", Workdir: "/work", Argv: []string{"tool"}}, io.Discard, io.Discard)
			if !slices.Equal(phases, []string{"start", "not-started", "status"}) {
				t.Fatalf("phases: %v", phases)
			}
			if tc.unknown {
				if err == nil || !strings.Contains(err.Error(), "unknown") || result.ExitCode != nil {
					t.Fatalf("expected unknown outcome, got %+v %v", result, err)
				}
			} else if err != nil || result.Status != executionipc.ExecNotStarted || result.OperationID != "9007199254740993" {
				t.Fatalf("receipt was not recovered: %+v %v", result, err)
			}
		})
	}
}

func TestEnvReplayNeverReusesGrant(t *testing.T) {
	identity := executionipc.Identity{ExecutionID: 11, ControlID: 12}
	d := execDaemon{forward: func(_ context.Context, _ executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if req.Args[0] != "start" {
			t.Fatal("terminal replay must not generate additional control calls")
		}
		return json.RawMessage(`{"operationId":"9","status":"EXITED","exitCode":23,"target":{"environmentId":"333"}}`), nil
	}}
	result, err := d.execute(t.Context(), identity, executionipc.ExecRequest{Target: "333", Workdir: "/work", Argv: []string{"tool"}}, io.Discard, io.Discard)
	if err != nil || result.OperationID != "9" || result.Status != executionipc.ExecExited || result.ExitCode == nil || *result.ExitCode != 23 {
		t.Fatalf("exec replay: %+v %v", result, err)
	}
	core := &unavailableCopyRuntime{target: json.RawMessage(`{"operationId":"9223372036854775807","status":"COMPLETE","write":{"environmentId":"444"}}`)}
	data, err := runDaemonCopy(t.Context(), core, identity, 333, copyRequest{from: "333", to: "444", src: "/src", dst: "/dst"})
	if err != nil || copyCLIResult(data) != nil || len(core.requests) != 1 || !uuid.Canonical(core.requests[0].Args[1]) {
		t.Fatalf("copy replay: %s %v", data, err)
	}
}

func TestEnvOutcomeRejectsUnrelatedReceipt(t *testing.T) {
	outcome := awaitEnvOutcome(t.Context(), "9", func(_ context.Context, args ...string) (json.RawMessage, error) {
		if !slices.Equal(args, []string{"status", "9"}) {
			return nil, errors.New("unexpected phase")
		}
		return json.RawMessage(`{"operationId":"10","status":"COMPLETE"}`), nil
	})
	if outcome.OperationID != "9" || outcome.Status != "UNKNOWN" {
		t.Fatalf("unrelated receipt: %+v", outcome)
	}
}
