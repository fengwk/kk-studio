package protocol

import (
	"encoding/binary"
	"fmt"
	"io"

	"github.com/fengwk/kk-studio/environment/internal/mux"
)

const MaxFrameSize = 16 << 20

// EncodeFrame encodes one non-empty control envelope payload with its wire prefix.
func EncodeFrame(payload []byte) ([]byte, error) {
	if len(payload) < 1 || len(payload) > MaxFrameSize {
		return nil, fmt.Errorf("control message length must be in 1..%d bytes", MaxFrameSize)
	}
	frame := make([]byte, 4+len(payload))
	binary.BigEndian.PutUint32(frame, uint32(len(payload)))
	copy(frame[4:], payload)
	return frame, nil
}

// ReadFrame reads one frame without buffering beyond its declared payload.
func ReadFrame(r io.Reader) ([]byte, error) {
	return mux.ReadMessage(r, MaxFrameSize)
}

// WriteFrame writes a single length-prefixed payload.
func WriteFrame(w io.Writer, payload []byte) error {
	frame, err := EncodeFrame(payload)
	if err != nil {
		return err
	}
	for len(frame) > 0 {
		n, err := w.Write(frame)
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		frame = frame[n:]
	}
	return nil
}
