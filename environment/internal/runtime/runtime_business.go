package runtime

import (
	"context"
	"errors"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

type connectionContextKey struct{}

var errCapabilityDisabled = errors.New("capability is not enabled on this connection")

// serveBusiness never retires management. Replay is bound to the same generation
// and runs independently of receive, so an exit ACK need not wait for replay.
func (r *Runtime) serveBusiness(ctx, invocationCtx context.Context, active *activeConnection) {
	for _, signal := range []<-chan struct{}{active.readySent, active.connection.Negotiated()} {
		select {
		case <-ctx.Done():
			return
		case <-active.done:
			return
		case <-signal:
		}
	}
	// Snapshot before admitting work so newly completed invocations are not replayed.
	go r.replayExits(ctx, active, r.journal.UnacknowledgedExits())
	for {
		e, err := active.connection.ReceiveBusiness(ctx)
		if err != nil || e == nil || !r.isActiveConnection(active) {
			return
		}
		if err := r.handleWithIDEContext(invocationCtx, ctx, active, e); err != nil && r.options.ReportError != nil {
			r.options.ReportError(err)
		}
	}
}

func (r *Runtime) replayExits(ctx context.Context, active *activeConnection, pending []JournalEntry) {
	for _, entry := range pending {
		if !active.connection.CapabilityEnabled(entry.CapabilityID) {
			continue
		}
		frame := executionExitedFrame(entry.InvocationID)
		if err := r.writeBusiness(ctx, active, frame); err != nil {
			if ctx.Err() == nil && r.options.ReportError != nil {
				r.options.ReportError(err)
			}
			return
		}
	}
}

func (r *Runtime) requireCapability(ctx context.Context, capabilityID string) error {
	active, _ := ctx.Value(connectionContextKey{}).(*activeConnection)
	if active == nil || ctx.Err() != nil || !r.isActiveConnection(active) {
		return errControlDisconnected
	}
	if !active.connection.CapabilityEnabled(capabilityID) {
		return errCapabilityDisabled
	}
	return nil
}

// CapabilityEnabled checks the READY generation for local work that bypasses the wire.
func (r *Runtime) CapabilityEnabled(id string) bool {
	return r.CapabilityDone(id) != nil
}

// CapabilityDone returns the READY generation's disconnect signal, or nil if the capability is unavailable.
func (r *Runtime) CapabilityDone(id string) <-chan struct{} {
	r.mu.RLock()
	active, ready := r.connection, r.authorityReady
	r.mu.RUnlock()
	if !ready || active == nil || !active.connection.CapabilityEnabled(id) || !r.isActiveConnection(active) {
		return nil
	}
	return active.done
}

func (r *Runtime) sendCapabilityBound(e *protocol.Envelope, capabilityID string) error {
	r.mu.RLock()
	active, ctx := r.connection, r.sendCtx
	r.mu.RUnlock()
	if active == nil {
		return errControlDisconnected
	}
	if !active.connection.CapabilityEnabled(capabilityID) {
		return errCapabilityDisabled
	}
	if ctx == nil {
		ctx = context.Background()
	}
	return r.writeBusiness(ctx, active, e)
}

func (r *Runtime) writeBusiness(ctx context.Context, active *activeConnection, e *protocol.Envelope) error {
	r.mu.RLock()
	ready := active != nil && r.ready && r.connection == active
	r.mu.RUnlock()
	if !ready {
		return errControlDisconnected
	}
	e.EnvironmentId = stringPtr(r.options.EnvironmentID)
	return active.connection.SendBusiness(ctx, e)
}
