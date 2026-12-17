package mux

import (
	"bytes"
	"context"
	"encoding/binary"
	"testing"
)

func TestFlowWeightedDataAndFINOnWire(t *testing.T) {
	s, raw := rawPeerSession(t, false)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	read := func() Frame {
		t.Helper()
		f, err := raw.read()
		if err != nil {
			t.Fatal(err)
		}
		return f
	}
	send := func(f Frame) {
		t.Helper()
		if err := raw.write(f); err != nil {
			t.Fatal(err)
		}
	}
	var streams []*Stream
	for i, priority := range []uint8{0, 0, 1, 2} {
		f := openFrame(uint32(2*i + 1))
		f.Priority = priority
		send(f)
		st, err := s.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if err := st.Accept(nil); err != nil {
			t.Fatal(err)
		}
		if ack := read(); ack.Type != OpenAck || ack.StreamID != st.id {
			t.Fatalf("unexpected OPEN_ACK: %+v", ack)
		}
		streams = append(streams, st)
	}
	// The unbuffered carrier blocks the writer on the PING ACK until every
	// Write is queued. Enqueue in order so same-tier expectations are exact.
	ping := []byte("pingpong")
	send(Frame{Type: Ping, Payload: ping})
	left := map[uint32]int{1: 8, 3: 8, 5: 8, 7: 2}
	results := make(chan error, len(streams))
	for _, st := range streams {
		payload := bytes.Repeat([]byte{byte(st.id)}, left[st.id]*maxDataPayload)
		go func() {
			_, err := st.Write(payload)
			if err == nil {
				err = st.CloseWrite()
			}
			results <- err
		}()
		s.mu.Lock()
		for st.ready == nil && ctx.Err() == nil {
			_ = s.wait(ctx)
		}
		ready := st.ready != nil
		s.mu.Unlock()
		if !ready {
			t.Fatal("Write did not queue")
		}
	}
	if ack := read(); ack.Type != Ping || ack.Flags != 1 || !bytes.Equal(ack.Payload, ping) {
		t.Fatalf("control did not precede DATA: %+v", ack)
	}
	want := []uint32{1, 3, 1, 3, 1, 3, 1, 3, 5, 5, 5, 5, 7}
	want = append(want, want...)
	finished := map[uint32]bool{}
	for len(want) != 0 || len(finished) != len(streams) {
		f := read()
		if f.Type == Fin && f.StreamID <= 7 && f.StreamID%2 == 1 && left[f.StreamID] == 0 && !finished[f.StreamID] {
			finished[f.StreamID] = true
			continue
		}
		if f.Type != Data || len(want) == 0 || f.StreamID != want[0] || len(f.Payload) != maxDataPayload {
			t.Fatalf("unexpected frame type=%d stream=%d size=%d; remaining DATA order %v", f.Type, f.StreamID, len(f.Payload), want)
		}
		for _, b := range f.Payload {
			if b != byte(f.StreamID) {
				t.Fatal("wrong DATA payload")
			}
		}
		left[f.StreamID]--
		want = want[1:]
	}
	for range streams {
		if err := <-results; err != nil {
			t.Fatal(err)
		}
	}
}

func TestFlowInactiveTierStartsFreshAndCapsFrame(t *testing.T) {
	s := flowTestSession()
	first := flowTestStream(s, 1, 0, true)
	second := flowTestStream(s, 3, 1, true)
	pick := func(st *Stream, size int) {
		t.Helper()
		f, _ := s.nextFrame()
		if f == nil || f.StreamID != st.id || len(f.Payload) != size {
			t.Fatalf("next frame = %v; want stream %d size %d", f != nil, st.id, size)
		}
	}
	flowTestQueue(s, first, make([]byte, 7))
	pick(first, 7)
	flowTestQueue(s, second, make([]byte, 1))
	pick(second, 1) // Skips tier 0 and drops its remaining quantum.
	flowTestQueue(s, first, make([]byte, 9))
	pick(first, 9)
	// Tier 0 has a fresh 8*MAX_DATA budget, less the 9 bytes just sent.
	for range 7 {
		flowTestQueue(s, first, make([]byte, maxDataPayload))
		pick(first, maxDataPayload)
	}
	flowTestQueue(s, first, make([]byte, maxDataPayload))
	pick(first, maxDataPayload-9)
	flowTestQueue(s, second, make([]byte, 1))
	pick(second, 1)
}

