package main

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

type envOutcome struct {
	OperationID string  `json:"operationId"`
	Status      string  `json:"status"`
	ExitCode    *uint32 `json:"exitCode,omitempty"`
}

type envAdmission struct {
	envOutcome
	Target *transport.PeerTarget `json:"target"`
	Read   *transport.PeerTarget `json:"read"`
	Write  *transport.PeerTarget `json:"write"`
}

type envExecutionCall func(context.Context, ...string) (json.RawMessage, error)

// startEnv sends exactly one admission request. Only a fresh admission can contain
// grants; a replay or a recovered receipt must never reach a peer OPEN.
func startEnv(ctx, admissionCtx context.Context, op executionipc.Operation, call envExecutionCall, operands ...string) (envAdmission, int64, error) {
	key := uuid.New()
	args := append([]string{"start", key}, operands...)
	if protocol.ValidateExecutionArguments(string(op), args) != nil {
		return envAdmission{}, 0, executionipc.ErrInvalidArguments
	}
	data, err := call(admissionCtx, args...)
	if errors.Is(err, executionipc.ErrForbidden) || errors.Is(err, executionipc.ErrInvalidArguments) || errors.Is(err, executionipc.ErrUnavailable) {
		return envAdmission{}, 0, err
	}
	var admission envAdmission
	if err != nil || json.Unmarshal(data, &admission) != nil || !id.Valid(admission.OperationID) {
		// The start response was lost before we could use any grant. Reconcile by
		// the original key, never by submitting another start.
		noteEnvNotStarted(ctx, key, call)
		admission = envAdmission{envOutcome: awaitEnvOutcome(ctx, key, call)}
	} else if admission.Status != "" {
		if admission.Status == "PENDING" {
			admission.envOutcome = awaitEnvOutcome(ctx, admission.OperationID, call)
		}
		admission = envAdmission{envOutcome: admission.envOutcome}
	}
	number, err := id.Parse(admission.OperationID)
	if err != nil {
		return envAdmission{}, 0, executionipc.Diagnostic("environment operation outcome is unknown (requestKey " + key + ")")
	}
	return admission, number, nil
}

func noteEnvNotStarted(ctx context.Context, reference string, call envExecutionCall) {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	if _, err := call(ctx, "not-started", reference); err != nil {
		slog.Warn("env operation non-start evidence was not accepted")
	}
}

func awaitEnvOutcome(ctx context.Context, reference string, call envExecutionCall) envOutcome {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	var operationID string
	if id.Valid(reference) {
		operationID = reference
	}
	for delay := 250 * time.Millisecond; ctx.Err() == nil; delay = min(2*delay, time.Second) {
		data, err := call(ctx, "status", reference)
		var result envOutcome
		if err != nil || json.Unmarshal(data, &result) != nil || !id.Valid(result.OperationID) ||
			(operationID != "" && result.OperationID != operationID) || result.Status == "" {
			break
		}
		operationID = result.OperationID
		if result.Status != "PENDING" {
			return result
		}
		timer := time.NewTimer(delay)
		select {
		case <-timer.C:
		case <-ctx.Done():
			timer.Stop()
		}
	}
	return envOutcome{OperationID: operationID, Status: "UNKNOWN"}
}
