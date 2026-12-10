package mux

import (
	"encoding/binary"
	"io"
)

// ReadMessage reads one body with a 4-byte unsigned big-endian length in
// 1..max. It returns io.EOF only before the first byte of a new message.
func ReadMessage(r io.Reader, max int) ([]byte, error) {
	var prefix [4]byte
	if _, err := io.ReadFull(r, prefix[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(prefix[:])
	if n == 0 || max < 1 || uint64(n) > uint64(max) {
		return nil, protocolError("message length is outside 1..max")
	}
	body := make([]byte, int(n))
	if _, err := io.ReadFull(r, body); err != nil {
		if err == io.EOF {
			err = io.ErrUnexpectedEOF
		}
		return nil, err
	}
	return body, nil
}

// WriteMessage writes one body with a 4-byte unsigned big-endian length in
// 1..max. Callers must serialize writes to a shared writer.
func WriteMessage(w io.Writer, message []byte, max int) error {
	n := len(message)
	if n == 0 || n > max || uint64(n) > uint64(^uint32(0)) {
		return protocolError("message length is outside 1..max or does not fit uint32")
	}
	var prefix [4]byte
	binary.BigEndian.PutUint32(prefix[:], uint32(n))
	for _, p := range [][]byte{prefix[:], message} {
		written, err := w.Write(p)
		if err != nil {
			return err
		}
		if written != len(p) {
			return io.ErrShortWrite
		}
	}
	return nil
}