func TestFlowBatchQuotaSurvivesReset(t *testing.T) {
	s := flowTestSession()
	a := flowTestStream(s, 1, 2, true)
	b := flowTestStream(s, 3, 2, true)
	flowTestQueue(s, a, make([]byte, maxDataPayload))
	flowTestQueue(s, b, make([]byte, maxDataPayload))
	if f, _ := s.nextFrame(); f == nil || f.StreamID != a.id || len(f.Payload) != maxDataPayload {
		t.Fatal("first batch stream did not send")
	}
	for range 15 {
		f, _ := s.nextFrame()
		if f == nil || f.StreamID != b.id || len(f.Payload) != maxDataPayload {
			t.Fatal("batch stopped before consuming its shared quota")
		}
		flowTestQueue(s, b, make([]byte, maxDataPayload))
	}
	if err := s.receive(Frame{Type: Rst, StreamID: a.id, Payload: encodeUint32(uint32(Cancel))}); err != nil {
		t.Fatal(err)
	}
	for _, id := range []uint32{0, b.id} {
		if err := s.receive(Frame{Type: WindowUpdate, StreamID: id, Payload: encodeUint32(maxDataPayload)}); err != nil {
			t.Fatal(err)
		}
	}
	if f, _ := s.nextFrame(); f != nil {
		t.Fatal("RST or ordinary WINDOW_UPDATE restored batch credit")
	}
	interactive := flowTestStream(s, 5, 1, true)
	flowTestQueue(s, interactive, []byte{1})
	if f, _ := s.nextFrame(); f == nil || f.StreamID != interactive.id {
		t.Fatal("exhausted batch quota blocked interactive traffic")
	}
	before := s.connSend
	if err := s.receive(Frame{Type: WindowUpdate, Flags: 1, Payload: encodeUint32(13)}); err != nil {
		t.Fatal(err)
	}
	if s.connSend != before+13 {
		t.Fatal("flagged update did not restore connection credit")
	}
	if f, _ := s.nextFrame(); f == nil || f.StreamID != b.id || len(f.Payload) != 13 {
		t.Fatal("flagged update did not restore exactly 13 batch bytes")
	}
}

func TestFlowBatchReceiveCreditCoalescing(t *testing.T) {
	s := flowTestSession()
	a := flowTestStream(s, 2, 2, false)
	b := flowTestStream(s, 4, 1, false)
	s.initiator, s.lastPeer = true, b.id
	data := Frame{Type: Data, StreamID: a.id, Priority: a.priority, Payload: make([]byte, maxDataPayload)}
	if err := s.receive(data); err != nil {
		t.Fatal(err)
	}
	if err := a.Reset(Cancel); err != nil {
		t.Fatal(err)
	}
	if err := s.receive(Frame{Type: Data, StreamID: b.id, Priority: b.priority, Payload: []byte{1}}); err != nil {
		t.Fatal(err)
	}
	// Late DATA for the reset stream consumes and returns the same credit as
	// buffered DATA, even while the previous credit is still queued.
	for range 15 {
		if err := s.receive(data); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.receive(data); !flowTestErrorCode(err, FlowControlError) {
		t.Fatalf("received more batch DATA before returning credit: %v", err)
	}
	for _, want := range []struct {
		typ   Type
		id    uint32
		flags uint8
		value uint32
	}{
		{WindowUpdate, 0, 1, 256 * 1024},
		{Rst, a.id, 0, uint32(Cancel)},
		{WindowUpdate, 0, 0, 1},
	} {
		f, _ := s.nextFrame()
		if f == nil || f.Type != want.typ || f.StreamID != want.id || f.Flags != want.flags || flowTestIncrement(f) != want.value {
			t.Fatalf("queued frame = %+v, want %+v", f, want)
		}
	}
	if f, _ := s.nextFrame(); f != nil || s.connRecv != initialConnWindow || s.batchRecv != initialBatchWindow {
		t.Fatalf("after credit dispatch: frame=%+v conn=%d batch=%d", f, s.connRecv, s.batchRecv)
	}
}

func TestFlowRejectsInvalidBatchUpdatesOnWire(t *testing.T) {
	for _, tc := range []struct {
		name  string
		id    uint32
		flags uint8
		code  Code
	}{
		{"stream flag", 1, 1, ProtocolError},
		{"unknown flag", 0, 3, ProtocolError},
		{"batch overflow", 0, 1, FlowControlError},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, raw := rawPeerSession(t, false)
			// Encode a legal frame, then mutate the raw flags to bypass local validation.
			body, err := EncodeFrame(Frame{Type: WindowUpdate, StreamID: tc.id, Payload: encodeUint32(1)})
			if err != nil {
				t.Fatal(err)
			}
			body[2] = tc.flags
			if err := writeRecord(raw.conn, body); err != nil {
				t.Fatal(err)
			}
			f, err := raw.read()
			if err != nil || f.Type != GoAway || Code(binary.BigEndian.Uint32(f.Payload[4:])) != tc.code {
				t.Fatalf("frame = %+v, %v; want GOAWAY code %d", f, err, tc.code)
			}
			<-s.Done()
			if !flowTestErrorCode(s.Err(), tc.code) {
				t.Fatalf("session error = %v, want code %d", s.Err(), tc.code)
			}
		})
	}
}
