package transport

import (
	"context"
	"errors"
	"io"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// Invalid exec starts must fail before OPEN reaches the peer.
func TestStartExecValidatesStartBeforeOpeningStream(t *testing.T) {
	const operationID = "123e4567-e89b-12d3-a456-426614174000"
	cases := map[string]*protocol.ExecStart{
		"nil start":   nil,
		"empty argv":  {Workdir: "/work"},
		"empty argv0": {Workdir: "/work", Argv: []string{""}},
		"nul argv":    {Workdir: "/work", Argv: []string{"sh", "a\x00b"}},
	}
	for name, start := range cases {
		t.Run(name, func(t *testing.T) {
			left, right := net.Pipe()
			defer left.Close()
			defer right.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			peer, err := mux.Accept(ctx, right, mux.Config{})
			if err != nil {
				t.Fatal(err)
			}
			defer peer.Close()
			source, err := mux.Dial(ctx, left, mux.Config{})
			if err != nil {
				t.Fatal(err)
			}
			defer source.Close()

			opened := make(chan struct{}, 1)
			go func() {
				if stream, acceptErr := peer.AcceptStream(ctx); acceptErr == nil {
					opened <- struct{}{}
					_ = stream.Reset(mux.Cancel)
				}
			}()

			_, err = StartExec(ctx, source, operationID, start, io.Discard, io.Discard)
			if !errors.Is(err, errExecWire) {
				t.Fatalf("StartExec error = %v, want errExecWire", err)
			}
			select {
			case <-opened:
				t.Fatal("invalid start opened a peer stream")
			default:
			}
		})
	}
}
