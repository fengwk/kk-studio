package mux

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
)

const sessionTestTimeout = 3 * time.Second

func TestSessionStreamLifecycle(t *testing.T) {
	client, server := pairedSessions(t)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()

	out, err := client.OpenStream(ctx, "test", []byte("open params"), 1)
	if err != nil {
		t.Fatal(err)
	}
	if out.ID() != 1 {
		t.Fatalf("first initiator stream ID = %d, want 1", out.ID())
	}
	in, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if in.ID() != out.ID() || in.Type() != "test" || string(in.Params()) != "open params" {
		t.Fatalf("accepted stream = id %d, type %q, params %q", in.ID(), in.Type(), in.Params())
	}
	// The opener must be able to send before the receiver admits the stream.
	if n, err := out.Write([]byte("payload")); err != nil || n != len("payload") {
		t.Fatalf("optimistic Write() = %d, %v", n, err)
	}
	if err := in.Accept([]byte("ack params")); err != nil {
		t.Fatal(err)
	}
	ack, err := out.WaitOpen(ctx)
	if err != nil || string(ack) != "ack params" {
		t.Fatalf("WaitOpen() = %q, %v; want ack params", ack, err)
	}

	got := make([]byte, len("payload"))
	if _, err := io.ReadFull(in, got); err != nil || string(got) != "payload" {
		t.Fatalf("read payload = %q, %v", got, err)
	}
	if err := out.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := in.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("peer read after FIN = %v, want EOF", err)
	}
	if _, err := in.Write([]byte("reply")); err != nil {
		t.Fatalf("write in still-open direction: %v", err)
	}
	if err := in.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if reply, err := io.ReadAll(out); err != nil || string(reply) != "reply" {
		t.Fatalf("reply after local FIN = %q, %v", reply, err)
	}
	for _, s := range []*Session{client, server} {
		waitForNoStreams(t, ctx, s)
	}
}

