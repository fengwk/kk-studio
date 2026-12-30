package textcodec

import (
	"errors"
	"io"
	"strings"
	"testing"
)

type probeFailure struct{ err error }

func (f *probeFailure) Read([]byte) (int, error) {
	err := f.err
	f.err = io.EOF
	return 0, err
}

func TestReaderPreservesOneShotProbeFailure(t *testing.T) {
	failure := errors.New("source interrupted")
	for _, tc := range []struct{ name, prefix, text string }{
		{"bom-window", "\ufeff", strings.Repeat("a", 7997)},
		{"short-bom", "\ufeff", ""},
		{"short-plain", "", "a"},
		{"plain", "", "first\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			source := io.MultiReader(strings.NewReader(tc.prefix+tc.text), &probeFailure{failure})
			reader, err := NewReader("doc.txt", source)
			if err != nil {
				t.Fatal(err)
			}
			got, err := readRunes(t, reader)
			if got != tc.text || !errors.Is(err, failure) {
				t.Fatalf("length=%d err=%v", len(got), err)
			}
			if _, _, err := reader.ReadRune(); err != io.EOF {
				t.Fatalf("after failure: %v", err)
			}
		})
	}
}
