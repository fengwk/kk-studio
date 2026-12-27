package transport

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

func receiptForOperation(exec *ExecTarget, temporary *temp.Manager, operation *protocol.EnvOperationKey, settle bool) *protocol.EnvOperationReceipt {
	receipt := &protocol.EnvOperationReceipt{Operation: operation}
	reference := operation.GetOperationId()
	switch operation.GetKind() {
	case protocol.EnvOperationKey_EXEC:
		outcome := &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
		if exec != nil {
			outcome = exec.statusOrNotStarted(execKey{operation.GetSourceExecutionId(), operation.GetControlId(), reference}, settle)
		} else if settle {
			// An instance without an exec target can never admit the operation.
			outcome.State = protocol.ExecOutcome_NOT_STARTED
		}
		receipt.Outcome = &protocol.EnvOperationReceipt_Exec{Exec: outcome}
	case protocol.EnvOperationKey_COPY:
		outcome := protocol.EnvOperationReceipt_UNKNOWN
		if temporary != nil {
			status := temporary.CopyStatus(operation.GetSourceExecutionId(), operation.GetControlId(), reference)
			if status == temp.CopyUnknown && settle {
				status = temporary.ReconcileCopyAbsent(operation.GetSourceExecutionId(), operation.GetControlId(), reference)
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
	settleIDs := make(map[string]bool, len(query.SettleOperationIds))
	for _, id := range query.SettleOperationIds {
		settleIDs[id] = true
	}
	for _, operation := range query.Operations {
		result.Receipts = append(result.Receipts, receiptForOperation(exec, temporary, operation, settleIDs[operation.GetOperationId()]))
	}
	replyTimeout := c.receiptReplyTimeout
	if replyTimeout <= 0 {
		replyTimeout = 2 * time.Second
	}
	sendCtx, cancel := context.WithTimeout(ctx, replyTimeout)
	defer cancel()
	err := c.SendBusiness(sendCtx, &protocol.Envelope{
		EnvironmentId: &c.environmentID,
		MessageType:   protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT,
		Payload:       &protocol.Envelope_EnvOperationReceiptResult{EnvOperationReceiptResult: result},
	})
	if err != nil && ctx.Err() == nil && sendCtx.Err() != nil {
		slog.Warn("Env operation receipt reply timed out", "requestId", query.GetRequestId(), "error", err)
		return nil
	}
	return err
}