func TestSessionRefusesOptimisticData(t *testing.T) {
	client, server := pairedSessions(t)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	out, err := client.OpenStream(ctx, "test", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	in, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := out.Write([]byte("discard me")); err != nil {
		t.Fatal(err)
	}
	if err := in.Reset(UnsupportedStreamType); err != nil {
		t.Fatal(err)
	}
	if _, err := out.WaitOpen(ctx); !protocolErrorCode(err, UnsupportedStreamType) {
		t.Fatalf("WaitOpen() = %v, want UNSUPPORTED_STREAM_TYPE", err)
	}
	if n, err := in.Read(make([]byte, 10)); n != 0 || !protocolErrorCode(err, UnsupportedStreamType) {
		t.Fatalf("Read() = %d, %v, want discarded optimistic data", n, err)
	}
}

func TestSessionStreamNumberingAndSequentialPeerIDs(t *testing.T) {
	t.Run("local IDs use the first value, parity, and increments of two", func(t *testing.T) {
		client, server := pairedSessions(t)
		ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
		defer cancel()
		for _, tc := range []struct {
			opener, peer *Session
			want         []uint32
			name         string
		}{
			{client, server, []uint32{1, 3}, "initiator"},
			{server, client, []uint32{2, 4}, "responder"},
		} {
			for i, want := range tc.want {
				st, err := tc.opener.OpenStream(ctx, "test", nil, 0)
				if err != nil {
					t.Fatal(err)
				}
				if st.ID() != want {
					t.Fatalf("%s stream %d ID = %d, want %d", tc.name, i, st.ID(), want)
				}
				peer, err := tc.peer.AcceptStream(ctx)
				if err != nil {
					t.Fatal(err)
				}
				if peer.ID() != want {
					t.Fatalf("accepted %s stream ID = %d, want %d", tc.name, peer.ID(), want)
				}
				if err := peer.Accept(nil); err != nil {
					t.Fatal(err)
				}
				if _, err := st.WaitOpen(ctx); err != nil {
					t.Fatal(err)
				}
				if err := st.Reset(Cancel); err != nil {
					t.Fatal(err)
				}
			}
		}
	})

	for _, direction := range []struct {
		name      string
		initiator bool
		ids       [][]uint32
	}{
		{name: "peer initiator", initiator: false, ids: [][]uint32{{3}, {2}, {1, 5}}},
		{name: "peer responder", initiator: true, ids: [][]uint32{{4}, {1}, {2, 6}}},
	} {
		for _, tc := range []struct {
			name string
			ids  []uint32
		}{{"invalid first ID", direction.ids[0]}, {"wrong parity", direction.ids[1]}, {"skipped increment", direction.ids[2]}} {
			t.Run(direction.name+"/"+tc.name, func(t *testing.T) {
				_, raw := rawPeerSession(t, direction.initiator)
				for _, id := range tc.ids {
					if err := raw.write(openFrame(id)); err != nil {
						t.Fatal(err)
					}
				}
				if f, err := raw.read(); err != nil || f.Type != GoAway || Code(binary.BigEndian.Uint32(f.Payload[4:8])) != ProtocolError {
					t.Fatalf("GOAWAY for invalid OPEN sequence = %#v, %v; want PROTOCOL_ERROR", f, err)
				}
			})
		}
	}

	for _, initiator := range []bool{false, true} {
		t.Run(map[bool]string{false: "peer initiator", true: "peer responder"}[initiator]+"/future frame", func(t *testing.T) {
			_, raw := rawPeerSession(t, initiator)
			first := uint32(1)
			if initiator {
				first = 2
			}
			if err := raw.write(openFrame(first)); err != nil {
				t.Fatal(err)
			}
			if err := raw.write(Frame{Type: Fin, StreamID: first + 4}); err != nil {
				t.Fatal(err)
			}
			if f, err := raw.read(); err != nil || f.Type != GoAway || Code(binary.BigEndian.Uint32(f.Payload[4:8])) != ProtocolError {
				t.Fatalf("GOAWAY for future stream frame = %#v, %v; want PROTOCOL_ERROR", f, err)
			}
		})
	}
}

func TestSessionPeerStreamLimit(t *testing.T) {
	s, raw := rawPeerSession(t, false)
	for i := uint32(1); i <= maxStreams+1; i++ {
		if err := raw.write(openFrame(i*2 - 1)); err != nil {
			t.Fatalf("send OPEN %d: %v", i, err)
		}
	}
	f, err := raw.read()
	if err != nil {
		t.Fatal(err)
	}
	if f.Type != Rst || f.StreamID != 2*uint32(maxStreams+1)-1 || Code(binary.BigEndian.Uint32(f.Payload)) != TooManyStreams {
		t.Fatalf("limit response = %#v, want RST(TOO_MANY_STREAMS) for stream %d", f, 2*uint32(maxStreams+1)-1)
	}
	s.mu.Lock()
	peerCount := s.peerCount
	s.mu.Unlock()
	if peerCount != maxStreams {
		t.Fatalf("active peer stream count = %d, want %d", peerCount, maxStreams)
	}
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	for i := uint32(1); i <= maxStreams; i++ {
		st, err := s.AcceptStream(ctx)
		if err != nil {
			t.Fatalf("accept stream %d: %v", i, err)
		}
		if st.ID() != 2*i-1 {
			t.Fatalf("accepted stream ID = %d, want %d", st.ID(), 2*i-1)
		}
	}
}

func TestSessionGoAwayUsesLastAcceptedPeerStream(t *testing.T) {
	s, raw := rawPeerSession(t, false)
	if err := raw.write(openFrame(1)); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	accepted, err := s.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := accepted.Accept(nil); err != nil {
		t.Fatal(err)
	}
	ack, err := raw.read()
	if err != nil || ack.Type != OpenAck || ack.StreamID != 1 {
		t.Fatalf("accepted stream response = %#v, %v; want OPEN_ACK for 1", ack, err)
	}
	if err := raw.write(openFrame(3)); err != nil {
		t.Fatal(err)
	}
	if err := s.GoAway(NoError); err != nil {
		t.Fatal(err)
	}
	f, err := raw.read()
	if err != nil {
		t.Fatal(err)
	}
	if f.Type != GoAway || binary.BigEndian.Uint32(f.Payload[:4]) != 1 || Code(binary.BigEndian.Uint32(f.Payload[4:8])) != NoError {
		t.Fatalf("GOAWAY = %#v, want last accepted peer stream 1 and NO_ERROR", f)
	}
	f, err = raw.read()
	if err != nil {
		t.Fatal(err)
	}
	if f.Type != Rst || f.StreamID != 3 || Code(binary.BigEndian.Uint32(f.Payload)) != RefusedStream {
		t.Fatalf("unaccepted stream drain response = %#v, want REFUSED_STREAM for 3", f)
	}
	if err := raw.write(openFrame(5)); err != nil {
		t.Fatal(err)
	}
	f, err = raw.read()
	if err != nil || f.Type != Rst || f.StreamID != 5 || Code(binary.BigEndian.Uint32(f.Payload)) != RefusedStream {
		t.Fatalf("OPEN after GOAWAY response = %#v, %v; want REFUSED_STREAM for 5", f, err)
	}
}

// GOAWAY bounds a shutdown, while a retired route must let its streams finish.
func TestDrainLimitAppliesOnlyToGoAway(t *testing.T) {
	for _, test := range []struct {
		name    string
		stop    func(*Session) error
		limited bool
	}{
		{"GoAway", func(s *Session) error { return s.GoAway(NoError) }, true},
		{"Retire", (*Session).Retire, false},
		{"GoAway after Retire", func(s *Session) error { return errors.Join(s.Retire(), s.GoAway(NoError)) }, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				left, right := net.Pipe()
				s := newSession(wire{conn: left}, systemClock{}, true, nil, nil)
				peer := newSession(wire{conn: right}, systemClock{}, false, nil, nil)
				defer peer.Close()
				defer s.Close()
				out, err := s.OpenStream(t.Context(), "exec", nil, 1)
				if err != nil {
					t.Fatal(err)
				}
				in, err := peer.AcceptStream(t.Context())
				if err != nil {
					t.Fatal(err)
				}
				if err := in.Accept(nil); err != nil {
					t.Fatal(err)
				}
				requireDraining(t, s, false)
				requireDraining(t, peer, false)

				if err := test.stop(s); err != nil {
					t.Fatal(err)
				}
				synctest.Wait()
				requireDraining(t, s, true)
				requireDraining(t, peer, true)
				for _, session := range []*Session{s, peer} {
					if _, err := session.OpenStream(t.Context(), "exec", nil, 1); !protocolErrorCode(err, RefusedStream) {
						t.Fatalf("OpenStream while draining = %v, want REFUSED_STREAM", err)
					}
				}

				time.Sleep(drainTimeout - time.Nanosecond)
				synctest.Wait()
				if err := s.Err(); err != nil {
					t.Fatalf("session ended before the drain limit: %v", err)
				}
				time.Sleep(time.Hour)
				if test.limited {
					if !protocolErrorCode(s.Err(), Timeout) || out.Context().Err() == nil {
						t.Fatalf("session after the drain limit = %v, want TIMEOUT", s.Err())
					}
					return
				}
				if _, err := in.Write([]byte("late")); err != nil {
					t.Fatal(err)
				}
				if err := errors.Join(in.CloseWrite(), out.CloseWrite()); err != nil {
					t.Fatal(err)
				}
				if got, err := io.ReadAll(out); err != nil || string(got) != "late" {
					t.Fatalf("retired stream = %q, %v", got, err)
				}
				<-s.Done()
				if err := s.Err(); err != io.EOF {
					t.Fatalf("retired session ended with %v, want io.EOF", err)
				}
			})
		})
	}
}

