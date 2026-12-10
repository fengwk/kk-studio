package mux

import (
	"bytes"
	"container/list"
	"context"
	"io"
	"sync"
)

// Stream is a bidirectional Mux stream. Read and Write can run concurrently;
// Close or Reset interrupts both, including operations blocked by flow control.
type Stream struct {
	s        *Session
	id       uint32 // assigned before the Stream is returned to the application
	local    bool
	name     string
	params   []byte
	priority uint8
	ctx      context.Context
	cancel   context.CancelFunc
	writeMu  sync.Mutex

	// The session mutex protects all fields below.
	incoming, ready, queued                       *list.Element
	pending                                       *dataWrite
	buffer                                        bytes.Buffer
	send, recv                                    int64
	accepted, localFin, finSent, peerFin, retired bool
	ack                                           []byte
	err                                           error
}

var _ io.ReadWriteCloser = (*Stream)(nil)

type dataWrite struct {
	data    []byte
	written int
	done    bool
}

func (st *Stream) ID() uint32   { return st.id }
func (st *Stream) Type() string { return st.name }

// Context is canceled when the stream is reset, fully terminated, or its session closes.
// A single FIN only closes one direction and does not cancel the context.
func (st *Stream) Context() context.Context { return st.ctx }
func (st *Stream) Params() []byte           { return append([]byte(nil), st.params...) }
func (st *Stream) Priority() uint8          { return st.priority }

// Accept admits an incoming stream and waits for OPEN_ACK dispatch.
func (st *Stream) Accept(params []byte) error {
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	if st.err != nil {
		return st.err
	}
	if st.local || st.accepted || st.retired || st.queued != nil {
		return protocolError("stream is not pending admission")
	}
	if err := s.active(); err != nil {
		return err
	}
	f := Frame{Type: OpenAck, StreamID: st.id, Payload: params}
	if err := s.wire.check(f); err != nil {
		return err
	}
	f.Payload = append([]byte(nil), params...)
	st.queued = s.queue(&control{Frame: f, stream: st})
	if st.queued == nil {
		return s.err
	}
	for !st.accepted && st.err == nil {
		_ = s.wait(context.Background())
	}
	return st.err
}

// WaitOpen waits for an outgoing stream's OPEN_ACK and returns its parameters.
// Canceling the wait does not reset the stream.
func (st *Stream) WaitOpen(ctx context.Context) ([]byte, error) {
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	if !st.local {
		return nil, protocolError("cannot wait for OPEN_ACK on incoming stream")
	}
	for {
		if st.accepted {
			return append([]byte(nil), st.ack...), nil
		}
		if st.err != nil {
			return nil, st.err
		}
		if err := s.wait(ctx); err != nil {
			return nil, err
		}
	}
}

func (st *Stream) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	for {
		if st.err != nil {
			return 0, st.err
		}
		if st.accepted && st.buffer.Len() != 0 {
			n, _ := st.buffer.Read(p)
			if st.buffer.Len() == 0 {
				st.discard()
			}
			if !st.retired {
				s.credit(st.id, 0, n)
			}
			return n, nil
		}
		if st.peerFin && st.accepted {
			return 0, io.EOF
		}
		_ = s.wait(context.Background())
	}
}

// Write can send optimistic data on an outgoing stream before OPEN_ACK.
// It waits for flow-control credit and for the data to be sent to the carrier.
func (st *Stream) Write(p []byte) (int, error) {
	st.writeMu.Lock()
	defer st.writeMu.Unlock()
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(p) == 0 {
		return 0, nil
	}
	if err := st.writable(); err != nil {
		return 0, err
	}
	request := &dataWrite{data: p}
	st.pending = request
	st.ready = s.ready[st.priority].PushBack(st)
	s.wake()
	for !request.done && st.err == nil {
		_ = s.wait(context.Background())
	}
	st.pending = nil
	if request.written == len(p) {
		return request.written, nil
	}
	return request.written, st.err
}

func (st *Stream) writable() error {
	if st.err != nil {
		return st.err
	}
	if st.localFin || st.retired {
		return io.ErrClosedPipe
	}
	if !st.local && !st.accepted {
		return protocolError("incoming stream not admitted")
	}
	return st.s.active()
}

// CloseWrite sends FIN after pending writes, without closing the read direction.
func (st *Stream) CloseWrite() error {
	st.writeMu.Lock()
	defer st.writeMu.Unlock()
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	if st.localFin {
		return nil
	}
	if err := st.writable(); err != nil {
		return err
	}
	if !s.enqueue(Frame{Type: Fin, StreamID: st.id}) {
		return s.err
	}
	st.localFin = true
	return nil
}

// Reset terminates both directions and discards unread data. It is idempotent.
func (st *Stream) Reset(code Code) error {
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	if st.retired {
		st.discard()
		return nil
	}
	s.refuse(st, code)
	return s.err
}

func (st *Stream) Close() error { return st.Reset(Cancel) }

func (st *Stream) discard() { st.buffer = bytes.Buffer{} }

func (st *Stream) maybeRetire() {
	if st.finSent && st.peerFin {
		st.s.retire(st, nil)
	}
}
