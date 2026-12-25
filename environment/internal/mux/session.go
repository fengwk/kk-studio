package mux

import (
	"container/list"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"log/slog"
	"sync"
	"time"
)

const (
	initialStreamWindow = 262144
	initialConnWindow   = 1048576
	initialBatchWindow  = 256 * 1024
	maxWindow           = 1<<31 - 1
	maxStreams          = 128
	maxControls         = 1024
	pingInterval        = 15 * time.Second
	idleTimeout         = 45 * time.Second
	drainTimeout        = 30 * time.Second
	readerGrace         = time.Second
)

// Session multiplexes streams on one carrier. One reader handles incoming
// records without waiting for applications; one writer owns ordering and the
// outbound cipher. The mutex protects stream state and the writer's queues,
// but is never held across carrier I/O.
type Session struct {
	wire                wire
	clock               Clock
	initiator           bool
	peerStatic, authAck []byte

	mu                 sync.Mutex
	done, draining     chan struct{}
	changed            chan struct{}
	deadlineChanged    chan struct{}
	err, fatal         error
	stoppingAt         time.Time
	lastRecv, lastSend time.Time
	pingPending        bool

	streams                           map[uint32]*Stream
	incoming                          list.List
	ready                             [3]list.List
	controls                          list.List
	updates                           map[creditKey]*Frame
	connSend, connRecv                int64
	batchSend, batchRecv              int64
	tier, tierRemaining               int
	lastLocal, lastPeer, lastAccepted uint32
	localCount, peerCount             int
	sentGoAway, receivedGoAway        bool
	peerCutoff                        uint32
	peerGoAwayError                   *Error
}

type control struct {
	Frame
	stream *Stream         // OPEN or OPEN_ACK awaiting dispatch
	ctx    context.Context // OPEN cancellation before dispatch
}

func newSession(w wire, clock Clock, initiator bool, peer, ack []byte) *Session {
	now := clock.Now()
	s := &Session{
		wire: w, clock: clock, initiator: initiator, peerStatic: peer, authAck: ack,
		done: make(chan struct{}), draining: make(chan struct{}), deadlineChanged: make(chan struct{}, 1),
		lastRecv: now, lastSend: now, streams: make(map[uint32]*Stream),
		updates: make(map[creditKey]*Frame), connSend: initialConnWindow, connRecv: initialConnWindow,
		batchSend: initialBatchWindow, batchRecv: initialBatchWindow,
	}
	go func() {
		<-s.done
		if carrier, ok := w.conn.(halfCloser); ok && s.Err() == io.EOF && carrier.CloseWrite() == nil {
			// Close would discard the final records the peer has not read yet.
			timer := time.NewTimer(drainTimeout)
			select {
			case <-carrier.Context().Done():
			case <-timer.C:
			}
			timer.Stop()
		}
		_ = w.conn.Close()
	}()
	go s.readLoop()
	go s.writeLoop()
	go s.keepalive()
	return s
}

// PeerStatic returns the authenticated Noise public key, or nil in plaintext.
func (s *Session) PeerStatic() []byte { return append([]byte(nil), s.peerStatic...) }

// AuthAck returns the opaque payload received by a Noise initiator.
func (s *Session) AuthAck() []byte { return append([]byte(nil), s.authAck...) }

// Done is closed when the session terminates. Err then returns its cause.
func (s *Session) Done() <-chan struct{} { return s.done }

// Draining is closed when the session stops opening streams: after GOAWAY in
// either direction or on termination. Existing streams may still be running.
func (s *Session) Draining() <-chan struct{} { return s.draining }

func (s *Session) Err() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.err
}

// Close aborts the session and all active streams. Use GoAway to drain first.
func (s *Session) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.finish(io.ErrClosedPipe)
	return nil
}

// GoAway stops opening and accepting new streams and drains existing streams
// for up to 30 seconds. The caller can wait on Done for completion.
func (s *Session) GoAway(code Code) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.active(); err != nil {
		return err
	}
	s.startDrain(code, true)
	return s.err
}

// Retire stops opening and accepting new streams once another route serves the
// peer. Unlike GoAway it has no time limit: existing streams run to their own end.
func (s *Session) Retire() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.active(); err != nil {
		return err
	}
	s.startDrain(NoError, false)
	return s.err
}