// A stalled carrier delays the terminal GOAWAY, but the session is unusable at once.
func TestProtocolErrorStopsOpeningBehindStalledWrite(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		left, right := net.Pipe()
		defer right.Close()
		s := newSession(wire{conn: left}, systemClock{}, true, nil, nil)
		defer s.Close()
		if err := (wire{conn: right}).write(Frame{Type: Fin, StreamID: 1}); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()
		requireDraining(t, s, true)
		if err := s.Err(); err != nil {
			t.Fatalf("session ended with %v before its GOAWAY was written", err)
		}
	})
}

func requireDraining(t *testing.T, s *Session, want bool) {
	t.Helper()
	got := false
	select {
	case <-s.Draining():
		got = true
	default:
	}
	if got != want {
		t.Fatalf("draining = %v, want %v", got, want)
	}
}

// A GOAWAY cutoff rejects only outgoing streams above the last accepted ID.
func TestSessionReceivesGoAwayCutoff(t *testing.T) {
	s, raw := rawPeerSession(t, true)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	accepted, err := s.OpenStream(ctx, "test", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if f, err := raw.read(); err != nil || f.Type != Open || f.StreamID != accepted.ID() {
		t.Fatalf("peer OPEN = %#v, %v; want OPEN for %d", f, err, accepted.ID())
	}
	refused, err := s.OpenStream(ctx, "test", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	if f, err := raw.read(); err != nil || f.Type != Open || f.StreamID != refused.ID() {
		t.Fatalf("peer OPEN = %#v, %v; want OPEN for %d", f, err, refused.ID())
	}
	if err := raw.write(Frame{Type: OpenAck, StreamID: accepted.ID()}); err != nil {
		t.Fatal(err)
	}
	unknownGoAwayCode := Code(0xfedcba98)
	goAway := goAwayFrame(unknownGoAwayCode)
	binary.BigEndian.PutUint32(goAway.Payload, accepted.ID())
	if err := raw.write(goAway); err != nil {
		t.Fatal(err)
	}
	if _, err := refused.WaitOpen(ctx); !protocolErrorCode(err, RefusedStream) {
		t.Fatalf("higher stream WaitOpen = %v, want REFUSED_STREAM", err)
	}
	if _, err := s.OpenStream(ctx, "test", nil, 0); !protocolErrorCode(err, RefusedStream) {
		t.Fatalf("OpenStream after GOAWAY = %v, want REFUSED_STREAM", err)
	}
	if err := raw.write(Frame{Type: Data, StreamID: accepted.ID(), Payload: []byte("still open")}); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len("still open"))
	if _, err := io.ReadFull(accepted, got); err != nil || string(got) != "still open" {
		t.Fatalf("lower stream read = %q, %v", got, err)
	}
	if err := raw.conn.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-s.Done():
		if !protocolErrorCode(s.Err(), unknownGoAwayCode) {
			t.Fatalf("session error = %v, want preserved unknown code %d", s.Err(), unknownGoAwayCode)
		}
	case <-ctx.Done():
		t.Fatal("session did not observe carrier closure")
	}
}

