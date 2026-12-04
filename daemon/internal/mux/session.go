package mux

import (
	"container/list"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"sort"
	"sync"
	"time"
)

const (
	initialStreamWindow = 262144
	initialConnWindow   = 1048576
	maxWindow           = 1<<31 - 1
	maxPeerStreams      = 128
	maxControls         = 1024
	pingInterval        = 15 * time.Second
	idleTimeout         = 45 * time.Second
	drainTimeout        = 30 * time.Second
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

	mu                           sync.Mutex
	done                         chan struct{}
	changed                      chan struct{}
	deadlineChanged              chan struct{}
	err, fatal                   error
	stoppingAt                   time.Time
	lastRecv, lastSend, lastPing time.Time
	pingPending                  bool

	streams                           map[uint32]*Stream
	incoming                          list.List
	ready                             [3]list.List
	controls                          list.List
	updates                           map[uint32]*Frame
	connSend, connRecv                int64
	lastLocal, lastPeer, lastAccepted uint32
	peerCount                         int
	peerGaps                          []idGap
	sentGoAway, receivedGoAway        bool
	peerCutoff                        uint32
	peerGoAwayError                   *Error
}

type idGap struct{ first, last uint32 }

func newSession(w wire, clock Clock, initiator bool, peer, ack []byte) *Session {
	now := clock.Now()
	s := &Session{
		wire: w, clock: clock, initiator: initiator, peerStatic: peer, authAck: ack,
		done: make(chan struct{}), deadlineChanged: make(chan struct{}, 1),
		lastRecv: now, lastSend: now, streams: make(map[uint32]*Stream),
		updates: make(map[uint32]*Frame), connSend: initialConnWindow, connRecv: initialConnWindow,
	}
	go func() { <-s.done; _ = w.conn.Close() }()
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
	s.startDrain(code)
	return s.err
}

