// Package mux implements the kk-studio Mux wire protocol over reliable byte streams.
package mux

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"time"

	"github.com/coder/websocket"
	"github.com/flynn/noise"
)

const phaseTimeout = 10 * time.Second

// Clock supplies time and cancellable timers for protocol deadlines.
// If omitted, the session uses the system clock.
type Clock interface {
	Now() time.Time
	NewTimer(deadline time.Time) (<-chan time.Time, func())
}

type systemClock struct{}

func (systemClock) Now() time.Time { return time.Now() }
func (systemClock) NewTimer(deadline time.Time) (<-chan time.Time, func()) {
	t := time.NewTimer(time.Until(deadline))
	return t.C, func() { t.Stop() }
}

// Config selects the plaintext (nil Noise) or Noise profile. AuthPayload is sent
// by Dial. Authenticate is required by Accept in Noise mode; it receives the
// authenticated Noise public key and opaque AUTH payload and returns the opaque
// AUTH_ACK payload. It must honor cancellation and must not retain the slices
// unless it copies them. Authentication errors are not sent to the peer.
type Config struct {
	Noise        *NoiseConfig
	AuthPayload  []byte
	Authenticate func(ctx context.Context, peerStatic, payload []byte) ([]byte, error)
	Clock        Clock
	// MaxRecordSize is the outbound carrier limit including the two-byte prefix.
	// Zero uses the full Mux record limit.
	MaxRecordSize int
}

// Dial starts a session as initiator and waits for setup, including AUTH_ACK.
// The context bounds setup only. The session owns conn on both success and
// failure. The carrier must support concurrent read, write and close; Close
// must unblock any pending I/O (as with net.Conn and Stream).
func Dial(ctx context.Context, conn io.ReadWriteCloser, cfg Config) (*Session, error) {
	return connect(ctx, conn, cfg, true)
}

// Accept starts a session as responder and waits for setup and authentication.
// Ownership and cancellation are the same as for Dial.
func Accept(ctx context.Context, conn io.ReadWriteCloser, cfg Config) (*Session, error) {
	return connect(ctx, conn, cfg, false)
}

// WebSocket adapts a WebSocket to a Mux carrier. Each Write is one binary
// message; Read streams bytes across message boundaries without buffering whole
// messages. Mux owns the WebSocket after it has been handed to Dial or Accept.
func WebSocket(conn *websocket.Conn) io.ReadWriteCloser {
	// A carrier message may contain any number of records. Record readers,
	// not WebSocket message sizes, bound the memory used by Mux.
	conn.SetReadLimit(-1)
	return &webSocketCarrier{conn: conn}
}

type webSocketCarrier struct {
	conn   *websocket.Conn
	reader io.Reader
}

func (w *webSocketCarrier) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	for {
		if w.reader == nil {
			typ, r, err := w.conn.Reader(context.Background())
			if err != nil {
				if websocket.CloseStatus(err) == websocket.StatusNormalClosure {
					return 0, io.EOF
				}
				return 0, err
			}
			if typ != websocket.MessageBinary {
				return 0, protocolError("Mux WebSocket requires binary messages")
			}
			w.reader = r
		}
		n, err := w.reader.Read(p)
		if err == io.EOF {
			w.reader = nil
			if n == 0 {
				continue
			}
			err = nil
		}
		return n, err
	}
}