func TestSessionRejectsDataOrFinAfterPeerFin(t *testing.T) {
	for _, frame := range []Frame{
		{Type: Data, StreamID: 1, Payload: []byte("late")},
		{Type: Fin, StreamID: 1},
	} {
		name := "DATA"
		if frame.Type == Fin {
			name = "FIN"
		}
		t.Run(name, func(t *testing.T) {
			s, raw := rawPeerSession(t, false)
			if err := raw.write(openFrame(1)); err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
			defer cancel()
			stream, err := s.AcceptStream(ctx)
			if err != nil {
				t.Fatal(err)
			}
			accepted := make(chan error, 1)
			go func() { accepted <- stream.Accept(nil) }()
			if f, err := raw.read(); err != nil || f.Type != OpenAck || f.StreamID != 1 {
				t.Fatalf("OPEN_ACK = %#v, %v; want ACK for stream 1", f, err)
			}
			if err := <-accepted; err != nil {
				t.Fatal(err)
			}
			if err := raw.write(Frame{Type: Fin, StreamID: 1}); err != nil {
				t.Fatal(err)
			}
			if err := raw.write(frame); err != nil {
				t.Fatal(err)
			}
			if f, err := raw.read(); err != nil || f.Type != GoAway || Code(binary.BigEndian.Uint32(f.Payload[4:8])) != ProtocolError {
				t.Fatalf("GOAWAY after %s following FIN = %#v, %v; want PROTOCOL_ERROR", name, f, err)
			}
		})
	}
}

