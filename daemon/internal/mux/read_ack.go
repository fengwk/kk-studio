package mux

import (
	"context"
	"io"
)

// WaitPeerRead waits for stream credit to return for all data written so far.
// Unlike connection credit, stream credit is returned only by the peer's reader.
// Callers must serialize this operation with their writes.
func (st *Stream) WaitPeerRead(ctx context.Context) error {
	s := st.s
	s.mu.Lock()
	defer s.mu.Unlock()
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := st.writable(); err != nil {
			return err
		}
		if st.peerFin {
			return io.ErrClosedPipe
		}
		if st.send == initialStreamWindow {
			return nil
		}
		if err := s.wait(ctx); err != nil {
			return err
		}
	}
}
