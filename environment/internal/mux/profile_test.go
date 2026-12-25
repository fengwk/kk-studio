package mux

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/flynn/noise"
)

type profileClock struct {
	mu     sync.Mutex
	now    time.Time
	timers []profileTimer
}

type profileTimer struct {
	at time.Time
	ch chan time.Time
}

func newProfileClock() *profileClock {
	return &profileClock{now: time.Unix(100, 0)}
}

func (c *profileClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *profileClock) NewTimer(at time.Time) (<-chan time.Time, func()) {
	c.mu.Lock()
	defer c.mu.Unlock()
	t := profileTimer{at: at, ch: make(chan time.Time, 1)}
	c.timers = append(c.timers, t)
	if !at.After(c.now) {
		t.ch <- c.now
	}
	return t.ch, func() {}
}

func (c *profileClock) advance(d time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(d)
	now := c.now
	for _, timer := range c.timers {
		if !timer.at.After(now) {
			select {
			case timer.ch <- now:
			default:
			}
		}
	}
	c.mu.Unlock()
}

func (c *profileClock) waitTimer(t *testing.T, d time.Duration) {
	t.Helper()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		c.mu.Lock()
		target := c.now.Add(d)
		found := false
		for _, timer := range c.timers {
			if timer.at.Equal(target) {
				found = true
				break
			}
		}
		c.mu.Unlock()
		if found {
			return
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("clock timer for %s was not installed", d)
}

func (c *profileClock) waitTimerAt(t *testing.T, at time.Time) {
	t.Helper()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		c.mu.Lock()
		found := false
		for _, timer := range c.timers {
			if timer.at.Equal(at) {
				found = true
				break
			}
		}
		c.mu.Unlock()
		if found {
			return
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("clock timer for %s was not installed", at.Sub(time.Unix(100, 0)))
}

func (c *profileClock) waitTimerCount(t *testing.T, count int) {
	t.Helper()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		c.mu.Lock()
		found := len(c.timers) >= count
		c.mu.Unlock()
		if found {
			return
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("clock did not install %d timers", count)
}

func TestProfileKeepaliveUses15And45Seconds(t *testing.T) {
	clock := newProfileClock()
	local, remote := net.Pipe()
	s := newSession(wire{conn: local}, clock, true, nil, nil)
	defer s.Close()
	defer remote.Close()

	clock.waitTimer(t, pingInterval)
	clock.advance(15 * time.Second)
	_ = remote.SetReadDeadline(time.Now().Add(time.Second))
	f, err := readProfileFrame(remote)
	if err != nil {
		t.Fatal(err)
	}
	if f.Type != Ping || f.Flags != 0 {
		t.Fatalf("frame after 15 seconds = %+v, want PING", f)
	}

	waitProfileSend(t, s, clock.Now())
	clock.waitTimerAt(t, time.Unix(100, 0).Add(30*time.Second))
	clock.advance(15 * time.Second)
	// Consume the second idle PING so only a new frame could arrive at 45s.
	_ = remote.SetReadDeadline(time.Now().Add(time.Second))
	f, err = readProfileFrame(remote)
	if err != nil || f.Type != Ping || f.Flags != 0 {
		t.Fatalf("frame after 30 seconds = %+v, %v; want PING", f, err)
	}
	waitProfileSend(t, s, clock.Now())
	clock.waitTimerAt(t, time.Unix(100, 0).Add(idleTimeout))
	clock.advance(15 * time.Second)
	select {
	case <-s.Done():
	case <-time.After(time.Second):
		t.Fatal("session did not close at 45 seconds without received frames")
	}
	var protocolErr *Error
	if !errors.As(s.Err(), &protocolErr) || protocolErr.Code != Timeout {
		t.Fatalf("session error = %v, want TIMEOUT", s.Err())
	}
	expectProfileCarrierClosed(t, remote)
}

func TestProfileKeepaliveResetsAfterFrameActivity(t *testing.T) {
	clock := newProfileClock()
	local, remote := net.Pipe()
	s := newSession(wire{conn: local}, clock, true, nil, nil)
	defer s.Close()
	defer remote.Close()

	clock.waitTimer(t, pingInterval)
	clock.advance(14 * time.Second)
	if err := (wire{conn: remote}).write(Frame{Type: Ping, Payload: []byte("activity")}); err != nil {
		t.Fatal(err)
	}
	_ = remote.SetReadDeadline(time.Now().Add(time.Second))
	f, err := readProfileFrame(remote)
	if err != nil || f.Type != Ping || f.Flags != 1 {
		t.Fatalf("response to activity frame = %+v, %v; want PING response", f, err)
	}

	// net.Pipe's reader can return before the session records write completion.
	waitProfileSend(t, s, clock.Now())
	clock.advance(time.Second)
	deadline := time.Unix(100, 0).Add(29 * time.Second)
	clock.waitTimerAt(t, deadline)
	s.mu.Lock()
	pending := s.pingPending
	s.mu.Unlock()
	if pending {
		t.Fatal("keepalive PING dispatched after only 1 second of inactivity")
	}
	clock.advance(14 * time.Second)
	_ = remote.SetReadDeadline(time.Now().Add(time.Second))
	f, err = readProfileFrame(remote)
	if err != nil || f.Type != Ping || f.Flags != 0 {
		t.Fatalf("frame after 15 seconds of inactivity = %+v, %v; want PING", f, err)
	}
}

func waitProfileSend(t *testing.T, s *Session, at time.Time) {
	t.Helper()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		s.mu.Lock()
		sent := s.lastSend.Equal(at)
		s.mu.Unlock()
		if sent {
			return
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatal("lastSend was not updated after carrier write")
}

func TestProfileQueuedPingIsDroppedAfterRecentFrameActivity(t *testing.T) {
	clock := newProfileClock()
	local, remote := net.Pipe()
	carrier := &profileBlockedWriteConn{Conn: local, writeEntered: make(chan struct{}), releaseWrite: make(chan struct{})}
	s := newSession(wire{conn: carrier}, clock, true, nil, nil)
	defer s.Close()
	defer remote.Close()
	defer func() {
		select {
		case <-carrier.releaseWrite:
		default:
			close(carrier.releaseWrite)
		}
	}()

	if err := (wire{conn: remote}).write(Frame{Type: Ping, Payload: []byte("first!!!")}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-carrier.writeEntered:
	case <-time.After(time.Second):
		t.Fatal("first PING response did not enter carrier write")
	}
	clock.waitTimer(t, pingInterval)
	clock.advance(pingInterval)
	waitProfilePendingPing(t, s, 0)

	inputResult := make(chan error, 1)
	go func() { inputResult <- (wire{conn: remote}).write(Frame{Type: Ping, Payload: []byte("second!!")}) }()
	select {
	case err := <-inputResult:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("recent inbound PING was not read")
	}
	waitProfilePendingPing(t, s, 1)
	close(carrier.releaseWrite)

	_ = remote.SetReadDeadline(time.Now().Add(time.Second))
	for i := 0; i < 2; i++ {
		f, err := readProfileFrame(remote)
		if err != nil || f.Type != Ping || f.Flags != 1 {
			t.Fatalf("outbound frame %d after recent activity = %+v, %v; want PING response, not keepalive PING", i+1, f, err)
		}
	}
}

func TestProfileNoiseHandshakeFailureClosesCarrier(t *testing.T) {
	local, remote := net.Pipe()
	key := profileNoiseKey(t, 0x17)
	result := make(chan error, 1)
	go func() {
		_, err := Accept(context.Background(), local, Config{Noise: &NoiseConfig{StaticKey: key}})
		result <- err
	}()
	writeResult := make(chan error, 1)
	go func() { writeResult <- writeRecord(remote, []byte{1}) }()

	select {
	case err := <-result:
		if err == nil {
			t.Fatal("Accept succeeded with an invalid handshake record")
		}
	case <-time.After(time.Second):
		t.Fatal("invalid handshake did not fail")
	}
	select {
	case <-writeResult:
	case <-time.After(time.Second):
		t.Fatal("handshake record write did not finish")
	}
	expectProfileCarrierClosed(t, remote)
	_ = remote.Close()
}

func TestProfileNoiseDecryptionFailureClosesCarrier(t *testing.T) {
	local, remote := net.Pipe()
	initiatorKey, responderKey := profileNoiseKey(t, 0x27), profileNoiseKey(t, 0x37)
	type handshakeResult struct {
		send, recv *noise.CipherState
		err        error
	}
	responder := make(chan handshakeResult, 1)
	go func() {
		send, recv, _, err := noiseHandshake(local, false, NoiseConfig{StaticKey: responderKey})
		responder <- handshakeResult{send: send, recv: recv, err: err}
	}()
	clientSend, _, _, err := noiseHandshake(remote, true, NoiseConfig{StaticKey: initiatorKey, PeerStatic: responderKey.Public})
	if err != nil {
		t.Fatal(err)
	}
	serverHS := <-responder
	if serverHS.err != nil {
		t.Fatal(serverHS.err)
	}
	s := newSession(wire{conn: local, recv: serverHS.recv}, newProfileClock(), false, nil, nil)
	defer s.Close()
	defer remote.Close()

	plain, err := EncodeFrame(Frame{Type: Ping, Payload: []byte("tampered")})
	if err != nil {
		t.Fatal(err)
	}
	ciphertext, err := clientSend.Encrypt(nil, nil, plain)
	if err != nil {
		t.Fatal(err)
	}
	ciphertext[len(ciphertext)-1] ^= 1
	writeResult := make(chan error, 1)
	go func() { writeResult <- writeRecord(remote, ciphertext) }()
	select {
	case <-s.Done():
	case <-time.After(time.Second):
		t.Fatal("session did not close after Noise decryption failure")
	}
	select {
	case <-writeResult:
	case <-time.After(time.Second):
		t.Fatal("tampered record write did not finish")
	}
	var protocolErr *Error
	if errors.As(s.Err(), &protocolErr) {
		t.Fatalf("Noise decryption failure became protocol error %v", protocolErr)
	}
	expectProfileCarrierClosed(t, remote)
}

func TestProfileNoiseHandshakeAndAuthenticationDeadlines(t *testing.T) {
	t.Run("handshake", func(t *testing.T) {
		clock := newProfileClock()
		local, remote := net.Pipe()
		key := profileNoiseKey(t, 0x19)
		result := make(chan error, 1)
		go func() {
			_, err := Accept(context.Background(), local, Config{Noise: &NoiseConfig{StaticKey: key}, Clock: clock})
			result <- err
		}()
		clock.waitTimer(t, phaseTimeout)
		clock.advance(phaseTimeout)
		select {
		case err := <-result:
			var protocolErr *Error
			if !errors.As(err, &protocolErr) || protocolErr.Code != Timeout {
				t.Fatalf("Accept error = %v, want handshake TIMEOUT", err)
			}
		case <-time.After(time.Second):
			t.Fatal("handshake did not time out")
		}
		expectProfileCarrierClosed(t, remote)
		_ = remote.Close()
	})

	t.Run("authentication", func(t *testing.T) {
		clock := newProfileClock()
		local, remote := net.Pipe()
		initiatorKey, responderKey := profileNoiseKey(t, 0x29), profileNoiseKey(t, 0x39)
		server := make(chan error, 1)
		go func() {
			_, err := Accept(context.Background(), local, Config{
				Noise: &NoiseConfig{StaticKey: responderKey}, Clock: clock,
				Authenticate: func(context.Context, []byte, []byte) ([]byte, error) { return nil, nil },
			})
			server <- err
		}()
		_, _, _, err := noiseHandshake(remote, true, NoiseConfig{StaticKey: initiatorKey, PeerStatic: responderKey.Public})
		if err != nil {
			t.Fatal(err)
		}
		// An authenticated handshake with no AUTH frame must hit the second phase deadline.
		clock.waitTimerCount(t, 2)
		clock.waitTimer(t, phaseTimeout)
		clock.advance(phaseTimeout)
		select {
		case err := <-server:
			var protocolErr *Error
			if !errors.As(err, &protocolErr) || protocolErr.Code != Timeout {
				t.Fatalf("Accept error = %v, want authentication TIMEOUT", err)
			}
		case <-time.After(time.Second):
			t.Fatal("authentication did not time out")
		}
		expectProfileCarrierClosed(t, remote)
	})
}

func TestProfileAuthGateValidatesGoAwayCutoff(t *testing.T) {
	for _, tt := range []struct {
		name     string
		cutoff   uint32
		wantCode Code
	}{
		{name: "zero cutoff is accepted", cutoff: 0, wantCode: Unauthorized},
		{name: "nonzero cutoff is a protocol error", cutoff: 1, wantCode: ProtocolError},
	} {
		t.Run(tt.name, func(t *testing.T) {
			clientConn, serverConn := net.Pipe()
			defer clientConn.Close()
			defer serverConn.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			deadline, _ := ctx.Deadline()
			if err := serverConn.SetDeadline(deadline); err != nil {
				t.Fatal(err)
			}
			clientKey, serverKey := profileNoiseKey(t, 0x31), profileNoiseKey(t, 0x41)
			finished := make(chan error, 1)
			go func() {
				_, err := Dial(ctx, clientConn, Config{
					Noise: &NoiseConfig{StaticKey: clientKey, PeerStatic: serverKey.Public},
				})
				finished <- err
			}()
			send, recv, _, err := noiseHandshake(serverConn, false, NoiseConfig{StaticKey: serverKey})
			if err != nil {
				t.Fatal(err)
			}
			peer := wire{conn: serverConn, send: send, recv: recv}
			if f, err := peer.read(); err != nil || f.Type != Auth {
				t.Fatalf("first frame = %#v, %v; want AUTH", f, err)
			}
			// Before AUTH_ACK no stream ID has been allocated; only cutoff zero is valid.
			goAway := goAwayFrame(Unauthorized)
			binary.BigEndian.PutUint32(goAway.Payload, tt.cutoff)
			if err := peer.write(goAway); err != nil {
				t.Fatal(err)
			}
			response, err := peer.read()
			if tt.wantCode == ProtocolError {
				if err != nil || response.Type != GoAway || binary.BigEndian.Uint32(response.Payload[:4]) != 0 || decodeError(response.Payload[4:]).Code != ProtocolError {
					t.Fatalf("response = %#v, %v; want GOAWAY(PROTOCOL_ERROR) before close", response, err)
				}
				_, err = peer.read()
			}
			if !errors.Is(err, io.EOF) {
				t.Fatalf("carrier after GOAWAY = %v, want EOF", err)
			}
			select {
			case err := <-finished:
				var muxErr *Error
				if !errors.As(err, &muxErr) || muxErr.Code != tt.wantCode {
					t.Fatalf("Dial error = %v, want mux error %d", err, tt.wantCode)
				}
			case <-ctx.Done():
				t.Fatal("Dial did not finish after GOAWAY")
			}
		})
	}
}

func TestProfileAuthGateRejectsPrematureOpenAndRejectedAuth(t *testing.T) {
	t.Run("OPEN before AUTH", func(t *testing.T) {
		clientConn, serverConn := net.Pipe()
		clientKey, serverKey := profileNoiseKey(t, 0x51), profileNoiseKey(t, 0x61)
		finished := make(chan error, 1)
		go func() {
			_, err := Accept(context.Background(), serverConn, Config{Noise: &NoiseConfig{StaticKey: serverKey}})
			finished <- err
		}()
		clientSend, clientRecv, _, err := noiseHandshake(clientConn, true, NoiseConfig{StaticKey: clientKey, PeerStatic: serverKey.Public})
		if err != nil {
			t.Fatal(err)
		}
		if err := (wire{conn: clientConn, send: clientSend}).write(Frame{Type: Open, StreamID: 1, Payload: []byte{1, 'x'}}); err != nil {
			t.Fatal(err)
		}
		f, err := (wire{conn: clientConn, recv: clientRecv}).read()
		if err != nil || f.Type != GoAway || decodeError(f.Payload[4:]).Code != ProtocolError {
			t.Fatalf("response to premature OPEN = %#v, %v; want GOAWAY(PROTOCOL_ERROR)", f, err)
		}
		select {
		case err := <-finished:
			var protocolErr *Error
			if !errors.As(err, &protocolErr) || protocolErr.Code != ProtocolError {
				t.Fatalf("Accept error = %v, want PROTOCOL_ERROR", err)
			}
		case <-time.After(time.Second):
			t.Fatal("premature OPEN was not rejected")
		}
	})

	t.Run("authentication rejected", func(t *testing.T) {
		clientConn, serverConn := net.Pipe()
		clientKey, serverKey := profileNoiseKey(t, 0x71), profileNoiseKey(t, 0x81)
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		result := make(chan error, 1)
		go func() {
			_, err := Accept(ctx, serverConn, Config{
				Noise:        &NoiseConfig{StaticKey: serverKey},
				Authenticate: func(context.Context, []byte, []byte) ([]byte, error) { return nil, errors.New("denied") },
			})
			result <- err
		}()
		_, err := Dial(ctx, clientConn, Config{
			Noise:       &NoiseConfig{StaticKey: clientKey, PeerStatic: serverKey.Public},
			AuthPayload: []byte("ticket"),
		})
		var remoteErr *Error
		if !errors.As(err, &remoteErr) || remoteErr.Code != Unauthorized {
			t.Fatalf("Dial error = %v, want remote UNAUTHORIZED", err)
		}
		select {
		case serverErr := <-result:
			var protocolErr *Error
			if !errors.As(serverErr, &protocolErr) || protocolErr.Code != Unauthorized {
				t.Fatalf("Accept error = %v, want UNAUTHORIZED", serverErr)
			}
		case <-ctx.Done():
			t.Fatal("responder did not report authentication rejection")
		}
	})
}

func TestProfileNoiseInnerConnectionOnRelayStreamExceedsWindow(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	leftCarrier, rightCarrier := net.Pipe()
	leftOuter, err := Dial(ctx, leftCarrier, Config{})
	if err != nil {
		t.Fatal(err)
	}
	rightOuter, err := Accept(ctx, rightCarrier, Config{})
	if err != nil {
		leftOuter.Close()
		t.Fatal(err)
	}
	defer leftOuter.Close()
	defer rightOuter.Close()

	leftRelay, err := leftOuter.OpenStream(ctx, "relay", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	rightRelay, err := rightOuter.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := rightRelay.Accept(nil); err != nil {
		t.Fatal(err)
	}
	if _, err := leftRelay.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}

	leftKey, rightKey := profileNoiseKey(t, 0x91), profileNoiseKey(t, 0xa1)
	innerResults := make(chan error, 1)
	// The receiver keeps its session open until the writer has returned. Closing it first resets
	// the relay stream and can fail a Write whose last frame was delivered but not yet recorded.
	release := make(chan struct{})
	defer close(release)
	go func() {
		s, err := Accept(ctx, rightRelay, Config{
			Noise: &NoiseConfig{StaticKey: rightKey},
			Authenticate: func(_ context.Context, peer, payload []byte) ([]byte, error) {
				if !bytes.Equal(peer, leftKey.Public) || string(payload) != "relay-auth" {
					return nil, errors.New("unexpected inner AUTH")
				}
				return []byte("ack"), nil
			},
		})
		if err != nil {
			innerResults <- err
			return
		}
		defer s.Close()
		st, err := s.AcceptStream(ctx)
		if err == nil {
			err = st.Accept(nil)
		}
		if err == nil {
			got := make([]byte, 320*1024)
			_, err = io.ReadFull(st, got)
			if err == nil && !bytes.Equal(got, profilePayload(len(got))) {
				err = errors.New("inner relay payload mismatch")
			}
		}
		innerResults <- err
		<-release
	}()
	leftInner, err := Dial(ctx, leftRelay, Config{
		Noise: &NoiseConfig{StaticKey: leftKey, PeerStatic: rightKey.Public}, AuthPayload: []byte("relay-auth"),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer leftInner.Close()
	ack := leftInner.AuthAck()
	if !bytes.Equal(ack, []byte("ack")) {
		t.Fatalf("inner AUTH_ACK = %q, want ack", ack)
	}
	st, err := leftInner.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	want := profilePayload(320 * 1024)
	writeResult := make(chan error, 1)
	go func() {
		_, err := st.Write(want)
		writeResult <- err
	}()
	select {
	case err := <-writeResult:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("inner DATA stalled beyond its stream window")
	}
	select {
	case err := <-innerResults:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("inner Noise receiver did not consume relayed payload")
	}
}

func profileNoiseKey(t *testing.T, seed byte) noise.DHKey {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(bytes.NewReader(bytes.Repeat([]byte{seed}, 32)))
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func readProfileFrame(r io.Reader) (Frame, error) {
	body, err := readRecord(r)
	if err != nil {
		return Frame{}, err
	}
	return DecodeFrame(body)
}

type profileBlockedWriteConn struct {
	net.Conn
	writeEntered chan struct{}
	releaseWrite chan struct{}
	writeOnce    sync.Once
}

func (c *profileBlockedWriteConn) Write(p []byte) (int, error) {
	c.writeOnce.Do(func() {
		close(c.writeEntered)
		<-c.releaseWrite
	})
	return c.Conn.Write(p)
}

func waitProfilePendingPing(t *testing.T, s *Session, flags uint8) {
	t.Helper()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		s.mu.Lock()
		found := false
		for item := s.controls.Front(); item != nil; item = item.Next() {
			f := item.Value.(*control)
			if f.Type == Ping && f.Flags == flags {
				found = true
				break
			}
		}
		s.mu.Unlock()
		if found {
			return
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("queued PING with flags %d was not found", flags)
}

func expectProfileCarrierClosed(t *testing.T, conn net.Conn) {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(time.Second))
	var b [1]byte
	n, err := conn.Read(b[:])
	if n != 0 || err != io.EOF {
		t.Fatalf("carrier read after failure = (%d, %v), want direct EOF without GOAWAY", n, err)
	}
}

func profilePayload(n int) []byte {
	p := make([]byte, n)
	for i := range p {
		p[i] = byte(i*31 + 7)
	}
	return p
}