func TestSessionPreservesUnknownResetCode(t *testing.T) {
	s, raw := rawPeerSession(t, false)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	if err := raw.write(openFrame(1)); err != nil {
		t.Fatal(err)
	}
	stream, err := s.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	accepted := make(chan error, 1)
	go func() { accepted <- stream.Accept(nil) }()
	if _, err := raw.read(); err != nil {
		t.Fatal(err)
	}
	if err := <-accepted; err != nil {
		t.Fatal(err)
	}
	unknownCode := Code(0x87654321)
	if err := raw.write(Frame{Type: Rst, StreamID: 1, Payload: encodeUint32(uint32(unknownCode))}); err != nil {
		t.Fatal(err)
	}
	if _, err := stream.Read(make([]byte, 1)); !protocolErrorCode(err, unknownCode) {
		t.Fatalf("stream error = %v, want preserved unknown code %d", err, unknownCode)
	}
}

func TestSessionRejectsWrongDirectionAndDuplicateOpenAck(t *testing.T) {
	t.Run("wrong direction", func(t *testing.T) {
		_, raw := rawPeerSession(t, false)
		if err := raw.write(openFrame(1)); err != nil {
			t.Fatal(err)
		}
		if err := raw.write(Frame{Type: OpenAck, StreamID: 1}); err != nil {
			t.Fatal(err)
		}
		if f, err := raw.read(); err != nil || f.Type != GoAway || Code(binary.BigEndian.Uint32(f.Payload[4:8])) != ProtocolError {
			t.Fatalf("GOAWAY for wrong-direction OPEN_ACK = %#v, %v; want PROTOCOL_ERROR", f, err)
		}
	})

	t.Run("duplicate", func(t *testing.T) {
		s, raw := rawPeerSession(t, true)
		st, err := s.OpenStream(context.Background(), "test", nil, 0)
		if err != nil {
			t.Fatal(err)
		}
		if f, err := raw.read(); err != nil || f.Type != Open || f.StreamID != st.ID() {
			t.Fatalf("OPEN = %#v, %v; want OPEN for %d", f, err, st.ID())
		}
		for range 2 {
			if err := raw.write(Frame{Type: OpenAck, StreamID: st.ID()}); err != nil {
				t.Fatal(err)
			}
		}
		if f, err := raw.read(); err != nil || f.Type != GoAway || Code(binary.BigEndian.Uint32(f.Payload[4:8])) != ProtocolError {
			t.Fatalf("GOAWAY for duplicate OPEN_ACK = %#v, %v; want PROTOCOL_ERROR", f, err)
		}
	})
}

