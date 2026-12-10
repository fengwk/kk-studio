package mux

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"testing"
)

func flowTestSession() *Session {
	return &Session{
		streams:   make(map[uint32]*Stream),
		updates:   make(map[creditKey]*Frame),
		connSend:  initialConnWindow,
		connRecv:  initialConnWindow,
		batchSend: initialBatchWindow,
		batchRecv: initialBatchWindow,
	}
}

func flowTestStream(s *Session, id uint32, priority uint8, local bool) *Stream {
	if !local {
		return s.addPeerStream(id, "flow-test", nil, priority)
	}
	st := newStream(s, id, true, "flow-test", nil, priority)
	s.streams[id] = st
	s.localCount++
	return st
}

func flowTestQueue(s *Session, st *Stream, data []byte) *dataWrite {
	request := &dataWrite{data: data}
	st.pending = request
	st.ready = s.ready[st.priority].PushBack(st)
	return request
}

func flowTestErrorCode(err error, want Code) bool {
	var muxErr *Error
	return errors.As(err, &muxErr) && muxErr.Code == want
}

func flowTestIncrement(f *Frame) uint32 {
	return binary.BigEndian.Uint32(f.Payload)
}

// Receiving DATA returns connection credit when its queued update is dispatched,
// while stream credit is returned only as the application reads buffered bytes.
func TestFlowReceiveWindowsAndCreditTiming(t *testing.T) {
	s := flowTestSession()
	st := flowTestStream(s, 2, 1, false)
	st.accepted = true
	payload := []byte("abcdefghij")

	if err := s.receive(Frame{Type: Data, StreamID: st.id, Priority: st.priority, Payload: payload}); err != nil {
		t.Fatalf("receive DATA: %v", err)
	}
	if got, want := s.connRecv, int64(initialConnWindow-len(payload)); got != want {
		t.Fatalf("connection receive window = %d, want %d before WINDOW_UPDATE dispatch", got, want)
	}
	if got, want := st.recv, int64(initialStreamWindow-len(payload)); got != want {
		t.Fatalf("stream receive window = %d, want %d before application read", got, want)
	}
	if got := st.buffer.Len(); got != len(payload) {
		t.Fatalf("buffered bytes = %d, want %d", got, len(payload))
	}
	if got := s.controls.Len(); got != 1 {
		t.Fatalf("queued controls = %d, want one connection WINDOW_UPDATE", got)
	}

	f, _ := s.nextFrame()
	if f == nil || f.Type != WindowUpdate || f.StreamID != 0 || flowTestIncrement(f) != uint32(len(payload)) {
		t.Fatalf("dispatched connection credit = %#v, want WINDOW_UPDATE(0, %d)", f, len(payload))
	}
	if got, want := s.connRecv, int64(initialConnWindow); got != want {
		t.Fatalf("connection receive window after dispatch = %d, want %d", got, want)
	}
	if got, want := st.recv, int64(initialStreamWindow-len(payload)); got != want {
		t.Fatalf("stream window changed before application read: got %d, want %d", got, want)
	}

	buf := make([]byte, 4)
	n, err := st.Read(buf)
	if err != nil || n != len(buf) || !bytes.Equal(buf, payload[:len(buf)]) {
		t.Fatalf("Read() = %d, %v, %q", n, err, buf[:n])
	}
	if got, want := st.recv, int64(initialStreamWindow-len(payload)); got != want {
		t.Fatalf("stream receive window restored before WINDOW_UPDATE dispatch: got %d, want %d", got, want)
	}
	f, _ = s.nextFrame()
	if f == nil || f.Type != WindowUpdate || f.StreamID != st.id || flowTestIncrement(f) != uint32(n) {
		t.Fatalf("dispatched stream credit = %#v, want WINDOW_UPDATE(%d, %d)", f, st.id, n)
	}
	if got, want := st.recv, int64(initialStreamWindow-len(payload)+n); got != want {
		t.Fatalf("stream receive window after dispatch = %d, want %d", got, want)
	}
}

