package mux

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

const framesGoldenPath = "../../../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json"

type goldenFrames struct {
	Frames       []goldenFrame  `json:"frames"`
	LargeFrames  []largeFrame   `json:"largeFrames"`
	Invalid      []invalidFrame `json:"invalid"`
	LargeInvalid []largeFrame   `json:"largeInvalid"`
}

type goldenFrame struct {
	Name     string `json:"name"`
	Type     string `json:"type"`
	Flags    uint8  `json:"flags"`
	Priority uint8  `json:"priority"`
	StreamID uint32 `json:"streamId"`
	Payload  string `json:"payloadHex"`
	Record   string `json:"recordHex"`
}

type payloadRepeat struct {
	Byte  string `json:"byteHex"`
	Count int    `json:"count"`
}

type largeFrame struct {
	Name          string        `json:"name"`
	Type          string        `json:"type"`
	Flags         uint8         `json:"flags"`
	Priority      uint8         `json:"priority"`
	StreamID      uint32        `json:"streamId"`
	PayloadRepeat payloadRepeat `json:"payloadRepeat"`
	RecordPrefix  string        `json:"recordPrefixHex"`
	Error         string        `json:"error"`
}

type invalidFrame struct {
	Name   string `json:"name"`
	Record string `json:"recordHex"`
	Error  string `json:"error"`
}

func loadGolden(t *testing.T) goldenFrames {
	t.Helper()
	data, err := os.ReadFile(filepath.Clean(framesGoldenPath))
	if err != nil {
		t.Fatalf("read golden frames: %v", err)
	}
	var golden goldenFrames
	if err := json.Unmarshal(data, &golden); err != nil {
		t.Fatalf("decode golden frames: %v", err)
	}
	return golden
}

func goldenType(name string) Type {
	switch name {
	case "DATA":
		return Data
	case "OPEN":
		return Open
	case "OPEN_ACK":
		return OpenAck
	case "FIN":
		return Fin
	case "RST":
		return Rst
	case "WINDOW_UPDATE":
		return WindowUpdate
	case "PING":
		return Ping
	case "GOAWAY":
		return GoAway
	case "AUTH":
		return Auth
	case "AUTH_ACK":
		return AuthAck
	default:
		return 255
	}
}

func goldenRecord(t *testing.T, value string) ([]byte, []byte) {
	t.Helper()
	record, err := hex.DecodeString(value)
	if err != nil {
		t.Fatalf("decode record hex: %v", err)
	}
	if len(record) < 2 || int(record[0])<<8|int(record[1]) != len(record)-2 {
		t.Fatalf("invalid golden record length prefix: %x", record[:min(len(record), 2)])
	}
	return record, record[2:]
}

func repeatedPayload(t *testing.T, repeat payloadRepeat) []byte {
	t.Helper()
	b, err := hex.DecodeString(repeat.Byte)
	if err != nil || len(b) != 1 {
		t.Fatalf("invalid repeated byte %q", repeat.Byte)
	}
	return bytes.Repeat(b, repeat.Count)
}

func TestFrameGoldenFrames(t *testing.T) {
	golden := loadGolden(t)
	if len(golden.Frames) == 0 {
		t.Fatal("golden fixture has no frames")
	}
	for _, tc := range golden.Frames {
		t.Run(tc.Name, func(t *testing.T) {
			wantPayload, err := hex.DecodeString(tc.Payload)
			if err != nil {
				t.Fatalf("decode payload hex: %v", err)
			}
			record, body := goldenRecord(t, tc.Record)
			want := Frame{Type: goldenType(tc.Type), Flags: tc.Flags, Priority: tc.Priority, StreamID: tc.StreamID, Payload: wantPayload}
			got, err := DecodeFrame(body)
			if err != nil {
				t.Fatalf("DecodeFrame: %v", err)
			}
			if got.Type != want.Type || got.Flags != want.Flags || got.Priority != want.Priority || got.StreamID != want.StreamID || !bytes.Equal(got.Payload, want.Payload) {
				t.Fatalf("DecodeFrame() = %#v, want %#v", got, want)
			}
			encoded, err := EncodeFrame(want)
			if err != nil {
				t.Fatalf("EncodeFrame: %v", err)
			}
			packed, err := packRecord(encoded)
			if err != nil {
				t.Fatalf("packRecord: %v", err)
			}
			if !bytes.Equal(packed, record) {
				t.Fatalf("encoded record = %x, want %x", packed, record)
			}
		})
	}
}

