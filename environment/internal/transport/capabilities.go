package transport

import (
	"context"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

func isControlMessage(kind p.MessageType) bool {
	switch kind {
	case p.MessageType_SETTINGS, p.MessageType_READY, p.MessageType_HEARTBEAT,
		p.MessageType_RUNTIME_STATUS, p.MessageType_ENVIRONMENT_CONFIG, p.MessageType_UPDATE,
		p.MessageType_UPDATE_RESULT, p.MessageType_ERROR,
		p.MessageType_P2P_SIGNAL, p.MessageType_GRANT_UPDATE, p.MessageType_GRANT_ACK:
		return true
	default:
		return false
	}
}

func (c *ControlConnection) CapabilityEnabled(name string) bool { return c.host.Enabled(name) }

func (c *ControlConnection) routePeerStream(stream *mux.Stream) {
	if stream.Type() == "relay" {
		if stream.Priority() == relayPriority && len(stream.Params()) == 0 {
			go c.serveRelay(stream)
		} else {
			_ = stream.Reset(mux.RefusedStream)
		}
		return
	}
	if c.host == nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	c.host.Route(c.ctx, stream, c.environmentID, isControlMessage, c.receiveBusiness, c.rejectBusiness)
}

func (c *ControlConnection) receiveBusiness(ctx context.Context, envelope *p.Envelope) error {
	select {
	case c.business <- envelope:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (c *ControlConnection) rejectBusiness(ctx context.Context, envelope *p.Envelope) error {
	return c.SendManagement(ctx, &p.Envelope{MessageType: p.MessageType_ERROR, EnvironmentId: &c.environmentID,
		InvocationId: envelope.InvocationId, Payload: &p.Envelope_Error{Error: &p.Error{Message: proto.String(capability.ErrUnavailable.Error())}}})
}

// writeSharedStreamFrame writes a complete length-prefixed frame to a shared
// stream bound only to its connection/stream lifetime and connection-level
// timeout. Local caller cancellation must be checked before entering this call
// and never resets the shared stream.
func writeSharedStreamFrame(lifeCtx context.Context, stream *mux.Stream, body []byte, timeout time.Duration) error {
	if lifeCtx == nil {
		lifeCtx = stream.Context()
	}
	if err := lifeCtx.Err(); err != nil {
		return err
	}
	if err := stream.Context().Err(); err != nil {
		return err
	}
	writeCtx, cancel := context.WithTimeout(lifeCtx, timeout)
	defer cancel()
	stop := cancelMuxStreamOnContext(writeCtx, stream)
	defer stop()
	err := p.WriteFrame(stream, body)
	if writeCtx.Err() != nil {
		return writeCtx.Err()
	}
	return err
}
