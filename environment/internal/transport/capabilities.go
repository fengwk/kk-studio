package transport

import (
	"context"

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

func writeEnvelopeFrame(ctx context.Context, stream *mux.Stream, body []byte) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	stop := cancelMuxStreamOnContext(ctx, stream)
	defer stop()
	err := p.WriteFrame(stream, body)
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return err
}