func TestWebSocketCarrierReadsFragmentedAndCoalescedRecords(t *testing.T) {
	accepted := make(chan *websocket.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			t.Errorf("accept WebSocket: %v", err)
			return
		}
		accepted <- conn
	}))
	defer server.Close()
	client, _, err := websocket.Dial(context.Background(), "ws"+server.URL[len("http"):], nil)
	if err != nil {
		t.Fatal(err)
	}
	defer client.CloseNow()
	serverConn := <-accepted
	defer serverConn.CloseNow()
	carrier := WebSocket(client)
	frame1, err := EncodeFrame(Frame{Type: Ping, Payload: []byte("12345678")})
	if err != nil {
		t.Fatal(err)
	}
	frame2, err := EncodeFrame(Frame{Type: Ping, Flags: 1, Payload: []byte("abcdefgh")})
	if err != nil {
		t.Fatal(err)
	}
	record1, err := packRecord(frame1)
	if err != nil {
		t.Fatal(err)
	}
	record2, err := packRecord(frame2)
	if err != nil {
		t.Fatal(err)
	}
	combined := append(append([]byte(nil), record1...), record2...)
	if err := serverConn.Write(context.Background(), websocket.MessageBinary, combined[:3]); err != nil {
		t.Fatal(err)
	}
	if err := serverConn.Write(context.Background(), websocket.MessageBinary, combined[3:]); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len(combined))
	if _, err := io.ReadFull(carrier, got); err != nil {
		t.Fatal(err)
	}
	if string(got) != string(combined) {
		t.Fatalf("carrier bytes = %x, want %x", got, combined)
	}
	decoded1, err := readRecordBytes(got)
	if err != nil || decoded1.Type != Ping || decoded1.Flags != 0 {
		t.Fatalf("first coalesced frame = %#v, %v", decoded1, err)
	}
	decoded2, err := readRecordBytes(got[len(record1):])
	if err != nil || decoded2.Type != Ping || decoded2.Flags != 1 {
		t.Fatalf("second coalesced frame = %#v, %v", decoded2, err)
	}
	if err := (wire{conn: carrier}).write(decoded1); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	if typ, msg, err := serverConn.Read(ctx); err != nil || typ != websocket.MessageBinary || string(msg) != string(record1) {
		t.Fatalf("outbound message = %d, %x, %v; want one binary record", typ, msg, err)
	}
}

func waitForNoStreams(t *testing.T, ctx context.Context, s *Session) {
	t.Helper()
	s.mu.Lock()
	defer s.mu.Unlock()
	for len(s.streams) != 0 {
		if err := s.wait(ctx); err != nil {
			t.Fatalf("waiting for stream retirement: %v", err)
		}
	}
}