func TestFlowSenderUsesSmallerWindow(t *testing.T) {
	for _, tc := range []struct {
		name            string
		connSend        int64
		streamSend      int64
		wantPayload     int
		wantConnAfter   int64
		wantStreamAfter int64
	}{
		{name: "connection window", connSend: 3, streamSend: 10, wantPayload: 3, wantConnAfter: 0, wantStreamAfter: 7},
		{name: "stream window", connSend: 10, streamSend: 2, wantPayload: 2, wantConnAfter: 8, wantStreamAfter: 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := flowTestSession()
			st := flowTestStream(s, 1, 1, true)
			st.send, s.connSend = tc.streamSend, tc.connSend
			flowTestQueue(s, st, bytes.Repeat([]byte{0x41}, 8))

			f, _ := s.nextFrame()
			if f == nil || f.Type != Data || len(f.Payload) != tc.wantPayload {
				t.Fatalf("next DATA = %#v, want payload length %d", f, tc.wantPayload)
			}
			if s.connSend != tc.wantConnAfter || st.send != tc.wantStreamAfter {
				t.Fatalf("remaining send windows = (%d, %d), want (%d, %d)", s.connSend, st.send, tc.wantConnAfter, tc.wantStreamAfter)
			}
			if f, _ := s.nextFrame(); f != nil {
				t.Fatalf("sent another DATA without credit: %#v", f)
			}
		})
	}
}

func TestFlowReceiveOverflowIsConnectionError(t *testing.T) {
	t.Run("connection receive window", func(t *testing.T) {
		s := flowTestSession()
		st := flowTestStream(s, 2, 0, false)
		st.accepted = true
		s.connRecv = 2
		err := s.receive(Frame{Type: Data, StreamID: st.id, Priority: st.priority, Payload: []byte("123")})
		if !flowTestErrorCode(err, FlowControlError) {
			t.Fatalf("receive over connection window error = %v, want FLOW_CONTROL_ERROR", err)
		}
	})

	t.Run("stream receive window", func(t *testing.T) {
		s := flowTestSession()
		st := flowTestStream(s, 2, 0, false)
		st.accepted = true
		st.recv = 2
		err := s.receive(Frame{Type: Data, StreamID: st.id, Priority: st.priority, Payload: []byte("123")})
		if !flowTestErrorCode(err, FlowControlError) {
			t.Fatalf("receive over stream window error = %v, want FLOW_CONTROL_ERROR", err)
		}
	})
}

func TestFlowSendWindowOverflow(t *testing.T) {
	for _, tc := range []struct {
		name string
		id   uint32
	}{
		{name: "connection", id: 0},
		{name: "stream", id: 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := flowTestSession()
			st := flowTestStream(s, tc.id, 1, true)
			s.connSend, st.send = maxWindow-1, maxWindow-1
			update := Frame{Type: WindowUpdate, StreamID: tc.id, Payload: encodeUint32(1)}
			if err := s.receive(update); err != nil {
				t.Fatalf("increment to exactly maxWindow: %v", err)
			}
			window := st.send
			if tc.id == 0 {
				window = s.connSend
			}
			if window != maxWindow {
				t.Fatalf("window = %d, want %d", window, maxWindow)
			}
			beforeConn, beforeStream := s.connSend, st.send
			err := s.receive(update)
			if !flowTestErrorCode(err, FlowControlError) {
				t.Fatalf("overflow error = %v, want FLOW_CONTROL_ERROR", err)
			}
			if s.connSend != beforeConn || st.send != beforeStream {
				t.Fatalf("overflow mutated send windows: connection %d, stream %d", s.connSend, st.send)
			}
		})
	}
}

