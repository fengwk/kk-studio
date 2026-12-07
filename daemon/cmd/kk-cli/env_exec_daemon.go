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
			d.report(ctx, identity, "not-started", id)
			return executionipc.ExecResult{OperationID: id}, err
		}
	}
	result, err := transport.StartExec(ctx, session, id, start, stdout, stderr)
	_ = session.Close()
	if err != nil && ctx.Err() == nil {
		// Never repeat START. The fresh ticket admits only STATUS for the same ID.
		result, err = d.reconcile(ctx, identity, id, request.Target)
	}
	if state := result.GetState(); state == protocol.ExecOutcome_EXITED || state == protocol.ExecOutcome_TERMINATED || state == protocol.ExecOutcome_NOT_STARTED {
		d.report(ctx, identity, "exit", id)
	}
	response := executionipc.ExecResult{OperationID: id}
	if result != nil {
		response.ExitCode = result.ExitCode
	}
	return response, err
}

func (d execDaemon) reconcile(ctx context.Context, identity executionipc.Identity, id, target string) (*protocol.ExecOutcome, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	for {
		session, _, err := d.open(ctx, identity, []string{"status", id, target})
		if err != nil {
			return nil, err
		}
		result, err := transport.QueryExec(ctx, session, id)
		_ = session.Close()
		if err != nil || result.GetState() != protocol.ExecOutcome_RUNNING {
			return result, err
		}
		timer := time.NewTimer(250 * time.Millisecond)
		select {
		case <-timer.C:
		case <-ctx.Done():
			timer.Stop()
			return nil, ctx.Err()
		}
	}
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

func (d execDaemon) report(ctx context.Context, identity executionipc.Identity, evidence, id string) {
	// Evidence can arrive after IPC cancellation or after the execution stops.
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	if _, err := d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: []string{evidence, id}}); err != nil {
		slog.Warn("exec exit evidence was not accepted", "operationId", id)
	}
}