func TestStreamContextCancellationLifecycle(t *testing.T) {
	t.Run("FIN is not full termination", func(t *testing.T) {
		client, server := pairedSessions(t)
		ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
		defer cancel()
		out, err := client.OpenStream(ctx, "ide", nil, 1)
		if err != nil {
			t.Fatal(err)
		}
		in, err := server.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if err := in.Accept(nil); err != nil {
			t.Fatal(err)
		}
		if _, err := out.WaitOpen(ctx); err != nil {
			t.Fatal(err)
		}
		if err := in.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		if _, err := io.ReadAll(out); err != nil {
			t.Fatal(err)
		}
		select {
		case <-out.Context().Done():
			t.Fatal("peer FIN canceled stream context before local FIN")
		default:
		}
		if err := out.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		for _, stream := range []*Stream{out, in} {
			select {
			case <-stream.Context().Done():
			case <-ctx.Done():
				t.Fatal("stream context was not canceled after both FINs")
			}
		}
	})

	t.Run("local reset", func(t *testing.T) {
		client, _ := pairedSessions(t)
		ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
		defer cancel()
		stream, err := client.OpenStream(ctx, "ide", nil, 1)
		if err != nil {
			t.Fatal(err)
		}
		if err := stream.Reset(Cancel); err != nil {
			t.Fatal(err)
		}
		select {
		case <-stream.Context().Done():
		default:
			t.Fatal("local reset did not immediately cancel stream context")
		}
	})

	t.Run("peer reset and session close", func(t *testing.T) {
		client, server := pairedSessions(t)
		ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
		defer cancel()
		out, err := client.OpenStream(ctx, "ide", nil, 1)
		if err != nil {
			t.Fatal(err)
		}
		in, err := server.AcceptStream(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if err := in.Reset(Cancel); err != nil {
			t.Fatal(err)
		}
		select {
		case <-out.Context().Done():
		case <-ctx.Done():
			t.Fatal("peer reset did not cancel stream context")
		}

		out, err = client.OpenStream(ctx, "ide", nil, 1)
		if err != nil {
			t.Fatal(err)
		}
		if err := client.Close(); err != nil {
			t.Fatal(err)
		}
		select {
		case <-out.Context().Done():
		default:
			t.Fatal("session close did not immediately cancel stream context")
		}
	})
}

func pairedSessions(t *testing.T) (*Session, *Session) {
	t.Helper()
	left, right := net.Pipe()
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	type result struct {
		s   *Session
		err error
	}
	ch := make(chan result, 1)
	go func() {
		s, err := Accept(ctx, right, Config{})
		ch <- result{s, err}
	}()
	client, err := Dial(ctx, left, Config{})
	if err != nil {
		t.Fatal(err)
	}
	res := <-ch
	if res.err != nil {
		t.Fatal(res.err)
	}
	t.Cleanup(func() {
		_ = client.Close()
		_ = res.s.Close()
	})
	return client, res.s
}

func rawPeerSession(t *testing.T, initiator bool) (*Session, wire) {
	t.Helper()
	left, right := net.Pipe()
	_ = left.SetDeadline(time.Now().Add(sessionTestTimeout))
	_ = right.SetDeadline(time.Now().Add(sessionTestTimeout))
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	var s *Session
	var err error
	if initiator {
		s, err = Dial(ctx, left, Config{})
	} else {
		s, err = Accept(ctx, left, Config{})
	}
	if err != nil {
		t.Fatal(err)
	}
	raw := wire{conn: right}
	t.Cleanup(func() {
		_ = s.Close()
		_ = right.Close()
	})
	return s, raw
}

func openFrame(id uint32) Frame {
	return Frame{Type: Open, StreamID: id, Payload: []byte{4, 't', 'e', 's', 't'}}
}

func readRecordBytes(b []byte) (Frame, error) {
	if len(b) < 2 {
		return Frame{}, io.ErrUnexpectedEOF
	}
	n := int(binary.BigEndian.Uint16(b[:2]))
	if n > len(b)-2 {
		return Frame{}, io.ErrUnexpectedEOF
	}
	return DecodeFrame(b[2 : 2+n])
}

// Closing a drained nested session must not reset its outer carrier and discard
// the final reply while the remote reader has not yet consumed it.
func TestDrainedSessionPreservesUnreadCarrierRecords(t *testing.T) {
	client, server := pairedSessions(t)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	out, err := client.OpenStream(ctx, "relay", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	in, err := server.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := in.Accept(nil); err != nil {
		t.Fatal(err)
	}
	if _, err := out.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	payload := []byte("final reply record")
	if _, err := out.Write(payload); err != nil {
		t.Fatal(err)
	}
	nested := newSession(wire{conn: out}, systemClock{}, true, nil, nil)
	nested.mu.Lock()
	nested.sentGoAway = true
	nested.finish(io.EOF)
	nested.mu.Unlock()
	data, err := io.ReadAll(in)
	if err != nil {
		t.Fatalf("drained carrier lost final reply: %v", err)
	}
	if string(data) != string(payload) {
		t.Fatalf("reply = %q, want %q", data, payload)
	}
	if err := in.CloseWrite(); err != nil {
		t.Fatal(err)
	}
}

// Close discards records in flight, so a drained session first ends only its output.
func TestDrainedSessionClosesCarrierAfterPeerEnds(t *testing.T) {
	for _, test := range []struct {
		name  string
		ends  bool
		after time.Duration
	}{
		{"peer ends", true, time.Second},
		{"peer never ends", false, drainTimeout},
	} {
		t.Run(test.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				left, right := net.Pipe()
				defer right.Close()
				go func() { _, _ = io.Copy(io.Discard, right) }()
				ended, end := context.WithCancel(t.Context())
				defer end()
				carrier := &halfClosingCarrier{Conn: left, ctx: ended, closed: make(chan struct{})}
				if err := newSession(wire{conn: carrier}, systemClock{}, true, nil, nil).Retire(); err != nil {
					t.Fatal(err)
				}
				start := time.Now()
				if test.ends {
					time.AfterFunc(test.after, end)
				}
				<-carrier.closed
				if elapsed := time.Since(start); elapsed != test.after || !carrier.outputEnded.Load() {
					t.Fatalf("carrier closed after %v, output ended = %v; want %v, true", elapsed, carrier.outputEnded.Load(), test.after)
				}
			})
		})
	}
}

