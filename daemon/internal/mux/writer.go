package mux

import (
	"context"
	"encoding/binary"
	"io"
	"time"
)

func (s *Session) writeLoop() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for s.err == nil {
		f, request := s.nextFrame()
		if s.err != nil {
			return
		}
		if f == nil {
			if s.sentGoAway && len(s.streams) == 0 {
				s.finish(io.EOF)
				return
			}
			_ = s.wait(context.Background())
			continue
		}
		terminal := s.fatal
		s.mu.Unlock()
		err := s.wire.write(*f)
		s.mu.Lock()
		if terminal != nil {
			s.finish(terminal)
			return
		}
		if err != nil {
			if s.fatal != nil {
				err = s.fatal
			} else {
				err = s.carrierError(err)
			}
			s.finish(err)
			return
		}
		s.lastSend = s.clock.Now()
		switch f.Type {
		case OpenAck:
			s.lastAccepted = max(s.lastAccepted, f.StreamID)
		case Fin:
			if st := s.streams[f.StreamID]; st != nil {
				st.finSent = true
				st.maybeRetire()
			}
		case Ping:
			if f.Flags == 0 {
				s.pingPending = false
			}
		}
		if request != nil {
			request.written = len(f.Payload)
			request.done = true
			s.wake()
		}
	}
}

// nextFrame is called under the session mutex. Controls always win over
// queued DATA. A DATA writer requeues at the tail for each subsequent frame.
func (s *Session) nextFrame() (*Frame, *dataWrite) {
	for front := s.controls.Front(); front != nil; front = s.controls.Front() {
		pending := s.controls.Remove(front).(*control)
		f, st := &pending.Frame, pending.stream
		if st != nil {
			st.queued = nil
		}
		switch f.Type {
		case Open:
			if err := pending.ctx.Err(); err != nil {
				s.retire(st, err)
				continue
			}
			id := nextStreamID(s.lastLocal, s.initiator)
			if id == 0 {
				s.retire(st, &Error{RefusedStream, "stream IDs exhausted"})
				s.startDrain(NoError)
				continue
			}
			st.id, f.StreamID, s.lastLocal = id, id, id
			s.streams[id] = st
			s.wake()
		case OpenAck:
			st.accepted = true
			s.wake()
		case GoAway:
			// The writer has completed every earlier ACK at this point.
			binary.BigEndian.PutUint32(f.Payload, s.lastAccepted)
		case Fin:
			if s.streams[f.StreamID] == nil {
				continue
			}
		case Ping:
			if f.Flags == 0 && s.clock.Now().Before(s.pingAt()) {
				s.pingPending = false
				continue
			}
		case WindowUpdate:
			delete(s.updates, f.StreamID)
			inc := int64(binary.BigEndian.Uint32(f.Payload))
			if f.StreamID == 0 {
				s.connRecv += inc
			} else if st := s.streams[f.StreamID]; st != nil {
				st.recv += inc
			} else {
				continue
			}
		}
		return f, nil
	}
	if s.connSend == 0 {
		return nil, nil
	}
	for i := range s.ready {
		q := &s.ready[i]
		for e := q.Front(); e != nil; e = e.Next() {
			st := e.Value.(*Stream)
			if st.send == 0 {
				continue
			}
			q.Remove(e)
			st.ready = nil
			request := st.pending
			n := min(int(s.connSend), int(st.send), len(request.data), maxDataPayload, s.wire.maxFramePayload())
			// Reset can return Write while this frame is in carrier I/O.
			// Keep the frame independent of the caller's write buffer.
			p := append([]byte(nil), request.data[:n]...)
			st.send -= int64(n)
			s.connSend -= int64(n)
			return &Frame{Type: Data, StreamID: st.id, Priority: st.priority, Payload: p}, request
		}
	}
	return nil, nil
}

func (s *Session) keepalive() {
	for {
		s.mu.Lock()
		if s.err != nil {
			s.mu.Unlock()
			return
		}
		now := s.clock.Now()
		if !s.stoppingAt.IsZero() && !now.Before(s.stoppingAt) {
			if s.fatal != nil {
				s.finish(s.fatal)
			} else {
				s.finish(&Error{Timeout, "GOAWAY drain timeout"})
			}
			s.mu.Unlock()
			return
		}
		next := s.stoppingAt
		if s.fatal == nil {
			recvDeadline := s.lastRecv.Add(idleTimeout)
			if !now.Before(recvDeadline) {
				s.finish(&Error{Timeout, "no incoming frames"})
				s.mu.Unlock()
				return
			}
			next = earlier(next, recvDeadline)
			pingAt := s.pingAt()
			if !s.pingPending && !now.Before(pingAt) {
				s.pingPending = true
				s.enqueue(Frame{Type: Ping, Payload: binary.BigEndian.AppendUint64(nil, uint64(now.UnixNano()))})
				pingAt = now.Add(pingInterval)
			}
			// Recheck after one interval even if a previous ping is stuck in I/O.
			if !pingAt.After(now) {
				pingAt = now.Add(pingInterval)
			}
			next = earlier(next, pingAt)
		}
		s.mu.Unlock()
		timer, stop := s.clock.NewTimer(next)
		select {
		case <-s.done:
			stop()
			return
		case <-s.deadlineChanged:
		case <-timer:
		}
		stop()
	}
}

func (s *Session) pingAt() time.Time {
	return later(s.lastSend, s.lastRecv).Add(pingInterval)
}

func earlier(a, b time.Time) time.Time {
	if a.IsZero() || b.Before(a) {
		return b
	}
	return a
}

func later(a, b time.Time) time.Time {
	if a.Before(b) {
		return b
	}
	return a
}
