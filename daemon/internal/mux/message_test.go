package mux

import (
	"bytes"
	"io"
	"testing"
)

func TestMessageWireAndEOF(t *testing.T) {
	var wire bytes.Buffer
	for _, body := range []string{"abc", "d"} {
		if err := WriteMessage(&wire, []byte(body), 3); err != nil {
			t.Fatal(err)
		}
	}
	if want := "\x00\x00\x00\x03abc\x00\x00\x00\x01d"; wire.String() != want {
		t.Fatalf("wire = %q, want %q", wire.String(), want)
	}
	for _, want := range []string{"abc", "d"} {
		if got, err := ReadMessage(&wire, 3); err != nil || string(got) != want {
			t.Fatalf("ReadMessage = %q, %v; want %q", got, err, want)
		}
	}
	if _, err := ReadMessage(&wire, 3); err != io.EOF {
		t.Fatalf("end of messages: %v, want EOF", err)
	}
}

func TestMessageRejectsInvalidFraming(t *testing.T) {
	for _, input := range []string{"\x00", "\x00\x00\x00\x02", "\x00\x00\x00\x02a"} {
		if body, err := ReadMessage(bytes.NewBufferString(input), 2); body != nil || err != io.ErrUnexpectedEOF {
			t.Fatalf("read truncated %q = %q, %v", input, body, err)
		}
	}
	for _, input := range []string{"\x00\x00\x00\x00x", "\x00\x00\x00\x03x", "\xff\xff\xff\xffx"} {
		r := bytes.NewBufferString(input)
		if body, err := ReadMessage(r, 2); body != nil || !flowTestErrorCode(err, ProtocolError) || r.String() != "x" {
			t.Fatalf("read invalid prefix %q = %q, %v, remaining %q", input, body, err, r.String())
		}
	}
	var w bytes.Buffer
	for _, input := range []string{"", "abc"} {
		if err := WriteMessage(&w, []byte(input), 2); !flowTestErrorCode(err, ProtocolError) || w.Len() != 0 {
			t.Fatalf("write invalid body %q: %v, wrote %d bytes", input, err, w.Len())
		}
	}
	if err := WriteMessage(shortMessageWriter{}, []byte("a"), 2); err != io.ErrShortWrite {
		t.Fatalf("short write: %v, want ErrShortWrite", err)
	}
}

type shortMessageWriter struct{}

func (shortMessageWriter) Write(p []byte) (int, error) { return len(p) - 1, nil }