type halfClosingCarrier struct {
	net.Conn
	ctx         context.Context
	outputEnded atomic.Bool
	closed      chan struct{}
}

func (c *halfClosingCarrier) Context() context.Context { return c.ctx }

func (c *halfClosingCarrier) CloseWrite() error {
	c.outputEnded.Store(true)
	return nil
}

func (c *halfClosingCarrier) Close() error {
	close(c.closed)
	return c.Conn.Close()
}

// A peer closes its carrier right after its last records, so a write can fail before they are read.
func TestFailedWriteKeepsReceivedRecords(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		left, right := net.Pipe()
		defer right.Close()
		carrier := &brokenOutput{Conn: left}
		s := newSession(wire{conn: carrier}, systemClock{}, true, nil, nil)
		peer := wire{conn: right}
		stream, err := s.OpenStream(t.Context(), "file", nil, 1)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := peer.read(); err != nil {
			t.Fatal(err)
		}
		if err := peer.write(Frame{Type: OpenAck, StreamID: 1}); err != nil {
			t.Fatal(err)
		}
		if _, err := stream.WaitOpen(t.Context()); err != nil {
			t.Fatal(err)
		}
		carrier.broken.Store(true)
		if err := stream.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()

		for _, frame := range []Frame{
			{Type: Data, StreamID: 1, Priority: 1, Payload: []byte("last record")},
			{Type: Fin, StreamID: 1},
		} {
			if err := peer.write(frame); err != nil {
				t.Fatalf("write %v after the failed write: %v", frame.Type, err)
			}
		}
		if got, err := io.ReadAll(stream); err != nil || string(got) != "last record" {
			t.Fatalf("received data = %q, %v", got, err)
		}
		start := time.Now()
		<-s.Done()
		if elapsed := time.Since(start); elapsed != readerGrace || !errors.Is(s.Err(), errBrokenOutput) {
			t.Fatalf("session ended after %v with %v, want the write error after %v", elapsed, s.Err(), readerGrace)
		}
	})
}

var errBrokenOutput = errors.New("broken output")

type brokenOutput struct {
	net.Conn
	broken atomic.Bool
}

func (c *brokenOutput) Write(p []byte) (int, error) {
	if c.broken.Load() {
		return 0, errBrokenOutput
	}
	return c.Conn.Write(p)
}

// Only the peer's FIN completes a stream, even if the carrier itself ends cleanly.
func TestCutOffStreamDoesNotReadAsComplete(t *testing.T) {
	client, server := net.Pipe()
	s := newSession(wire{conn: client}, systemClock{}, true, nil, nil)
	peer := newSession(wire{conn: server}, systemClock{}, false, nil, nil)
	out, err := s.OpenStream(t.Context(), "file", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	in, err := peer.AcceptStream(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if err := in.Accept(nil); err != nil {
		t.Fatal(err)
	}
	if _, err := in.Write([]byte("partial")); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(out, make([]byte, len("partial"))); err != nil {
		t.Fatal(err)
	}
	if err := peer.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadAll(out); err != io.ErrUnexpectedEOF {
		t.Fatalf("read of a cut-off stream = %v, want %v", err, io.ErrUnexpectedEOF)
	}
	if err := s.Err(); err != io.EOF {
		t.Fatalf("session ended with %v, want io.EOF", err)
	}
}
