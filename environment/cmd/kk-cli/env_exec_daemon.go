package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"strconv"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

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
	start := &protocol.ExecStart{Workdir: request.Workdir, Argv: request.Argv}
	// Check the argv wire budget before requesting a grant. The actual operation
	// number is allocated by Studio and validated again by StartExec.
	if transport.ValidateExecStart(1, start) != nil || !protocol.ValidExecutionValue("ABS_PATH", request.Workdir) {
		return executionipc.ExecResult{}, executionipc.ErrInvalidArguments
	}
	call := func(ctx context.Context, args ...string) (json.RawMessage, error) {
		return d.forward(ctx, identity, executionipc.Request{Operation: executionipc.EnvExec, Args: args})
	}
	admission, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	grant, number, err := startEnv(ctx, admission, executionipc.EnvExec, call, request.Target, request.Workdir)
	if err != nil {
		return executionipc.ExecResult{}, err
	}
	if grant.Status != "" {
		return execResult(number, execReceiptStatus(grant.Status), grant.ExitCode), nil
	}
	target, err := id.Parse(request.Target)
	if err != nil || grant.Target == nil || grant.Target.EnvironmentID != target || grant.Read != nil || grant.Write != nil {
		noteEnvNotStarted(ctx, grant.OperationID, call)
		return execResult(number, executionipc.ExecNotStarted, nil), nil
	}
	session, release, err := d.openPeer(admission, *grant.Target)
	cancel()
	if err != nil {
		noteEnvNotStarted(ctx, grant.OperationID, call)
		if errors.Is(err, executionipc.ErrUnavailable) {
			return executionipc.ExecResult{}, err
		}
		return execResult(number, executionipc.ExecNotStarted, nil), nil
	}
	defer release()
	result, err := transport.StartExec(ctx, session, number, start, stdout, stderr)
	if err == nil {
		return execResult(number, execStreamStatus(result.State), result.ExitCode), nil
	}
	if ctx.Err() != nil {
		return execResult(number, executionipc.ExecUnknown, nil), err
	}
	outcome := awaitEnvOutcome(ctx, grant.OperationID, call)
	return execResult(number, execReceiptStatus(outcome.Status), outcome.ExitCode), nil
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

func execResult(number int64, status executionipc.ExecStatus, exitCode *uint32) executionipc.ExecResult {
	result := executionipc.ExecResult{OperationID: strconv.FormatInt(number, 10), Status: status}
	if status == executionipc.ExecExited || status == executionipc.ExecTerminated {
		result.ExitCode = exitCode
	}
	return result
}
