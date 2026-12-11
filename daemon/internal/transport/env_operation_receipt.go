package transport

import (
	"context"
	"errors"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

func (c *ControlConnection) replyEnvOperationReceipts(ctx context.Context, envelope *protocol.Envelope) error {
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
	for _, operation := range query.Operations {
		receipt := &protocol.EnvOperationReceipt{Operation: operation}
		switch operation.Kind {
		case protocol.EnvOperationKey_EXEC:
			outcome := &protocol.ExecOutcome{State: protocol.ExecOutcome_UNKNOWN}
			if c.exec != nil {
				outcome = c.exec.status(execKey{operation.SourceExecutionId, operation.TurnId, operation.OperationId})
			}
			receipt.Outcome = &protocol.EnvOperationReceipt_Exec{Exec: outcome}
		case protocol.EnvOperationKey_COPY:
			outcome := protocol.EnvOperationReceipt_UNKNOWN
			if c.temporary != nil {
				status := c.temporary.CopyStatus(operation.SourceExecutionId, operation.TurnId, operation.OperationId)
				if value, ok := protocol.EnvOperationReceipt_CopyOutcome_value[status]; ok {
					outcome = protocol.EnvOperationReceipt_CopyOutcome(value)
				}
			}
			receipt.Outcome = &protocol.EnvOperationReceipt_Copy{Copy: outcome}
		}
		result.Receipts = append(result.Receipts, receipt)
	}
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	return c.SendBusiness(ctx, &protocol.Envelope{
		EnvironmentId: &c.environmentID,
		MessageType:   protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT,
		Payload:       &protocol.Envelope_EnvOperationReceiptResult{EnvOperationReceiptResult: result},
	})
}
