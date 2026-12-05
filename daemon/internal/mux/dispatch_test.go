package mux

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"sync"
	"testing"
	"time"
)

// Hold the first OPEN in carrier I/O so a second OPEN can be canceled in queue.
func TestOpenCanceledBeforeDispatchDoesNotConsumeID(t *testing.T) {
	s, raw, entered := observedRawPeerSession(t, true)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	openAndCheck := func(want uint32) {
		t.Helper()
		if st, err := s.OpenStream(ctx, "test", nil, 0); err != nil || st.ID() != want {
			t.Fatalf("OpenStream = %v, want ID %d", err, want)
		}
	}
	openAndCheck(1)
	waitForCarrierWrite(t, entered)

	pendingCtx, cancelPending := context.WithCancel(ctx)
	defer cancelPending()
	result := make(chan error, 1)
	go func() {
		_, err := s.OpenStream(pendingCtx, "test", nil, 0)
		result <- err
	}()
	waitMuxState(t, s, func() bool { return s.controls.Len() == 1 })
	cancelPending()
	if f, err := raw.read(); err != nil || f.Type != Open || f.StreamID != 1 {
		t.Fatalf("first dispatched frame = %#v, %v; want OPEN 1", f, err)
	}
	if err := awaitDispatchError(t, result); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled OpenStream = %v, want context.Canceled", err)
	}
	openAndCheck(3)
	if f, err := raw.read(); err != nil || f.Type != Open || f.StreamID != 3 {
		t.Fatalf("next dispatched frame = %#v, %v; want OPEN 3", f, err)
	}
}

// A local refusal at capacity must not claim an ID or require a peer response.
func TestLocalStreamLimitReusesSlotWithoutReusingID(t *testing.T) {
	s, raw := rawPeerSession(t, true)
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	openAndRead := func(want uint32) *Stream {
		t.Helper()
		st, err := s.OpenStream(ctx, "test", nil, 0)
		if err != nil || st.ID() != want {
			t.Fatalf("OpenStream = %v, want ID %d", err, want)
		}
		if f, err := raw.read(); err != nil || f.Type != Open || f.StreamID != want {
			t.Fatalf("on the wire = %#v, %v; want OPEN %d", f, err, want)
		}
		return st
	}
	first := openAndRead(1)
	for i := uint32(1); i < maxStreams; i++ {
		openAndRead(2*i + 1)
	}
	if _, err := s.OpenStream(ctx, "test", nil, 0); !protocolErrorCode(err, TooManyStreams) {
		t.Fatalf("129th local OpenStream = %v, want TOO_MANY_STREAMS", err)
	}
	if err := first.Reset(Cancel); err != nil {
		t.Fatal(err)
	}
	if f, err := raw.read(); err != nil || f.Type != Rst || f.StreamID != 1 {
		t.Fatalf("reset frame = %#v, %v; want RST 1", f, err)
	}
	openAndRead(257)
}

func TestGoAwayCutoffUsesSuccessfullyWrittenAcks(t *testing.T) {
	for _, tc := range []struct {
		name   string
		queued bool
	}{
		{"queued ACK excluded", true},
		{"in-flight ACK included after successful write", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, raw, entered := observedRawPeerSession(t, false)
			if tc.queued {
				// Keep the writer occupied with a PING response ahead of the ACK.
				if err := raw.write(Frame{Type: Ping, Payload: make([]byte, 8)}); err != nil {
					t.Fatal(err)
				}
				waitForCarrierWrite(t, entered)
			}
			if err := raw.write(openFrame(1)); err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
			defer cancel()
			st, err := s.AcceptStream(ctx)
			if err != nil {
				t.Fatal(err)
			}
			accepted := make(chan error, 1)
			go func() { accepted <- st.Accept(nil) }()
			if tc.queued {
				waitMuxState(t, s, func() bool { return st.queued != nil })
			} else {
				waitForCarrierWrite(t, entered)
			}
			if err := s.GoAway(NoError); err != nil {
				t.Fatal(err)
			}
			f, err := raw.read()
			wantCutoff := uint32(1)
			if tc.queued {
				wantCutoff = 0
				if err != nil || f.Type != Ping || f.Flags != 1 {
					t.Fatalf("unblocking frame = %#v, %v; want PING response", f, err)
				}
				if err := awaitDispatchError(t, accepted); !protocolErrorCode(err, RefusedStream) {
					t.Fatalf("queued Stream.Accept = %v, want REFUSED_STREAM", err)
				}
			} else {
				if err != nil || f.Type != OpenAck || f.StreamID != 1 {
					t.Fatalf("ACK frame = %#v, %v; want OPEN_ACK 1", f, err)
				}
				if err := awaitDispatchError(t, accepted); err != nil {
					t.Fatal(err)
				}
			}
			if f, err := raw.read(); err != nil || f.Type != GoAway || binary.BigEndian.Uint32(f.Payload) != wantCutoff {
				t.Fatalf("GOAWAY = %#v, %v; want cutoff %d", f, err, wantCutoff)
			}
			if tc.queued {
				if f, err := raw.read(); err != nil || f.Type != Rst || f.StreamID != 1 || decodeError(f.Payload).Code != RefusedStream {
					t.Fatalf("queued ACK stream response = %#v, %v; want RST(REFUSED_STREAM)", f, err)
				}
			}
		})
	}
}

func awaitDispatchError(t *testing.T, result <-chan error) error {
	t.Helper()
	select {
	case err := <-result:
		return err
	case <-time.After(sessionTestTimeout):
		t.Fatal("timed out waiting for operation dispatch")
		return nil
	}
}

func waitMuxState(t *testing.T, s *Session, ready func() bool) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), sessionTestTimeout)
	defer cancel()
	s.mu.Lock()
	defer s.mu.Unlock()
	for !ready() {
		if err := s.wait(ctx); err != nil {
			t.Fatalf("timed out waiting for mux queue state: %v", err)
		}
	}
}

// The observer is installed before the session starts and signals the first
// carrier Write before it blocks on the test peer's read.
type muxWriteObserver struct {
	net.Conn
	entered chan struct{}
	once    sync.Once
}

func observedRawPeerSession(t *testing.T, initiator bool) (*Session, wire, <-chan struct{}) {
	t.Helper()
	local, peer := net.Pipe()
	deadline := time.Now().Add(sessionTestTimeout)
	_ = local.SetDeadline(deadline)
	_ = peer.SetDeadline(deadline)
	observer := &muxWriteObserver{Conn: local, entered: make(chan struct{})}
	s := newSession(wire{conn: observer}, systemClock{}, initiator, nil, nil)
	t.Cleanup(func() {
		_ = s.Close()
		_ = peer.Close()
	})
	return s, wire{conn: peer}, observer.entered
}

func (o *muxWriteObserver) Write(p []byte) (int, error) {
	o.once.Do(func() { close(o.entered) })
	return o.Conn.Write(p)
}

func waitForCarrierWrite(t *testing.T, entered <-chan struct{}) {
	t.Helper()
	select {
	case <-entered:
	case <-time.After(sessionTestTimeout):
		t.Fatal("timed out waiting for carrier Write entry")
	}
}
