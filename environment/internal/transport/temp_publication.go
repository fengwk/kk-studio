package transport

import (
	"context"
	"errors"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// ReceiveTempPublicationResult delivers a publication reply to its waiting stream.
func (c *ControlConnection) ReceiveTempPublicationResult(_ context.Context, envelope *protocol.Envelope) error {
	result := envelope.GetTempPublicationResult()
	if waiter, ok := c.publications.LoadAndDelete(result.RequestId); ok {
		waiter.(chan int64) <- result.GetReceiptId()
	}
	return nil
}

func (c *ControlConnection) reportTempPublication(ctx context.Context, publication *protocol.TempPublication) (int64, error) {
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	result := make(chan int64, 1)
	c.publications.Store(publication.RequestId, result)
	defer c.publications.Delete(publication.RequestId)
	if err := c.SendBusiness(c.ctx, &protocol.Envelope{
		MessageType: protocol.MessageType_TEMP_PUBLICATION, EnvironmentId: &c.environmentID,
		Payload: &protocol.Envelope_TempPublication{TempPublication: publication},
	}); err != nil {
		return 0, err
	}
	timer := time.NewTimer(controlStreamTimeout)
	defer timer.Stop()
	select {
	case id := <-result:
		if id <= 0 {
			return 0, errors.New("the Temp publication was not registered by Studio")
		}
		return id, nil
	case <-ctx.Done():
		return 0, ctx.Err()
	case <-c.ctx.Done():
		return 0, c.ctx.Err()
	case <-timer.C:
		return 0, context.DeadlineExceeded
	}
}
