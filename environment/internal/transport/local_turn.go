package transport

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/localagent"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

type localTurnDispatch struct {
	localTurns     *localagent.Service
	localTurnCalls chan struct{}
}

// BindLocalTurns sets the per-connection dependencies for Local Agent control.
func (c *ControlConnection) BindLocalTurns(service *localagent.Service) {
	c.localTurnDispatch = localTurnDispatch{localTurns: service, localTurnCalls: make(chan struct{}, 16)}
}

// AgentTurnHandler binds the Local Agent stream endpoint.
func AgentTurnHandler(service *localagent.Service) func(context.Context, *mux.Stream) {
	return func(ctx context.Context, stream *mux.Stream) { serveAgentTurn(ctx, stream, service) }
}

// DispatchLocalTurn keeps bridge calls and journal I/O off the control reader.
// The result is sent only on the connection which carried the request.
func (c *ControlConnection) DispatchLocalTurn(q *p.LocalTurnControl, gate func(func(bool) *p.LocalTurnResult) *p.LocalTurnResult) error {
	respond := func(result *p.LocalTurnResult) error {
		ctx, cancel := context.WithTimeout(c.ctx, controlStreamTimeout)
		defer cancel()
		return c.SendBusiness(ctx, &p.Envelope{MessageType: p.MessageType_LOCAL_TURN_RESULT, EnvironmentId: &c.environmentID, Payload: &p.Envelope_LocalTurnResult{LocalTurnResult: result}})
	}
	reply := &p.LocalTurnResult{RunId: q.RunId, RequestId: q.RequestId}
	if c.localTurns == nil {
		reply.ErrorCode = "UNAVAILABLE"
		return respond(reply)
	}
	select {
	case c.localTurnCalls <- struct{}{}:
		go func() {
			defer func() { <-c.localTurnCalls }()
			ctx, cancel := context.WithTimeout(c.ctx, 65*time.Second)
			defer cancel()
			result := c.localTurns.ControlWithAdmission(ctx, localagent.Route{Instance: c.instanceID, Generation: c.generation}, q, true, gate)
			if err := respond(result); err != nil {
				slog.Warn("Local turn result send failed", "runId", result.GetRunId(), "requestId", result.GetRequestId(), "error", err)
			}
		}()
		return nil
	default:
		reply.ErrorCode = "BUSY"
		return respond(reply)
	}
}

func serveAgentTurn(ctx context.Context, stream *mux.Stream, service *localagent.Service) {
	var open p.AgentTurnOpen
	if proto.Unmarshal(stream.Params(), &open) != nil || len(open.ProtoReflect().GetUnknown()) != 0 {
		_ = stream.Reset(mux.ProtocolError)
		return
	}
	sub, err := service.Subscribe(&open)
	if err != nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if err := stream.Accept(nil); err != nil {
		return
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	release := cancelMuxStreamOnContext(ctx, stream)
	defer release()
	var sendMu sync.Mutex
	sent := open.CommittedCursor
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer cancel()
		for {
			data, err := p.ReadFrame(stream)
			if err != nil {
				return
			}
			var ack p.AgentTurnAck
			if proto.Unmarshal(data, &ack) != nil || len(ack.ProtoReflect().GetUnknown()) != 0 {
				_ = stream.Reset(mux.ProtocolError)
				return
			}
			sendMu.Lock()
			boundary := sent
			sendMu.Unlock()
			if sub.Ack(&ack, boundary) != nil {
				_ = stream.Reset(mux.ProtocolError)
				return
			}
		}
	}()
	cursor := open.CommittedCursor
	for {
		data, err := sub.Next(ctx, cursor)
		if errors.Is(err, io.EOF) {
			_ = stream.CloseWrite()
			timer := time.NewTimer(controlStreamTimeout)
			defer timer.Stop()
			select {
			case <-done:
			case <-timer.C:
				_ = stream.Reset(mux.Cancel)
				<-done
			}
			return
		}
		if err != nil {
			_ = stream.Reset(mux.Cancel)
			<-done
			return
		}
		cursor++
		// A fast ACK can arrive while WriteFrame is returning. Publish the
		// boundary only after the complete frame has been written.
		sendMu.Lock()
		err = p.WriteFrame(stream, data)
		if err == nil {
			sent = cursor
		}
		sendMu.Unlock()
		if err != nil {
			_ = stream.Reset(mux.Cancel)
			<-done
			return
		}
	}
}