func (w *webSocketCarrier) Write(p []byte) (int, error) {
	if err := w.conn.Write(context.Background(), websocket.MessageBinary, p); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (w *webSocketCarrier) Close() error { return w.conn.CloseNow() }

// halfCloser is a carrier that can end its output while the peer still reads it.
type halfCloser interface {
	CloseWrite() error
	// Context is canceled once both directions have ended.
	Context() context.Context
}

type wire struct {
	conn          io.ReadWriteCloser
	send, recv    *noise.CipherState
	maxRecordSize int
}

func (w wire) read() (Frame, error) {
	body, err := readRecord(w.conn)
	if err != nil {
		return Frame{}, err
	}
	if w.recv != nil {
		body, err = w.recv.Decrypt(nil, nil, body)
		if err != nil {
			// An unauthenticated record is not a Mux protocol error frame.
			return Frame{}, errors.New("mux: Noise transport decryption failed")
		}
	}
	return DecodeFrame(body)
}

func (w wire) maxFramePayload() int {
	limit := maxRecordSize + 2
	if w.maxRecordSize != 0 {
		limit = min(limit, w.maxRecordSize)
	}
	limit -= 2 + frameHeaderSize
	if w.send != nil {
		limit -= 16
	}
	return limit
}

func (w wire) check(f Frame) error {
	if len(f.Payload) > w.maxFramePayload() {
		return protocolError("frame exceeds carrier record limit")
	}
	return validateFrame(f)
}

func (w wire) write(f Frame) error {
	if err := w.check(f); err != nil {
		return err
	}
	body, err := EncodeFrame(f)
	if err != nil {
		return err
	}
	if w.send != nil {
		body, err = w.send.Encrypt(nil, nil, body)
		if err != nil {
			return err
		}
	}
	return writeRecord(w.conn, body)
}

func connect(ctx context.Context, conn io.ReadWriteCloser, cfg Config, initiator bool) (*Session, error) {
	w := wire{conn: conn, maxRecordSize: cfg.MaxRecordSize}
	if cfg.MaxRecordSize != 0 && (cfg.MaxRecordSize <= 2+frameHeaderSize || cfg.Noise != nil && cfg.MaxRecordSize < 98) {
		_ = conn.Close()
		return nil, errors.New("mux: carrier record limit is too small")
	}
	clock := cfg.Clock
	if clock == nil {
		clock = systemClock{}
	}
	if err := ctx.Err(); err != nil {
		_ = conn.Close()
		return nil, err
	}
	var peer, ack []byte
	if cfg.Noise != nil {
		err := runPhase(ctx, clock, conn, "Noise handshake", func(context.Context) (err error) {
			w.send, w.recv, peer, err = noiseHandshake(conn, initiator, *cfg.Noise)
			return err
		})
		if err != nil {
			return nil, err
		}
		err = runPhase(ctx, clock, conn, "authentication", func(phaseCtx context.Context) (err error) {
			ack, err = authenticate(phaseCtx, w, cfg, initiator, peer)
			return err
		})
		if err != nil {
			return nil, err
		}
	}
	return newSession(w, clock, initiator, peer, ack), nil
}

func runPhase(ctx context.Context, clock Clock, conn io.Closer, name string, run func(context.Context) error) error {
	phaseCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	timer, stop := clock.NewTimer(clock.Now().Add(phaseTimeout))
	defer stop()
	result := make(chan error, 1)
	go func() { result <- run(phaseCtx) }()
	var err error
	finished := false
	select {
	case <-timer:
		err = &Error{Timeout, name + " timeout"}
	case <-ctx.Done():
		err = ctx.Err()
	case err = <-result:
		finished = true
		if err == nil {
			err = ctx.Err()
		}
	}
	if err != nil {
		cancel()
		_ = conn.Close()
		// The carrier contract and authentication callback cancellation ensure
		// the setup goroutine releases the carrier before returning to the caller.
		if !finished {
			<-result
		}
	}
	return err
}

func authenticate(ctx context.Context, w wire, cfg Config, initiator bool, peer []byte) ([]byte, error) {
	expected := Auth
	if initiator {
		expected = AuthAck
		if err := w.write(Frame{Type: Auth, Payload: cfg.AuthPayload}); err != nil {
			return nil, err
		}
	}
	f, err := w.read()
	if err == nil && f.Type == GoAway {
		if binary.BigEndian.Uint32(f.Payload[:4]) == 0 {
			return nil, decodeError(f.Payload[4:])
		}
		err = protocolError("invalid GOAWAY stream ID")
	}
	if err == nil && f.Type != expected {
		err = protocolError("unexpected frame before AUTH_ACK")
	}
	if err != nil {
		var problem *Error
		if errors.As(err, &problem) {
			_ = w.write(goAwayFrame(0, problem.Code))
		}
		return nil, err
	}
	if initiator {
		return f.Payload, nil
	}
	var ack []byte
	if cfg.Authenticate == nil {
		err = errors.New("missing authentication callback")
	} else {
		ack, err = cfg.Authenticate(ctx, append([]byte(nil), peer...), f.Payload)
	}
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	if err != nil {
		_ = w.write(goAwayFrame(0, Unauthorized))
		return nil, &Error{Unauthorized, "authentication rejected"}
	}
	return nil, w.write(Frame{Type: AuthAck, Payload: ack})
}
