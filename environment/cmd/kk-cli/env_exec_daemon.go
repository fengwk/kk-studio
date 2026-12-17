package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func (f *executionForwarder) exec(ctx context.Context, identity executionipc.Identity, request executionipc.ExecRequest, stdout, stderr io.Writer) (executionipc.ExecResult, error) {
	f.mu.RLock()
	handler := f.execHandler
	f.mu.RUnlock()
	if handler == nil {
		return executionipc.ExecResult{}, executionipc.ErrUnavailable
	}
	return handler(ctx, identity, request, stdout, stderr)
}

type execDaemon struct {
	forward  executionipc.Handler
	openPeer func(context.Context, transport.PeerTarget) (*mux.Session, func(), error)
}

func daemonExec(core *daemonruntime.Runtime) executionipc.ExecHandler {
	return execDaemon{forward: core.ForwardExecution, openPeer: func(ctx context.Context, target transport.PeerTarget) (*mux.Session, func(), error) {
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			return nil, nil, executionipc.ErrUnavailable
		}
		return connection.PeerSession(ctx, target)
	}}.execute
}

func (d execDaemon) execute(ctx context.Context, identity executionipc.Identity, request executionipc.ExecRequest, stdout, stderr io.Writer) (executionipc.ExecResult, error) {
	id := uuid.New()
	start := &protocol.ExecStart{Workdir: request.Workdir, Argv: request.Argv, Stdin: request.Stdin}
	args := []string{"start", id, request.Target, request.Workdir}
	if !uuid.Canonical(request.Target) || transport.ValidateExecStart(id, start) != nil || protocol.ValidateExecutionArguments(string(executionipc.EnvExec), args) != nil {
		return executionipc.ExecResult{}, executionipc.ErrInvalidArguments
	}
	admission, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	session, release, targeted, err := d.open(admission, identity, args)
	cancel()
	if err != nil {
		switch {
		case errors.Is(err, executionipc.ErrUnavailable):
			return executionipc.ExecResult{}, err
		case !targeted && (errors.Is(err, executionipc.ErrForbidden) || errors.Is(err, executionipc.ErrInvalidArguments)):
			return executionipc.ExecResult{}, err
		default:
			// No exec OPEN has been sent, including if the target response was lost.
			noteEnvNotStarted(ctx, id, func(ctx context.Context, args ...string) (json.RawMessage, error) {
				return d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: args})
			})
			return executionipc.ExecResult{OperationID: id, Status: executionipc.ExecNotStarted}, nil
		}
	}
	defer release()
	result, err := transport.StartExec(ctx, session, id, start, stdout, stderr)
	if err == nil {
		return execResult(id, execStreamStatus(result.State), result.ExitCode), nil
	}
	response := executionipc.ExecResult{OperationID: id, Status: executionipc.ExecUnknown}
	if ctx.Err() != nil {
		return response, err
	}
	outcome := awaitEnvOutcome(ctx, id, func(ctx context.Context, args ...string) (json.RawMessage, error) {
		return d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: args})
	})
	return execResult(id, execReceiptStatus(outcome.Status), outcome.ExitCode), nil
}

func execStreamStatus(state protocol.ExecOutcome_State) executionipc.ExecStatus {
	switch state {
	case protocol.ExecOutcome_EXITED:
		return executionipc.ExecExited
	case protocol.ExecOutcome_TERMINATED:
		return executionipc.ExecTerminated
	case protocol.ExecOutcome_NOT_STARTED:
		return executionipc.ExecNotStarted
	case protocol.ExecOutcome_UNKNOWN:
		return executionipc.ExecUnknown
	default:
		return executionipc.ExecUnknown
	}
}

func execReceiptStatus(state string) executionipc.ExecStatus {
	switch state {
	case "EXITED":
		return executionipc.ExecExited
	case "TERMINATED":
		return executionipc.ExecTerminated
	case "NOT_STARTED":
		return executionipc.ExecNotStarted
	case "UNKNOWN":
		return executionipc.ExecUnknown
	default:
		return executionipc.ExecUnknown
	}
}

func execResult(id string, status executionipc.ExecStatus, exitCode *uint32) executionipc.ExecResult {
	result := executionipc.ExecResult{OperationID: id, Status: status}
	if status == executionipc.ExecExited || status == executionipc.ExecTerminated {
		result.ExitCode = exitCode
	}
	return result
}

func (d execDaemon) open(ctx context.Context, identity executionipc.Identity, args []string) (*mux.Session, func(), bool, error) {
	data, err := d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: args})
	if err != nil {
		return nil, nil, false, err
	}
	var result struct {
		Target transport.PeerTarget `json:"target"`
	}
	if err := json.Unmarshal(data, &result); err != nil || result.Target.EnvironmentID != args[2] {
		return nil, nil, true, errors.New("invalid exec target response")
	}
	session, release, err := d.openPeer(ctx, result.Target)
	return session, release, true, err
}

type envOutcome struct {
	Status   string  `json:"status"`
	ExitCode *uint32 `json:"exitCode"`
}

type envExecutionCall func(context.Context, ...string) (json.RawMessage, error)

func noteEnvNotStarted(ctx context.Context, id string, call envExecutionCall) {
	// Only for an attempt that never reached an inner OPEN or local publish.
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	if _, err := call(ctx, "not-started", id); err != nil {
		slog.Warn("env operation non-start evidence was not accepted", "operationId", id)
	}
}

func awaitEnvOutcome(ctx context.Context, id string, call envExecutionCall) envOutcome {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	for delay := 250 * time.Millisecond; ctx.Err() == nil; delay = min(2*delay, time.Second) {
		data, err := call(ctx, "status", id)
		var result envOutcome
		if err != nil || json.Unmarshal(data, &result) != nil || result.Status == "" {
			break
		}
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
	return envOutcome{Status: "UNKNOWN"}
}