func TestFrameGoldenLargeFrames(t *testing.T) {
	golden := loadGolden(t)
	for _, tc := range golden.LargeFrames {
		t.Run(tc.Name, func(t *testing.T) {
			payload := repeatedPayload(t, tc.PayloadRepeat)
			f := Frame{Type: goldenType(tc.Type), Flags: tc.Flags, Priority: tc.Priority, StreamID: tc.StreamID, Payload: payload}
			encoded, err := EncodeFrame(f)
			if err != nil {
				t.Fatalf("EncodeFrame: %v", err)
			}
			packed, err := packRecord(encoded)
			if err != nil {
				t.Fatalf("packRecord: %v", err)
			}
			prefix, err := hex.DecodeString(tc.RecordPrefix)
			if err != nil {
				t.Fatalf("decode expected prefix: %v", err)
			}
			if len(packed) < len(prefix) || !bytes.Equal(packed[:len(prefix)], prefix) {
				t.Fatalf("encoded record prefix = %x, want %x", packed[:min(len(packed), len(prefix))], prefix)
			}
			decoded, err := DecodeFrame(encoded)
			if err != nil {
				t.Fatalf("DecodeFrame: %v", err)
			}
			if !reflect.DeepEqual(decoded, f) {
				t.Fatal("large frame did not round-trip")
			}
		})
	}
	for _, tc := range golden.LargeInvalid {
		t.Run(tc.Name, func(t *testing.T) {
			payload := repeatedPayload(t, tc.PayloadRepeat)
			f := Frame{Type: Data, Priority: 2, StreamID: 1, Payload: payload}
			if _, err := EncodeFrame(f); !protocolErrorCode(err, ProtocolError) {
				t.Fatalf("EncodeFrame error = %v, want PROTOCOL_ERROR", err)
			}
			prefix, err := hex.DecodeString(tc.RecordPrefix)
			if err != nil {
				t.Fatalf("decode invalid record prefix: %v", err)
			}
			encoded := make([]byte, 2+frameHeaderSize+len(payload))
			copy(encoded, prefix)
			encoded[2] = frameVersion
			encoded[3] = byte(Data)
			encoded[4] = 0
			encoded[5] = 2
			encoded[9] = 1
			encoded[12] = byte(len(payload) >> 8)
			encoded[13] = byte(len(payload))
			copy(encoded[14:], payload)
			body, err := readRecord(bytes.NewReader(encoded))
			if err != nil {
				t.Fatalf("read invalid record: %v", err)
			}
			if _, err := DecodeFrame(body); !protocolErrorCode(err, ProtocolError) {
				t.Fatalf("DecodeFrame error = %v, want PROTOCOL_ERROR", err)
			}
		})
	}
}

func TestFrameGoldenInvalidRecords(t *testing.T) {
	golden := loadGolden(t)
	if len(golden.Invalid) == 0 {
		t.Fatal("golden fixture has no invalid records")
	}
	for _, tc := range golden.Invalid {
		t.Run(tc.Name, func(t *testing.T) {
			_, body := goldenRecord(t, tc.Record)
			_, err := DecodeFrame(body)
			if !protocolErrorCode(err, ProtocolError) {
				t.Fatalf("DecodeFrame error = %v, want %s", err, tc.Error)
			}
		})
	}
}

func TestUnavailableErrorCodeDecodesFromGoAway(t *testing.T) {
	if Unavailable != 11 {
		t.Fatalf("Unavailable = %d, want wire code 11", Unavailable)
	}
	decoded := decodeError([]byte{0, 0, 0, 11, 'r', 'e', 't', 'r', 'y'})
	if decoded.Code != Unavailable || decoded.Reason != "retry" {
		t.Fatalf("decodeError() = %#v, want UNAVAILABLE with retry reason", decoded)
	}
}

func TestRecordReadAndPack(t *testing.T) {
	body := []byte{1, 2, 3}
	packed, err := packRecord(body)
	if err != nil {
		t.Fatalf("packRecord: %v", err)
	}
	got, err := readRecord(bytes.NewReader(packed))
	if err != nil {
		t.Fatalf("readRecord: %v", err)
	}
	if !bytes.Equal(got, body) {
		t.Fatalf("readRecord() = %x, want %x", got, body)
	}
	for _, input := range [][]byte{nil, {}} {
		if _, err := packRecord(input); !protocolErrorCode(err, ProtocolError) {
			t.Errorf("packRecord(%x) error = %v, want PROTOCOL_ERROR", input, err)
		}
	}
	if _, err := readRecord(bytes.NewReader([]byte{0, 0})); !protocolErrorCode(err, ProtocolError) {
		t.Errorf("zero-length record error = %v, want PROTOCOL_ERROR", err)
	}
	if _, err := readRecord(bytes.NewReader([]byte{0, 2, 1})); !errors.Is(err, io.ErrUnexpectedEOF) {
		t.Errorf("truncated record error = %v, want io.ErrUnexpectedEOF", err)
	}
}

func protocolErrorCode(err error, code Code) bool {
	var muxErr *Error
	return errors.As(err, &muxErr) && muxErr.Code == code
}