func TestFlowControlFramesPrecedeBlockedData(t *testing.T) {
	s := flowTestSession()
	blocked := flowTestStream(s, 1, 1, true)
	blocked.send = 0
	flowTestQueue(s, blocked, []byte("blocked"))
	data := flowTestStream(s, 3, 2, true)
	flowTestQueue(s, data, []byte("bulk"))
	reset := flowTestStream(s, 5, 1, true)

	if err := s.receive(Frame{Type: Ping, Payload: []byte("pingpong")}); err != nil {
		t.Fatalf("receive PING: %v", err)
	}
	if !s.credit(0, 0, 7) {
		t.Fatal("queue connection WINDOW_UPDATE")
	}
	reset.Reset(Cancel)

	want := []Type{Ping, WindowUpdate, Rst, Data}
	for i, typ := range want {
		f, _ := s.nextFrame()
		if f == nil || f.Type != typ {
			t.Fatalf("frame %d = %#v, want type %d", i, f, typ)
		}
		if typ == Ping && f.Flags != 1 {
			t.Fatalf("PING flags = %d, want acknowledgment", f.Flags)
		}
		if typ == WindowUpdate && (f.StreamID != 0 || flowTestIncrement(f) != 7) {
			t.Fatalf("WINDOW_UPDATE = %#v, want connection increment 7", f)
		}
		if typ == Rst && f.StreamID != reset.id {
			t.Fatalf("RST stream = %d, want %d", f.StreamID, reset.id)
		}
	}
	if f, _ := s.nextFrame(); f != nil {
		t.Fatalf("unexpected frame after queued data: %#v", f)
	}
}

// Fill an actual stream without reading from it. The carrier must still serve
// control traffic, return credit after an application read, and discard late DATA.
func TestFlowSlowConsumerDoesNotBlockControls(t *testing.T) {
	s, raw := rawPeerSession(t, false)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	open := openFrame(1)
	open.Priority = 2
	if err := raw.write(open); err != nil {
		t.Fatal(err)
	}
	st, err := s.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := st.Accept(nil); err != nil {
		t.Fatal(err)
	}
	expect := func(typ Type, flags uint8, id uint32, payload []byte) {
		t.Helper()
		f, err := raw.read()
		if err != nil || f.Type != typ || f.Flags != flags || f.StreamID != id || !bytes.Equal(f.Payload, payload) {
			t.Fatalf("frame = %#v, %v; want type %d flags %d stream %d payload %x", f, err, typ, flags, id, payload)
		}
	}
	expect(OpenAck, 0, 1, nil)
	data := Frame{Type: Data, StreamID: 1, Priority: st.Priority(), Payload: make([]byte, maxDataPayload)}
	for i := 0; i < initialStreamWindow/maxDataPayload; i++ {
		if err := raw.write(data); err != nil {
			t.Fatal(err)
		}
		expect(WindowUpdate, 1, 0, encodeUint32(maxDataPayload))
	}
	ping := []byte("pingpong")
	if err := raw.write(Frame{Type: Ping, Payload: ping}); err != nil {
		t.Fatal(err)
	}
	expect(Ping, 1, 0, ping)
	if n, err := st.Read(make([]byte, 1)); n != 1 || err != nil {
		t.Fatalf("stream read = %d, %v", n, err)
	}
	expect(WindowUpdate, 0, 1, encodeUint32(1))
	if err := st.Reset(Cancel); err != nil {
		t.Fatal(err)
	}
	expect(Rst, 0, 1, encodeUint32(uint32(Cancel)))
	data.Payload = data.Payload[:1]
	if err := raw.write(data); err != nil {
		t.Fatal(err)
	}
	expect(WindowUpdate, 1, 0, encodeUint32(1))
}

func TestFlowDataPriorityAndSameTierFairness(t *testing.T) {
	s := flowTestSession()
	low := flowTestStream(s, 1, 0, true)
	first := flowTestStream(s, 3, 1, true)
	second := flowTestStream(s, 5, 1, true)
	high := flowTestStream(s, 7, 2, true)
	flowTestQueue(s, low, []byte("0"))
	flowTestQueue(s, first, bytes.Repeat([]byte("1"), maxDataPayload+1))
	flowTestQueue(s, second, bytes.Repeat([]byte("2"), maxDataPayload+1))
	flowTestQueue(s, high, []byte("3"))

	// Requeue active writers at the tail as Write does after each frame.
	want := []uint32{low.id, first.id, second.id, first.id, second.id, high.id}
	for _, id := range want {
		f, request := s.nextFrame()
		if f == nil || f.Type != Data || f.StreamID != id {
			t.Fatalf("next DATA = %#v, want stream %d", f, id)
		}
		if id == first.id || id == second.id {
			st := s.streams[id]
			remaining := request.data[len(f.Payload):]
			if len(remaining) != 0 {
				flowTestQueue(s, st, remaining)
			}
		}
	}
}