// OpenStream waits for the writer to assign an ID and dispatch OPEN, not for
// OPEN_ACK, so the caller can write optimistic DATA. Canceling ctx before
// dispatch withdraws the OPEN without consuming an ID. WaitOpen reports the
// admission decision.
func (s *Session) OpenStream(ctx context.Context, name string, params []byte, priority uint8) (*Stream, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if len(name) == 0 || len(name) > maxOpenNameSize || len(params) > maxRecordSize-frameHeaderSize-1-len(name) {
		return nil, protocolError("invalid OPEN name or params size")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.active(); err != nil {
		return nil, err
	}
	if s.sentGoAway || s.receivedGoAway {
		return nil, &Error{RefusedStream, "session is draining"}
	}
	if nextStreamID(s.lastLocal, s.initiator) == 0 {
		s.startDrain(NoError, true)
		return nil, &Error{RefusedStream, "stream IDs exhausted"}
	}
	if s.localCount >= maxStreams {
		return nil, &Error{TooManyStreams, "local stream limit reached"}
	}
	payload := make([]byte, 1+len(name)+len(params))
	payload[0] = byte(len(name))
	copy(payload[1:], name)
	copy(payload[1+len(name):], params)
	// Use a valid placeholder solely to validate the frame before dispatch.
	f := Frame{Type: Open, StreamID: 1, Priority: priority, Payload: payload}
	if err := s.wire.check(f); err != nil {
		return nil, err
	}
	st := newStream(s, 0, true, name, nil, priority)
	st.queued = s.queue(&control{Frame: f, stream: st, ctx: ctx})
	if st.queued == nil {
		return nil, s.err
	}
	s.localCount++
	for st.id == 0 && st.err == nil {
		if err := s.wait(ctx); err != nil && st.id == 0 && st.err == nil {
			s.retire(st, err)
		}
	}
	if st.id == 0 {
		return nil, st.err
	}
	return st, nil
}

// AcceptStream dequeues an incoming OPEN for the application to validate.
// Call Stream.Accept to send OPEN_ACK, or Stream.Reset to refuse it.
func (s *Session) AcceptStream(ctx context.Context) (*Stream, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if err := s.active(); err != nil {
			return nil, err
		}
		if front := s.incoming.Front(); front != nil {
			st := front.Value.(*Stream)
			s.incoming.Remove(front)
			st.incoming = nil
			return st, nil
		}
		if s.sentGoAway {
			return nil, &Error{RefusedStream, "session is draining"}
		}
		if err := s.wait(ctx); err != nil {
			return nil, err
		}
	}
}

// The following helpers require the session mutex.
func (s *Session) active() error {
	if s.err != nil {
		return s.err
	}
	return s.fatal
}

func (s *Session) wake() {
	if s.changed != nil {
		close(s.changed)
		s.changed = nil
	}
}

