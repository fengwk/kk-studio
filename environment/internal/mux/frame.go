package mux

import (
	"encoding/binary"
	"fmt"
	"io"
	"unicode/utf8"
)

const (
	frameVersion    = 1
	frameHeaderSize = 12
	maxRecordSize   = 1<<16 - 1
	maxDataPayload  = 16384
	maxOpenNameSize = 32
	maxReasonSize   = 256
	batchPriority   = 2
	batchCredit     = 0x01
)

// Type identifies a Mux frame.
type Type uint8

const (
	Data Type = iota
	Open
	OpenAck
	Fin
	Rst
	WindowUpdate
	Ping
	GoAway
	Auth
	AuthAck
)

// Code identifies a Mux stream or connection error.
type Code uint32

const (
	NoError Code = iota
	ProtocolError
	InternalError
	FlowControlError
	StreamClosed
	RefusedStream
	Cancel
	Unauthorized
	UnsupportedStreamType
	TooManyStreams
	Timeout
	Unavailable
)

// Error is a protocol error returned by the frame codec.
type Error struct {
	Code   Code
	Reason string
}

// Error returns a readable representation of the protocol error.
func (e *Error) Error() string {
	if e.Reason == "" {
		return fmt.Sprintf("mux error %d", e.Code)
	}
	return fmt.Sprintf("mux error %d: %s", e.Code, e.Reason)
}

// Frame is one Mux frame. Payload is the frame payload, excluding its header.
type Frame struct {
	Type     Type
	Flags    uint8
	Priority uint8
	StreamID uint32
	Payload  []byte
}

func protocolError(reason string) error {
	return &Error{Code: ProtocolError, Reason: reason}
}

func validateFrame(f Frame) error {
	if f.Type > AuthAck {
		return protocolError("unknown frame type")
	}
	if f.Flags != 0 && !(f.Type == Ping && f.Flags == 1) &&
		!(f.Type == WindowUpdate && f.StreamID == 0 && f.Flags == batchCredit) {
		return protocolError("invalid flags")
	}
	if f.Priority > batchPriority || (f.Type != Open && f.Type != Data && f.Priority != 0) {
		return protocolError("invalid priority")
	}
	if len(f.Payload)+frameHeaderSize > maxRecordSize {
		return protocolError("frame exceeds record size limit")
	}
	switch f.Type {
	case Data:
		if f.StreamID == 0 || len(f.Payload) == 0 || len(f.Payload) > maxDataPayload {
			return protocolError("invalid DATA frame")
		}
	case Open:
		if f.StreamID == 0 || len(f.Payload) == 0 {
			return protocolError("invalid OPEN frame")
		}
		n := int(f.Payload[0])
		if n == 0 || n > maxOpenNameSize || len(f.Payload) < n+1 {
			return protocolError("invalid OPEN name length")
		}
		for _, b := range f.Payload[1 : n+1] {
			if !((b >= 'a' && b <= 'z') || (b >= '0' && b <= '9') || b == '-') {
				return protocolError("invalid OPEN name")
			}
		}
	case OpenAck:
		if f.StreamID == 0 {
			return protocolError("OPEN_ACK requires a stream")
		}
	case Fin:
		if f.StreamID == 0 || len(f.Payload) != 0 {
			return protocolError("invalid FIN frame")
		}
	case Rst:
		if f.StreamID == 0 || len(f.Payload) < 4 || !validReason(f.Payload[4:]) {
			return protocolError("invalid RST frame")
		}
	case WindowUpdate:
		if len(f.Payload) != 4 || binary.BigEndian.Uint32(f.Payload) == 0 || binary.BigEndian.Uint32(f.Payload)&0x80000000 != 0 {
			return protocolError("invalid WINDOW_UPDATE frame")
		}
	case Ping:
		if f.StreamID != 0 || len(f.Payload) != 8 {
			return protocolError("invalid PING frame")
		}
	case GoAway:
		if f.StreamID != 0 || len(f.Payload) < 8 || !validReason(f.Payload[8:]) {
			return protocolError("invalid GOAWAY frame")
		}
	case Auth, AuthAck:
		if f.StreamID != 0 {
			return protocolError("AUTH frame requires stream zero")
		}
	}
	return nil
}

func validReason(reason []byte) bool {
	return len(reason) <= maxReasonSize && utf8.Valid(reason)
}

// DecodeFrame decodes and validates one frame body (without its record prefix).
func DecodeFrame(data []byte) (Frame, error) {
	if len(data) < frameHeaderSize {
		return Frame{}, protocolError("frame header is truncated")
	}
	if data[0] != frameVersion {
		return Frame{}, protocolError("unsupported frame version")
	}
	length := binary.BigEndian.Uint32(data[8:12])
	if uint64(length) != uint64(len(data)-frameHeaderSize) {
		return Frame{}, protocolError("frame payload length mismatch")
	}
	f := Frame{
		Type:     Type(data[1]),
		Flags:    data[2],
		Priority: data[3],
		StreamID: binary.BigEndian.Uint32(data[4:8]),
		Payload:  append([]byte(nil), data[frameHeaderSize:]...),
	}
	if err := validateFrame(f); err != nil {
		return Frame{}, err
	}
	return f, nil
}

// EncodeFrame encodes one validated frame body (without its record prefix).
func EncodeFrame(f Frame) ([]byte, error) {
	if err := validateFrame(f); err != nil {
		return nil, err
	}
	out := make([]byte, frameHeaderSize+len(f.Payload))
	out[0] = frameVersion
	out[1] = byte(f.Type)
	out[2] = f.Flags
	out[3] = f.Priority
	binary.BigEndian.PutUint32(out[4:8], f.StreamID)
	binary.BigEndian.PutUint32(out[8:12], uint32(len(f.Payload)))
	copy(out[frameHeaderSize:], f.Payload)
	return out, nil
}

// readRecord reads one big-endian length-prefixed record body.
func readRecord(r io.Reader) ([]byte, error) {
	var prefix [2]byte
	if _, err := io.ReadFull(r, prefix[:]); err != nil {
		return nil, err
	}
	n := int(binary.BigEndian.Uint16(prefix[:]))
	if n == 0 {
		return nil, protocolError("record length must be non-zero")
	}
	body := make([]byte, n)
	if _, err := io.ReadFull(r, body); err != nil {
		return nil, err
	}
	return body, nil
}

// packRecord adds a big-endian u16 length prefix to a record body.
func packRecord(body []byte) ([]byte, error) {
	if len(body) == 0 || len(body) > maxRecordSize {
		return nil, protocolError("record length is outside 1..65535")
	}
	out := make([]byte, len(body)+2)
	binary.BigEndian.PutUint16(out[:2], uint16(len(body)))
	copy(out[2:], body)
	return out, nil
}
