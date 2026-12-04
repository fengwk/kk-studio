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
		if f.Type == Ping && f.Flags == 0 {
			s.pingPending = false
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
		f := s.controls.Remove(front).(*Frame)
		if f.Type == WindowUpdate {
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
			n := min(int(s.connSend), int(st.send), len(request.data), maxDataPayload)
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
			pingAt := later(later(s.lastSend, s.lastRecv), s.lastPing).Add(pingInterval)
			if !s.pingPending && !now.Before(pingAt) {
				s.pingPending = true
				s.lastPing = now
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
