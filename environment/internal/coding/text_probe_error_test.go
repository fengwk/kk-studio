package coding

import (
	"errors"
	"io"
	"strings"
	"testing"
)

type windowProbeFailure struct{ err error }

func (f *windowProbeFailure) Read([]byte) (int, error) {
	err := f.err
	f.err = io.EOF
	return 0, err
}

func TestReadWindowPreservesOneShotProbeFailure(t *testing.T) {
	failure := errors.New("source interrupted")
	read := func(text string) (TextWindow, error) {
		source := io.MultiReader(strings.NewReader(text), &windowProbeFailure{failure})
		return ReadTextWindowReader(source, WindowOptions{Offset: 1, ColumnOffset: 1, Limit: 2})
	}
	window, err := read("first\n")
	if !errors.Is(err, failure) || window.Truncated || window.NextLine != 0 || window.NextColumn != 0 {
		t.Errorf("window=%+v err=%v", window, err)
	}
	// The probe saw the error, but this window stops before reaching it.
	window, err = read("first\nsecond\nthird")
	if err != nil || !window.Truncated || window.NextLine != 3 || window.NextColumn != 1 || window.Body != "1|first\n2|second" {
		t.Errorf("early stop window=%+v err=%v", window, err)
	}
}
