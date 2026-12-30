package transport

import (
	"bytes"
	"context"
	"encoding/binary"
	"net"
	"testing"
	"testing/synctest"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
)

// Observe plaintext records below the mux without returning stream credit.
type flowPipe struct {
	net.Conn
	wire bytes.Buffer
}

func (p *flowPipe) Write(data []byte) (int, error) {
	n, err := p.Conn.Write(data)
	p.wire.Write(data[:n])
	return n, err
}

// Only inspect completed writes once both mux endpoints are durably blocked.
func (p *flowPipe) takeData(t *testing.T, stream *mux.Stream) int {
	t.Helper()
	synctest.Wait()
	total := 0
	for p.wire.Len() > 0 {
		var size uint16
		if err := binary.Read(&p.wire, binary.BigEndian, &size); err != nil {
			t.Fatal(err)
		}
		frame, err := mux.DecodeFrame(p.wire.Next(int(size)))
		if err != nil {
			t.Fatal(err)
		}
		if frame.Type == mux.Data && frame.StreamID == stream.ID() {
			total += len(frame.Payload)
		}
	}
	return total
}

func flowPeer(t *testing.T, ctx context.Context, cfg DialConfig) (*ControlConnection, *mux.Session, *mux.Stream, *flowPipe) {
	t.Helper()
	left, right := net.Pipe()
	pipe := &flowPipe{Conn: left}
	daemon, studio := relayTestOuter(t, ctx, pipe, right)
	t.Cleanup(func() { _ = daemon.Close(); _ = studio.Close() })
	out, in := p2pTestControlPair(t, ctx, daemon, studio)
	conn := &ControlConnection{ctx: ctx, session: daemon, control: out, ready: make(chan struct{}), environmentID: productionEnvironmentID}
	host, err := capability.NewHost(cfg.Register(conn))
	if err != nil {
		t.Fatal(err)
	}
	conn.host = host
	go conn.acceptPeerStreams()
	return conn, studio, in, pipe
}
