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
	read := func(text string, limit int) (TextWindow, error) {
		source := io.MultiReader(strings.NewReader(text), &windowProbeFailure{failure})
		return ReadTextWindowReader(source, WindowOptions{Offset: 1, ColumnOffset: 1, Limit: limit})
	}
	// Both scanning another line and probing for a continuation must surface the same error.
	for _, limit := range []int{1, 2} {
		window, err := read("first\n", limit)
		if !errors.Is(err, failure) || window.Truncated || window.NextLine != 0 || window.NextColumn != 0 {
			t.Errorf("limit=%d window=%+v err=%v", limit, window, err)
		}
	}
	// The probe saw the error, but this window stops before reaching it.
	window, err := read("first\nsecond\nthird", 2)
	if err != nil || !window.Truncated || window.NextLine != 3 || window.NextColumn != 1 || window.Body != "1|first\n2|second" {
		t.Errorf("early stop window=%+v err=%v", window, err)
	}
}
