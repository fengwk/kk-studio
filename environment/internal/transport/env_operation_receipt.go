package transport

import (
	"context"
	"errors"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

type streamGrantChecker interface {
	hasStreamGrant(kind, reference string) bool
}

func receiptForOperation(grants streamGrantChecker, exec *ExecTarget, temporary *temp.Manager, operation *protocol.EnvOperationKey) *protocol.EnvOperationReceipt {
	receipt := &protocol.EnvOperationReceipt{Operation: operation}
	reference := operation.GetOperationId()
	switch operation.GetKind() {
	case protocol.EnvOperationKey_EXEC:
		outcome := &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
		if exec != nil {
			outcome = exec.statusOrNotStarted(execKey{operation.GetSourceExecutionId(), operation.GetTurnId(), reference}, !grants.hasStreamGrant("exec", reference))
		} else if !grants.hasStreamGrant("exec", reference) {
			outcome.State = protocol.ExecOutcome_NOT_STARTED
		}
		receipt.Outcome = &protocol.EnvOperationReceipt_Exec{Exec: outcome}
	case protocol.EnvOperationKey_COPY:
		outcome := protocol.EnvOperationReceipt_UNKNOWN
		if temporary != nil {
			status := temporary.CopyStatus(operation.GetSourceExecutionId(), operation.GetTurnId(), reference)
			if status == temp.CopyUnknown && !grants.hasStreamGrant("file", reference) {
				status = temporary.ReconcileCopyAbsent(operation.GetSourceExecutionId(), operation.GetTurnId(), reference)
			}
			if value, ok := protocol.EnvOperationReceipt_CopyOutcome_value[status]; ok {
				outcome = protocol.EnvOperationReceipt_CopyOutcome(value)
			}
		}
		receipt.Outcome = &protocol.EnvOperationReceipt_Copy{Copy: outcome}
	}
	return receipt
}

// OperationReceiptHandler binds the file and exec receipt stores for this connection.
func (c *ControlConnection) OperationReceiptHandler(exec *ExecTarget, temporary *temp.Manager) func(context.Context, *protocol.Envelope) error {
	return func(ctx context.Context, envelope *protocol.Envelope) error {
		return c.replyEnvOperationReceipts(ctx, envelope, exec, temporary)
	}
}

func (c *ControlConnection) replyEnvOperationReceipts(ctx context.Context, envelope *protocol.Envelope, exec *ExecTarget, temporary *temp.Manager) error {
	if envelope.GetEnvironmentId() != c.environmentID {
		return errors.New("env operation receipt query environment mismatch")
	}
	select {
	case <-c.ready:
	default:
		return errors.New("env operation receipt query requires READY")
	}
	query := envelope.GetEnvOperationReceiptQuery()
	result := &protocol.EnvOperationReceiptResult{RequestId: query.RequestId}
	c.grantMu.Lock()
	c.expireGrantsLocked(c.grantTime())
	for _, operation := range query.Operations {
		result.Receipts = append(result.Receipts, receiptForOperation(lockedGrants(c.grants), exec, temporary, operation))
	}
	c.grantMu.Unlock()
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	return c.SendBusiness(ctx, &protocol.Envelope{
		EnvironmentId: &c.environmentID,
		MessageType:   protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT,
		Payload:       &protocol.Envelope_EnvOperationReceiptResult{EnvOperationReceiptResult: result},
	})
}
