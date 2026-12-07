package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/fengwk/kk-studio/daemon/internal/transport"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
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
	forward   executionipc.Handler
	openRelay func(context.Context, transport.RelayTicket, func(context.Context, string) (transport.RelayTicket, error)) (*mux.Session, error)
}

func daemonExec(core *daemonruntime.Runtime) executionipc.ExecHandler {
	return execDaemon{forward: core.ForwardExecution, openRelay: func(ctx context.Context, ticket transport.RelayTicket, relocate func(context.Context, string) (transport.RelayTicket, error)) (*mux.Session, error) {
		connection, ok := core.ReadyConnection().(*transport.ControlConnection)
		if !ok {
			return nil, executionipc.ErrUnavailable
		}
		return connection.OpenRelay(ctx, ticket, "EXEC", relocate)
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
	session, ticketed, err := d.open(admission, identity, args)
	cancel()
	if err != nil {
		switch {
		case !ticketed && (errors.Is(err, executionipc.ErrForbidden) || errors.Is(err, executionipc.ErrInvalidArguments) || errors.Is(err, executionipc.ErrUnavailable)):
			return executionipc.ExecResult{}, err
		default:
			// No exec OPEN has been sent, including if the ticket response was lost.
			noteEnvNotStarted(ctx, id, func(ctx context.Context, args ...string) (json.RawMessage, error) {
				return d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: args})
			})
			return executionipc.ExecResult{OperationID: id, Status: executionipc.ExecNotStarted}, nil
		}
	}
	result, err := transport.StartExec(ctx, session, id, start, stdout, stderr)
	_ = session.Close()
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

func (d execDaemon) open(ctx context.Context, identity executionipc.Identity, args []string) (*mux.Session, bool, error) {
	data, err := d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: args})
	if err != nil {
		return nil, false, err
	}
	var ticket transport.RelayTicket
	if err := json.Unmarshal(data, &ticket); err != nil || ticket.TargetEnvironmentID != args[2] {
		return nil, true, errors.New("invalid exec ticket response")
	}
	session, err := d.openRelay(ctx, ticket, func(ctx context.Context, ref string) (transport.RelayTicket, error) {
		data, err := d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: []string{"relocate", ref}})
		return decodeRelayTicket(data, err)
	})
	return session, true, err
}

func decodeRelayTicket(data json.RawMessage, err error) (transport.RelayTicket, error) {
	var ticket transport.RelayTicket
	if err != nil {
		return ticket, err
	}
	if err := json.Unmarshal(data, &ticket); err != nil {
		return ticket, errors.New("invalid relay ticket response")
	}
	return ticket, nil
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
