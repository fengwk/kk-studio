package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"sync"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/flynn/noise"
)

const (
	authPayload = "interop-auth"
	authAck     = "interop-ack"
	maxData     = 16 * 1024
)

type stdioCarrier struct{}

func (stdioCarrier) Read(p []byte) (int, error)  { return os.Stdin.Read(p) }
func (stdioCarrier) Write(p []byte) (int, error) { return os.Stdout.Write(p) }
func (stdioCarrier) Close() error                { return os.Stdin.Close() }

type harness struct {
	session *mux.Session
	workers *sync.WaitGroup

	mu          sync.Mutex
	resetStream *mux.Stream
}

func main() {
	if len(os.Args) != 3 {
		fatalf("usage: mux-interop <initiator|responder> <noise|plain>")
	}
	role, profile := os.Args[1], os.Args[2]
	if role != "initiator" && role != "responder" {
		fatalf("invalid role %q", role)
	}
	if profile != "noise" && profile != "plain" {
		fatalf("invalid profile %q", profile)
	}

	config := sessionConfig(role, profile)

	ctx := context.Background()
	var session *mux.Session
	var err error
	if role == "initiator" {
		session, err = mux.Dial(ctx, stdioCarrier{}, config)
	} else {
		session, err = mux.Accept(ctx, stdioCarrier{}, config)
	}
	if err != nil {
		fatalf("mux setup: %v", err)
	}
	if profile == "noise" && role == "initiator" && string(session.AuthAck()) != authAck {
		_ = session.Close()
		fatalf("unexpected AUTH_ACK payload")
	}

	workers := &sync.WaitGroup{}
	h := &harness{session: session, workers: workers}
	h.goRun(h.acceptStreams)
	<-session.Done()
	workers.Wait()
	if err = session.Err(); err != nil && !errors.Is(err, io.EOF) && !errors.Is(err, io.ErrClosedPipe) {
		fatalf("mux session: %v", err)
	}
}

func sessionConfig(role, profile string) mux.Config {
	config := mux.Config{}
	if profile != "noise" {
		return config
	}
	initiator := role == "initiator"
	localSeed, peerSeed := byte(1), byte(2)
	if !initiator {
		localSeed, peerSeed = peerSeed, localSeed
	}
	localKey := staticKey(localSeed)
	noiseConfig := &mux.NoiseConfig{StaticKey: localKey}
	if initiator {
		noiseConfig.PeerStatic = staticKey(peerSeed).Public
		config.AuthPayload = []byte(authPayload)
	} else {
		peerPublic := staticKey(peerSeed).Public
		config.Authenticate = func(_ context.Context, peerStatic, payload []byte) ([]byte, error) {
			if !bytes.Equal(peerStatic, peerPublic) {
				return nil, errors.New("unexpected interop initiator public key")
			}
			if !bytes.Equal(payload, []byte(authPayload)) {
				return nil, errors.New("unexpected interop AUTH payload")
			}
			return []byte(authAck), nil
		}
	}
	config.Noise = noiseConfig
	return config
}

func (h *harness) goRun(run func()) {
	h.workers.Add(1)
	go func() {
		defer h.workers.Done()
		run()
	}()
}

func staticKey(seed byte) noise.DHKey {
	private := bytes.Repeat([]byte{seed}, noise.DH25519.DHLen())
	key, err := noise.DH25519.GenerateKeypair(bytes.NewReader(private))
	if err != nil {
		fatalf("derive Noise static key: %v", err)
	}
	return key
}

func (h *harness) acceptStreams() {
	for {
		stream, err := h.session.AcceptStream(context.Background())
		if err != nil {
			return
		}
		switch stream.Type() {
		case "echo":
			if err = stream.Accept(nil); err != nil {
				return
			}
			h.goRun(func() { echo(stream) })
		case "control":
			if err = stream.Accept(nil); err != nil {
				return
			}
			h.goRun(func() { h.control(stream) })
		case "relay":
			if err = stream.Accept(nil); err != nil {
				return
			}
			h.goRun(func() { h.serveNested(stream) })
		case "reset":
			h.mu.Lock()
			h.resetStream = stream
			h.mu.Unlock()
			if err = stream.Accept(nil); err != nil {
				return
			}
		case "pending":
			// Leave pending streams unacknowledged for the harness peer.
		default:
			_ = stream.Reset(mux.UnsupportedStreamType)
		}
	}
}

func (h *harness) serveNested(carrier *mux.Stream) {
	session, err := mux.Accept(context.Background(), carrier, sessionConfig("responder", "noise"))
	if err != nil {
		logf("nested mux setup: %v", err)
		return
	}
	nested := &harness{session: session, workers: h.workers}
	nested.goRun(nested.acceptStreams)
	<-session.Done()
	if err = session.Err(); err != nil && !errors.Is(err, io.EOF) && !errors.Is(err, io.ErrClosedPipe) {
		// Closing the inner carrier resets its relay stream without closing the outer session.
		var muxErr *mux.Error
		if !errors.As(err, &muxErr) || muxErr.Code != mux.Cancel {
			logf("nested mux session: %v", err)
		}
	}
}

func echo(stream *mux.Stream) {
	buf := make([]byte, maxData)
	for {
		n, err := stream.Read(buf)
		if n > 0 {
			if _, writeErr := stream.Write(buf[:n]); writeErr != nil {
				return
			}
		}
		if err == io.EOF {
			_ = stream.CloseWrite()
			return
		}
		if err != nil {
			return
		}
	}
}

func (h *harness) control(stream *mux.Stream) {
	scanner := bufio.NewScanner(stream)
	for scanner.Scan() {
		line := scanner.Text()
		if !utf8.ValidString(line) {
			logf("ignoring invalid UTF-8 control command")
			continue
		}
		switch line {
		case "open":
			h.goRun(h.openEcho)
		case "reset":
			h.resetAcceptedStream()
		case "goaway":
			if err := h.session.GoAway(mux.NoError); err != nil {
				logf("GOAWAY: %v", err)
			}
		default:
			logf("ignoring unknown control command %q", strings.TrimSpace(line))
		}
	}
	if err := scanner.Err(); err != nil && !errors.Is(err, io.EOF) {
		logf("control stream: %v", err)
	}
	_ = stream.CloseWrite()
}

func (h *harness) openEcho() {
	stream, err := h.session.OpenStream(context.Background(), "echo", nil, 1)
	if err != nil {
		logf("open reverse echo stream: %v", err)
		return
	}
	if _, err = stream.WaitOpen(context.Background()); err != nil {
		logf("wait for reverse echo acceptance: %v", err)
		return
	}
	echo(stream)
}

func (h *harness) resetAcceptedStream() {
	h.mu.Lock()
	stream := h.resetStream
	h.mu.Unlock()
	if stream == nil {
		logf("reset requested before a reset stream was accepted")
		return
	}
	if err := stream.Reset(mux.Cancel); err != nil {
		logf("reset stream: %v", err)
	}
}

func logf(format string, args ...any) {
	_, _ = fmt.Fprintf(os.Stderr, format+"\n", args...)
}

func fatalf(format string, args ...any) {
	logf(format, args...)
	os.Exit(2)
}