// OpenStream enqueues an OPEN and returns without waiting for OPEN_ACK, so the
// caller can write optimistic DATA. WaitOpen reports the admission decision.
// ctx bounds enqueueing only; reset the stream to abandon an enqueued OPEN.
func (s *Session) OpenStream(ctx context.Context, name string, params []byte, priority uint8) (*Stream, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if len(name) == 0 || len(name) > 255 || len(params) > maxRecordSize-frameHeaderSize-1-len(name) {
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
	if s.lastLocal > ^uint32(0)-2 {
		s.startDrain(NoError)
		return nil, &Error{RefusedStream, "stream IDs exhausted"}
	}
	id := s.lastLocal + 2
	if s.lastLocal == 0 && s.initiator {
		id = 1
	}
	payload := make([]byte, 1+len(name)+len(params))
	payload[0] = byte(len(name))
	copy(payload[1:], name)
	copy(payload[1+len(name):], params)
	f := Frame{Type: Open, StreamID: id, Priority: priority, Payload: payload}
	if err := s.wire.check(f); err != nil {
		return nil, err
	}
	if !s.enqueue(f) {
		return nil, s.err
	}
	s.lastLocal = id
	return s.addStream(id, true, name, nil, priority), nil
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

func (s *Session) finish(err error) {
	if s.err != nil {
		return
	}
	s.err = err
	for _, st := range s.streams {
		s.retire(st, err)
	}
	s.controls.Init()
	clear(s.updates)
	close(s.done)
	s.wake()
}

func (s *Session) enqueue(f Frame) bool {
	if s.controls.Len() == maxControls {
		s.finish(&Error{InternalError, "control queue full"})
		return false
	}
	s.controls.PushBack(&f)
	s.wake()
	return true
}

func (s *Session) credit(id uint32, n int) bool {
	if pending := s.updates[id]; pending != nil {
		b := pending.Payload
		binary.BigEndian.PutUint32(b, binary.BigEndian.Uint32(b)+uint32(n))
		return true
	}
	f := Frame{Type: WindowUpdate, StreamID: id, Payload: encodeUint32(uint32(n))}
	if !s.enqueue(f) {
		return false
	}
	s.updates[id] = s.controls.Back().Value.(*Frame)
	return true
}

func (s *Session) startDrain(code Code) {
	if s.sentGoAway {
		return
	}
	s.sentGoAway = true
	s.setStopTime(s.clock.Now().Add(drainTimeout))
	if !s.enqueue(goAwayFrame(s.lastAccepted, code)) {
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
	for _, st := range s.streams {
		s.retire(st, err)
	}
	s.controls.Init()
	clear(s.updates)
	s.setStopTime(s.clock.Now().Add(drainTimeout))
	s.enqueue(goAwayFrame(s.lastAccepted, err.Code))
}

func (s *Session) addStream(id uint32, local bool, name string, params []byte, priority uint8) *Stream {
	st := &Stream{s: s, id: id, local: local, name: name, params: params, priority: priority,
		send: initialStreamWindow, recv: initialStreamWindow}
	s.streams[id] = st
	if !local {
		s.peerCount++
	}
	return st
}

func (s *Session) retire(st *Stream, err error) {
	delete(s.streams, st.id)
	if !st.local {
		s.peerCount--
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
	st.err = err
	if err != nil {
		st.discard()
	}
	s.wake()
}

func (s *Session) refuse(st *Stream, code Code) {
	s.retire(st, &Error{code, ""})
	s.enqueue(Frame{Type: Rst, StreamID: st.id, Payload: encodeUint32(uint32(code))})
}

func encodeUint32(n uint32) []byte { return binary.BigEndian.AppendUint32(nil, n) }
func decodeError(p []byte) *Error  { return &Error{Code(binary.BigEndian.Uint32(p)), string(p[4:])} }
func goAwayFrame(id uint32, code Code) Frame {
	return Frame{Type: GoAway, Payload: binary.BigEndian.AppendUint32(encodeUint32(id), uint32(code))}
}

func (s *Session) localID(id uint32) bool { return (id&1 != 0) == s.initiator }

func (s *Session) knownID(id uint32) bool {
	if s.localID(id) {
		return id <= s.lastLocal
	}
	if id > s.lastPeer {
		return false
	}
	i := sort.Search(len(s.peerGaps), func(i int) bool { return s.peerGaps[i].last >= id })
	return i == len(s.peerGaps) || id < s.peerGaps[i].first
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
			return s.addSendCredit(&s.connSend, f.Payload)
		}
	}
	st := s.streams[f.StreamID]
	if st == nil && !s.knownID(f.StreamID) {
		return protocolError("frame for unopened stream")
	}
	if f.Type == Data {
		n := int64(len(f.Payload))
		if n > s.connRecv {
			return &Error{FlowControlError, "connection receive window exceeded"}
		}
		s.connRecv -= n
		if st != nil {
			if st.peerFin || (st.local && !st.accepted) || st.priority != f.Priority {
				return protocolError("invalid DATA stream state or priority")
			}
			if n > st.recv {
				return &Error{FlowControlError, "stream receive window exceeded"}
			}
			st.recv -= n
			st.buffer.Write(f.Payload)
		}
		s.credit(0, int(n))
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
		s.retire(st, decodeError(f.Payload))
	case WindowUpdate:
		return s.addSendCredit(&st.send, f.Payload)
	}
	return nil
}

func (s *Session) addSendCredit(window *int64, p []byte) error {
	inc := int64(binary.BigEndian.Uint32(p))
	if *window+inc > maxWindow {
		return &Error{FlowControlError, "send window overflow"}
	}
	*window += inc
	s.wake()
	return nil
}

func (s *Session) receiveOpen(f Frame) error {
	id := f.StreamID
	if s.localID(id) || id <= s.lastPeer {
		return protocolError("invalid OPEN stream ID")
	}
	next := uint32(2)
	if !s.initiator {
		next = 1
	}
	if s.lastPeer != 0 {
		next = s.lastPeer + 2
	}
	if id > next {
		s.peerGaps = append(s.peerGaps, idGap{next, id - 2})
	}
	s.lastPeer = id
	if s.sentGoAway || s.peerCount >= maxPeerStreams {
		code := TooManyStreams
		if s.sentGoAway {
			code = RefusedStream
		}
		s.enqueue(Frame{Type: Rst, StreamID: id, Payload: encodeUint32(uint32(code))})
		return nil
	}
	n := 1 + int(f.Payload[0])
	st := s.addStream(id, false, string(f.Payload[1:n]), f.Payload[n:], f.Priority)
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
