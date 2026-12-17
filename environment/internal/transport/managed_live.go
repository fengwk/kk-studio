package transport

import (
	"context"
	"errors"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// ConfirmManagedControl writes a status sample behind READY on the same control
// stream and waits for peer read credit. A successful local send alone is not
// evidence that Studio's control reader is still making progress.
func (c *ControlConnection) ConfirmManagedControl(ctx context.Context, sample *protocol.Envelope) (string, error) {
	if sample == nil || sample.GetMessageType() != protocol.MessageType_RUNTIME_STATUS {
		return "", errors.New("managed live sample must be a management status frame")
	}
	select {
	case <-c.ready:
	default:
		return "", errors.New("management connection has not sent READY")
	}
	body, err := protocol.MarshalEnvelope(sample)
	if err != nil {
		return "", err
	}
	c.controlWrite.Lock()
	defer c.controlWrite.Unlock()
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if err := writeEnvelopeFrame(ctx, c.control, body); err != nil {
		return "", err
	}
	if err := c.control.WaitPeerRead(ctx); err != nil {
		return "", err
	}
	return c.generation, nil
}