func (s *Session) wait(ctx context.Context) error {
	if s.changed == nil {
		s.changed = make(chan struct{})
	}
	changed := s.changed
	s.mu.Unlock()
	defer s.mu.Lock()
	select {
	case <-changed:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *Session) setStopTime(t time.Time) {
	s.stoppingAt = t
	select {
	case s.deadlineChanged <- struct{}{}:
	default:
	}
}

func (s *Session) carrierError(err error) error {
	if s.peerGoAwayError != nil {
		return s.peerGoAwayError
	}
	return err
}

func (s *Session) stopOpening(err error) {
	select {
	case <-s.draining:
	default:
		close(s.draining)
	}
	s.cancelQueuedOpens(err)
}

func (s *Session) finish(err error) {
	if s.err != nil {
		return
	}
	s.err = err
	if err == io.EOF {
		// Only the peer's FIN completes a stream. The carrier cut these off.
		err = io.ErrUnexpectedEOF
	}
	s.stopOpening(err)
	for _, st := range s.streams {
		s.retire(st, err)
	}
	s.controls.Init()
	clear(s.updates)
	close(s.done)
	s.wake()
}

func (s *Session) enqueue(f Frame) bool { return s.queue(&control{Frame: f}) != nil }

func (s *Session) queue(c *control) *list.Element {
	if s.controls.Len() == maxControls {
		s.finish(&Error{InternalError, "control queue full"})
		return nil
	}
	e := s.controls.PushBack(c)
	s.wake()
	return e
}

func (s *Session) cancelQueuedOpens(err error) {
	for e := s.controls.Front(); e != nil; {
		next := e.Next()
		if pending := e.Value.(*control); pending.Type == Open {
			s.retire(pending.stream, err)
		}
		e = next
	}
}

type creditKey struct {
	id    uint32
	flags uint8
}

func (s *Session) credit(id uint32, flags uint8, n int) {
	key := creditKey{id, flags}
	if pending := s.updates[key]; pending != nil {
		b := pending.Payload
		binary.BigEndian.PutUint32(b, binary.BigEndian.Uint32(b)+uint32(n))
		return
	}
	c := &control{Frame: Frame{Type: WindowUpdate, StreamID: id, Flags: flags, Payload: encodeUint32(uint32(n))}}
	if s.queue(c) != nil {
		s.updates[key] = &c.Frame
	}
}

func (s *Session) startDrain(code Code, limited bool) {
	if limited && s.stoppingAt.IsZero() {
		s.setStopTime(s.clock.Now().Add(drainTimeout))
	}
	if s.sentGoAway {
		return
	}
	s.sentGoAway = true
	s.stopOpening(&Error{RefusedStream, "session is draining"})
	if !s.enqueue(goAwayFrame(code)) {
		return
	}
	for _, st := range s.streams {
		if !st.local && !st.accepted {
			s.refuse(st, RefusedStream)
			if s.err != nil {
				return
			}
		}
	}
}

func (s *Session) failProtocol(err *Error) {
	if s.active() != nil {
		return
	}
	s.fatal = err
	s.stopOpening(err)
	for _, st := range s.streams {
		s.retire(st, err)
	}
	s.controls.Init()
	clear(s.updates)
	s.setStopTime(s.clock.Now().Add(drainTimeout))
	s.enqueue(goAwayFrame(err.Code))
}

func newStream(s *Session, id uint32, local bool, name string, params []byte, priority uint8) *Stream {
	ctx, cancel := context.WithCancel(context.Background())
	return &Stream{s: s, id: id, local: local, name: name, params: params, priority: priority,
		ctx: ctx, cancel: cancel, send: initialStreamWindow, recv: initialStreamWindow}
}

func (s *Session) addPeerStream(id uint32, name string, params []byte, priority uint8) *Stream {
	st := newStream(s, id, false, name, params, priority)
	s.streams[id] = st
	s.peerCount++
	return st
}

func (s *Session) retire(st *Stream, err error) {
	delete(s.streams, st.id)
	if st.local {
		s.localCount--
	} else {
		s.peerCount--
	}
	if st.queued != nil {
		s.controls.Remove(st.queued)
		st.queued = nil
	}
	if st.incoming != nil {
		s.incoming.Remove(st.incoming)
		st.incoming = nil
	}
	if st.ready != nil {
		s.ready[st.priority].Remove(st.ready)
		st.ready = nil
	}
	st.retired = true
	st.cancel()
	st.err = err
	if err != nil {
		st.discard()
	}
	s.wake()
}

func (s *Session) refuse(st *Stream, code Code) {
	logStreamReset(st, "send", code)
	s.retire(st, &Error{code, ""})
	s.enqueue(Frame{Type: Rst, StreamID: st.id, Payload: encodeUint32(uint32(code))})
}

func logStreamReset(st *Stream, direction string, code Code) {
	level := slog.LevelDebug
	kind := "other"
	switch st.name {
	case "relay", "file", "ide-data", "exec":
		kind = st.name
		if direction == "receive" || code != Cancel {
			level = slog.LevelInfo
		}
	}
	slog.Log(context.Background(), level, "Mux stream reset", "direction", direction, "code", code, "streamId", st.id, "streamType", kind, "streamInitiator", streamInitiator(st.local))
}

func streamInitiator(local bool) string {
	if local {
		return "local"
	}
	return "peer"
}

func encodeUint32(n uint32) []byte { return binary.BigEndian.AppendUint32(nil, n) }
func decodeError(p []byte) *Error  { return &Error{Code(binary.BigEndian.Uint32(p)), string(p[4:])} }

// goAwayFrame leaves the last accepted stream ID zero; a session writer fills it in when sending.
func goAwayFrame(code Code) Frame {
	return Frame{Type: GoAway, Payload: binary.BigEndian.AppendUint32(encodeUint32(0), uint32(code))}
}

func (s *Session) localID(id uint32) bool { return (id&1 != 0) == s.initiator }

func nextStreamID(last uint32, odd bool) uint32 {
	if last > ^uint32(0)-2 {
		return 0
	}
	if last == 0 && odd {
		return 1
	}
	return last + 2
}

func (s *Session) knownID(id uint32) bool {
	if s.localID(id) {
		return id <= s.lastLocal
	}
	return id <= s.lastPeer
}

func (s *Session) readLoop() {
	for {
		f, err := s.wire.read()
		s.mu.Lock()
		if s.active() != nil {
			s.mu.Unlock()
			return
		}
		if err == nil {
			s.lastRecv = s.clock.Now()
			err = s.receive(f)
		}
		if err != nil {
			var problem *Error
			if errors.As(err, &problem) {
				s.failProtocol(problem)
			} else {
				s.finish(s.carrierError(err))
			}
			s.mu.Unlock()
			return
		}
		s.mu.Unlock()
	}
}

func (s *Session) receive(f Frame) error {
	switch f.Type {
	case Auth, AuthAck:
		return protocolError("unexpected AUTH frame")
	case Ping:
		if f.Flags == 0 {
			f.Flags = 1
			s.enqueue(f)
		}
		return nil
	case GoAway:
		return s.receiveGoAway(f)
	case Open:
		return s.receiveOpen(f)
	case WindowUpdate:
		if f.StreamID == 0 {
			inc := int64(binary.BigEndian.Uint32(f.Payload))
			if f.Flags == batchCredit && s.batchSend+inc > initialBatchWindow {
				return &Error{FlowControlError, "batch send window overflow"}
			}
			if err := s.addSendCredit(&s.connSend, inc); err != nil {
				return err
			}
			if f.Flags == batchCredit {
				s.batchSend += inc
			}
			return nil
		}
	}
	st := s.streams[f.StreamID]
	if st == nil && !s.knownID(f.StreamID) {
		return protocolError("frame for unopened stream")
	}
	if f.Type == Data {
		if st != nil && (st.peerFin || (st.local && !st.accepted) || st.priority != f.Priority) {
			return protocolError("invalid DATA stream state or priority")
		}
		n := int64(len(f.Payload))
		if n > s.connRecv {
			return &Error{FlowControlError, "connection receive window exceeded"}
		}
		if st != nil && n > st.recv {
			return &Error{FlowControlError, "stream receive window exceeded"}
		}
		var flags uint8
		if f.Priority == batchPriority {
			if n > s.batchRecv {
				return &Error{FlowControlError, "batch receive window exceeded"}
			}
			s.batchRecv -= n
			flags = batchCredit
		}
		s.connRecv -= n
		if st != nil {
			st.recv -= n
			st.buffer.Write(f.Payload)
		}
		// Late DATA for a retired stream is discarded but still returns credit.
		s.credit(0, flags, int(n))
		s.wake()
		return nil
	}
	if st == nil {
		return nil
	}
	switch f.Type {
	case OpenAck:
		if !st.local || st.accepted {
			return protocolError("unexpected OPEN_ACK")
		}
		st.accepted = true
		st.ack = f.Payload
		s.wake()
	case Fin:
		if st.peerFin || (st.local && !st.accepted) {
			return protocolError("unexpected FIN")
		}
		st.peerFin = true
		st.maybeRetire()
		s.wake()
	case Rst:
		problem := decodeError(f.Payload)
		logStreamReset(st, "receive", problem.Code)
		s.retire(st, problem)
	case WindowUpdate:
		return s.addSendCredit(&st.send, int64(binary.BigEndian.Uint32(f.Payload)))
	}
	return nil
}

func (s *Session) addSendCredit(window *int64, inc int64) error {
	if *window+inc > maxWindow {
		return &Error{FlowControlError, "send window overflow"}
	}
	*window += inc
	s.wake()
	return nil
}

func (s *Session) receiveOpen(f Frame) error {
	id := f.StreamID
	if s.localID(id) || id != nextStreamID(s.lastPeer, !s.initiator) {
		return protocolError("invalid OPEN stream ID")
	}
	s.lastPeer = id
	if s.sentGoAway || s.peerCount >= maxStreams {
		code := TooManyStreams
		if s.sentGoAway {
			code = RefusedStream
		}
		slog.Debug("Mux stream reset", "direction", "send", "code", code, "streamId", id, "streamType", "open", "streamInitiator", "peer")
		s.enqueue(Frame{Type: Rst, StreamID: id, Payload: encodeUint32(uint32(code))})
		return nil
	}
	n := 1 + int(f.Payload[0])
	st := s.addPeerStream(id, string(f.Payload[1:n]), f.Payload[n:], f.Priority)
	st.incoming = s.incoming.PushBack(st)
	s.wake()
	return nil
}

func (s *Session) receiveGoAway(f Frame) error {
	id := binary.BigEndian.Uint32(f.Payload)
	if (id != 0 && (!s.localID(id) || id > s.lastLocal)) || (s.receivedGoAway && id > s.peerCutoff) {
		return protocolError("invalid GOAWAY stream ID")
	}
	s.receivedGoAway, s.peerCutoff = true, id
	s.stopOpening(&Error{RefusedStream, "peer is draining"})
	if problem := decodeError(f.Payload[4:]); problem.Code != NoError {
		s.peerGoAwayError = problem
	}
	for _, st := range s.streams {
		if st.local && st.id > id {
			s.retire(st, &Error{RefusedStream, "stream exceeds GOAWAY cutoff"})
		}
	}
	s.wake()
	return nil
}
