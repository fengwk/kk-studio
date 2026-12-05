package runtime

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

const maxExecutionCalls = 64

type executionResult struct {
	json json.RawMessage
	err  protocol.ExecutionErrorCode
}

type executionCall struct {
	generation uint64
	result     chan executionResult
}

// ReadyConnection returns the current transport for an execution-scoped side stream.
// Callers must handle a disconnect after this snapshot.
func (r *Runtime) ReadyConnection() Connection {
	r.mu.RLock()
	defer r.mu.RUnlock()
	if r.connection == nil || !r.ready {
		return nil
	}
	return r.connection.connection
}

// ForwardExecution sends one non-replayable execution-scoped CLI call over the active control generation.
func (r *Runtime) ForwardExecution(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
	if identity.ExecutionID == "" || identity.TurnID == "" || request.Operation == "" {
		return nil, executionipc.ErrExecutionRequired
	}
	invocationID := uuid.New()
	r.mu.RLock()
	active := r.connection
	ready := r.ready
	sendCtx := r.sendCtx
	r.mu.RUnlock()
	if active == nil || !ready {
		return nil, errControlDisconnected
	}
	if sendCtx == nil {
		sendCtx = context.Background()
	}
	call := &executionCall{generation: active.generation, result: make(chan executionResult, 1)}
	r.executionMu.Lock()
	if len(r.executionCalls) >= maxExecutionCalls {
		r.executionMu.Unlock()
		return nil, errors.New("too many in-flight execution calls")
	}
	r.executionCalls[invocationID] = call
	r.executionMu.Unlock()
	defer func() {
		r.executionMu.Lock()
		delete(r.executionCalls, invocationID)
		r.executionMu.Unlock()
	}()
	envelope := &protocol.Envelope{
		MessageType:   protocol.MessageType_EXECUTION_CALL,
		EnvironmentId: stringPtr(r.options.EnvironmentID), InvocationId: stringPtr(invocationID),
		Payload: &protocol.Envelope_ExecutionCall{ExecutionCall: &protocol.ExecutionCall{
			Execution: &protocol.ExecutionIdentity{ExecutionId: identity.ExecutionID, TurnId: identity.TurnID},
			Operation: string(request.Operation), Args: append([]string(nil), request.Args...),
		}},
	}
	r.sendMu.Lock()
	r.mu.RLock()
	current := r.connection == active
	r.mu.RUnlock()
	var sendErr error
	if ctx.Err() != nil {
		sendErr = ctx.Err()
	} else if !current {
		sendErr = errControlDisconnected
	} else {
		sendErr = r.writeControlFrame(sendCtx, active, envelope)
	}
	r.sendMu.Unlock()
	if sendErr != nil {
		return nil, sendErr
	}
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-active.done:
		return nil, errControlDisconnected
	case result := <-call.result:
		if result.err != protocol.ExecutionErrorCode_EXECUTION_ERROR_CODE_UNSPECIFIED {
			return nil, executionError(result.err)
		}
		if len(result.json) == 0 || !json.Valid(result.json) {
			return nil, errors.New("invalid execution result from Studio")
		}
		return result.json, nil
	}
}

func (r *Runtime) handleExecutionResult(active *activeConnection, e *protocol.Envelope) error {
	result := e.GetExecutionResult()
	if result == nil || result.GetOutcome() == nil || e.GetInvocationId() == "" {
		return errors.New("execution result payload is invalid")
	}
	r.executionMu.Lock()
	call := r.executionCalls[e.GetInvocationId()]
	if call != nil && active != nil && call.generation == active.generation {
		select {
		case call.result <- executionResult{json: json.RawMessage(result.GetResultJson()), err: result.GetErrorCode()}:
		default:
		}
	}
	r.executionMu.Unlock()
	return nil
}

func executionError(code protocol.ExecutionErrorCode) error {
	switch code {
	case protocol.ExecutionErrorCode_EXECUTION_FORBIDDEN:
		return executionipc.ErrForbidden
	case protocol.ExecutionErrorCode_EXECUTION_UNAVAILABLE:
		return executionipc.ErrUnavailable
	case protocol.ExecutionErrorCode_EXECUTION_INVALID_ARGUMENTS:
		return executionipc.ErrInvalidArguments
	case protocol.ExecutionErrorCode_EXECUTION_FAILED:
		return errors.New("execution command failed")
	default:
		return fmt.Errorf("execution command failed (%s)", code)
	}
}

func (r *Runtime) cancelExecutionCalls(active *activeConnection) {
	r.executionMu.Lock()
	for id, call := range r.executionCalls {
		if active == nil || call.generation == active.generation {
			delete(r.executionCalls, id)
		}
	}
	r.executionMu.Unlock()
}
