package transport

import (
	"context"
	"errors"
	"sync"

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
	// Stage 1: wait for write ownership under caller ctx without touching c.control.
	waitCtx, waitCancel := context.WithTimeout(ctx, c.streamWriteTimeout())
	defer waitCancel()
	if err := c.controlWrite.lockContext(waitCtx, c.ctx, c.control.Context()); err != nil {
		return "", err
	}
	lifeCtx := c.controlLifeCtx()
	if err := lifeCtx.Err(); err != nil {
		c.controlWrite.unlock()
		return "", err
	}
	if err := c.control.Context().Err(); err != nil {
		c.controlWrite.unlock()
		return "", err
	}
	// Stage 2: write complete frame under connection lifetime + connection write timeout.
	// Local probe timeout returns promptly without resetting c.control while the writer
	// finishes the in-flight frame and releases c.controlWrite; if the write finishes
	// before ctx expires, ownership remains here so Stage 3 (WaitPeerRead) stays strictly
	// serialized under c.controlWrite with no gap.
	var handoffMu sync.Mutex
	detached := false
	done := make(chan error, 1)
	go func() {
		err := writeSharedStreamFrame(lifeCtx, c.control, body, c.streamWriteTimeout())
		handoffMu.Lock()
		unlockNow := detached
		done <- err
		handoffMu.Unlock()
		if unlockNow {
			c.controlWrite.unlock()
		}
	}()
	var writeErr error
	select {
	case writeErr = <-done:
		defer c.controlWrite.unlock()
	case <-ctx.Done():
		handoffMu.Lock()
		select {
		case writeErr = <-done:
			handoffMu.Unlock()
			c.controlWrite.unlock()
			if writeErr != nil {
				return "", writeErr
			}
			return "", ctx.Err()
		default:
			detached = true
			handoffMu.Unlock()
			return "", ctx.Err()
		}
	}
	if writeErr != nil {
		return "", writeErr
	}
	// Stage 3: WaitPeerRead MUST remain serialized under c.controlWrite (mux/read_ack.go).
	// WaitPeerRead does not reset the stream on caller ctx timeout/cancel.
	waitPeerCtx := ctx
	if c.ctx != nil {
		var cancelWait context.CancelFunc
		waitPeerCtx, cancelWait = context.WithCancel(ctx)
		defer cancelWait()
		stopLink := linkCancel(c.ctx, cancelWait)
		defer stopLink()
	}
	if err := c.control.WaitPeerRead(waitPeerCtx); err != nil {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		if c.ctx != nil && c.ctx.Err() != nil {
			return "", c.ctx.Err()
		}
		return "", err
	}
	return c.generation, nil
}
