package transport

import (
	"context"
	"io"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

// ValidateExecStart checks the wire budget before Studio registers the operation.
// The target, not the source OS, checks the workdir's path semantics.
func ValidateExecStart(operationID string, start *protocol.ExecStart) error {
	if start == nil || len(start.Argv) == 0 || start.Argv[0] == "" || !uuid.Canonical(operationID) {
		return errExecWire
	}
	for _, arg := range start.Argv {
		if strings.IndexByte(arg, 0) >= 0 {
			return errExecWire
		}
	}
	open := &protocol.ExecOpen{Request: &protocol.ExecOpen_Start{Start: start}}
	if proto.Size(open) > execMaxOpen {
		return errExecWire
	}
	_, err := proto.Marshal(open)
	if err != nil {
		return errExecWire
	}
	return nil
}

// StartExec sends one start over a session authenticated with a Studio exec start
// grant. An error is not exit evidence; never call StartExec again to recover a result.
func StartExec(ctx context.Context, session *mux.Session, operationID string, start *protocol.ExecStart, stdout, stderr io.Writer) (*protocol.ExecOutcome, error) {
	if start == nil || stdout == nil || stderr == nil {
		return nil, errExecWire
	}
	open := &protocol.ExecOpen{Request: &protocol.ExecOpen_Start{Start: start}}

	if !uuid.Canonical(operationID) || proto.Size(open) > execMaxOpen {
		return nil, errExecWire
	}
	params, err := proto.Marshal(open)
	if err != nil {
		return nil, errExecWire
	}
	endToEndOpen, err := proto.Marshal(&protocol.EndToEndOpen{Reference: operationID, Params: params})
	if err != nil {
		return nil, errExecWire
	}
	stream, err := session.OpenStream(ctx, execStreamType, endToEndOpen, execPriority)
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = stream.Reset(mux.Cancel) })
	defer stop()
	completed := false
	defer func() {
		if !completed {
			_ = stream.Reset(mux.Cancel)
		}
	}()
	ack, err := stream.WaitOpen(ctx)
	if err != nil {
		return nil, err
	}
	if len(ack) != 0 {
		return nil, errExecWire
	}
	stopRenew := renewExec(ctx, stream)
	defer stopRenew()
	for {
		packet, err := readExecPacket(stream)
		if err != nil {
			return nil, err
		}
		switch body := packet.Body.(type) {
		case *protocol.ExecPacket_Stdout:
			if err := writeExecOutput(stdout, body.Stdout); err != nil {
				return nil, err
			}
		case *protocol.ExecPacket_Stderr:
			if err := writeExecOutput(stderr, body.Stderr); err != nil {
				return nil, err
			}
		case *protocol.ExecPacket_Outcome:
			if !protocol.ValidExecOutcome(body.Outcome) || body.Outcome.State == protocol.ExecOutcome_RUNNING {
				return nil, errExecWire
			}
			stopRenew()
			_ = stream.CloseWrite()
			// Preserve a validated receipt even if delivery of the trailing FIN fails.
			completed = true
			return body.Outcome, nil
		default:
			return nil, errExecWire
		}
	}
}

func writeExecOutput(w io.Writer, data []byte) error {
	if len(data) == 0 || len(data) > execOutputChunk {
		return errExecWire
	}
	n, err := w.Write(data)
	if err == nil && n != len(data) {
		return io.ErrShortWrite
	}
	return err
}

func renewExec(ctx context.Context, stream *mux.Stream) func() {
	ctx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	go func() {
		defer close(done)
		ticker := time.NewTicker(execHeartbeat)
		defer ticker.Stop()
		p := &protocol.ExecPacket{Body: &protocol.ExecPacket_Renew{Renew: &protocol.ExecRenew{}}}
		for {
			select {
			case <-ctx.Done():
				return
			case <-stream.Context().Done():
				return
			case <-ticker.C:
				if execWriteBounded(stream, func() error { return writeExecPacket(stream, p) }) != nil {
					return
				}
			}
		}
	}()
	return func() { cancel(); <-done }
}
