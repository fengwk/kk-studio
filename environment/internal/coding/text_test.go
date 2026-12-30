package coding

import (
	"bytes"
	"errors"
	"io"
	"strings"
	"testing"
	"testing/iotest"
	"unicode/utf8"
)

func TestTextUTF16RoundTrip(t *testing.T) {
	for _, tc := range []struct {
		charset string
		bom     []byte
	}{{"UTF-16LE", []byte{0xff, 0xfe}}, {"UTF-16BE", []byte{0xfe, 0xff}}} {
		encoded, err := encodeFixture("hi 🌍\n", tc.charset, len(tc.bom))
		if err != nil {
			t.Fatal(err)
		}
		encoded = append(tc.bom, encoded[len(tc.bom):]...)
		text, decoded, err := decodeFixture(encoded)
		if err != nil || text != "hi 🌍\n" || !decoded.BOM {
			t.Fatalf("%s: %q %#v %v", tc.charset, text, decoded, err)
		}
	}
}

// Only NUL is binary; bytes that are not valid UTF-8 are shown as U+FFFD.
func TestTextRejectsNULAndShowsMalformedUTF8(t *testing.T) {
	if _, _, err := decodeFixture([]byte{'a', 0, 'b'}); err == nil {
		t.Fatal("NUL bytes were accepted")
	}
	text, _, err := decodeFixture([]byte{0xff})
	if err != nil || text != "\uFFFD" {
		t.Fatalf("malformed UTF-8 text=%q err=%v", text, err)
	}
}

func TestReadWindowStopsAtLineLimit(t *testing.T) {
	text := strings.Repeat("line\n", 220) + string([]byte{0xff})
	window, err := readTextWindow(text, WindowOptions{Offset: 1, Limit: 200, ColumnOffset: 1})
	if err != nil || !window.Truncated || window.TruncationReason != "line_limit" || window.EndsWithNewline != nil || !strings.Contains(window.Body, "200|line") {
		t.Fatalf("unexpected bounded window %#v %v", window, err)
	}
}

// A bounded reader proves the first window neither consumes the file nor decodes invalid bytes beyond it.
func TestReadTextWindowReaderStopsAfterFirstWindowAndOnlyReportsEOFMetadataAtEOF(t *testing.T) {
	data := append([]byte("first\n"), 0xff)
	data = append(data, bytes.Repeat([]byte("later line\n"), 100_000)...)
	reader := &countingReader{reader: bytes.NewReader(data)}
	window, err := ReadTextWindowReader(reader, WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil {
		t.Fatal(err)
	}
	if window.Body != "1|first" || !window.Truncated || window.TruncationReason != "line_limit" || window.EndsWithNewline != nil {
		t.Fatalf("window=%#v", window)
	}
	if reader.readBytes >= int64(len(data)) || reader.readBytes > 8192 {
		t.Fatalf("bounded read consumed %d of %d bytes", reader.readBytes, len(data))
	}

	atEOF, err := ReadTextWindowReader(strings.NewReader("one\n"), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil || atEOF.Truncated || atEOF.EndsWithNewline == nil || !*atEOF.EndsWithNewline {
		t.Fatalf("EOF window=%#v err=%v", atEOF, err)
	}
}

type countingReader struct {
	reader    *bytes.Reader
	readBytes int64
}

func (r *countingReader) Read(p []byte) (int, error) {
	n, err := r.reader.Read(p)
	r.readBytes += int64(n)
	return n, err
}

// Window reads must honor UTF-16 BOMs and reject malformed units inside the window.
func TestReadTextWindowReaderHandlesUTF16AndRejectsMalformedUnits(t *testing.T) {
	for _, charset := range []string{"UTF-16LE", "UTF-16BE"} {
		encoded, err := encodeFixture("first\nsecond", charset, 2)
		if err != nil {
			t.Fatal(err)
		}
		window, err := ReadTextWindowReader(bytes.NewReader(encoded), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
		if err != nil || window.Body != "1|first" || !window.Truncated || window.EndsWithNewline != nil {
			t.Fatalf("%s window=%#v err=%v", charset, window, err)
		}
	}
	malformed := []byte{0xff, 0xfe, 0x00, 0xd8}
	window, err := ReadTextWindowReader(bytes.NewReader(malformed), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil || window.Body != "1|\uFFFD" {
		t.Fatalf("malformed UTF-16 window=%#v err=%v", window, err)
	}
}

// The byte budget counts UTF-8 bytes and stops before later invalid bytes.
func TestReadTextWindowReaderStopsAtCodePointBudget(t *testing.T) {
	data := append([]byte(strings.Repeat("🌍", MaxReadBodyBytes/4)), 0xff)
	window, err := ReadTextWindowReader(bytes.NewReader(data), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil {
		t.Fatal(err)
	}
	if !window.Truncated || window.TruncationReason != "byte_limit" || window.EndLine != 1 || window.EndColumn != MaxReadBodyBytes/4 || window.NextLine != 1 || window.NextColumn != MaxReadBodyBytes/4+1 {
		t.Fatalf("window=%#v", window)
	}
	if got := utf8.RuneCountInString(strings.SplitN(window.Body, "|", 2)[1]); got != MaxReadBodyBytes/4 {
		t.Fatalf("captured %d code points", got)
	}
}

// Reader preflight and range validation stay strict; undecodable bytes become U+FFFD.
func TestReadTextWindowReaderValidatesRangesAndReplacesBadBytes(t *testing.T) {
	for _, tc := range []struct {
		name    string
		data    []byte
		options WindowOptions
		wantErr string
	}{
		{"offset", []byte("x"), WindowOptions{Offset: 0, ColumnOffset: 1, Limit: DefaultReadLimit}, "offset must be a positive integer"},
		{"limit", []byte("x"), WindowOptions{Offset: 1, Limit: MaxReadLimit + 1, ColumnOffset: 1}, "limit must be a positive integer no greater than 2000"},
		{"zero limit", []byte("x"), WindowOptions{Offset: 1, Limit: 0, ColumnOffset: 1}, "limit must be a positive integer no greater than 2000"},
		{"zero column", []byte("x"), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 0}, "column_offset must be a positive integer"},
		{"column", []byte("x\n"), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 2}, "column_offset 2 is out of range: line 1 has 1 columns"},
		{"column exact contract", []byte("a\n"), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 5}, "column_offset 5 is out of range: line 1 has 1 columns"},
		{"negative column", []byte("x"), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: -1}, "column_offset must be a positive integer"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, err := ReadTextWindowReader(bytes.NewReader(tc.data), tc.options)
			if err == nil || err.Error() != tc.wantErr {
				t.Fatalf("err=%v want=%q", err, tc.wantErr)
			}
		})
	}

	for _, tc := range []struct {
		name string
		data []byte
	}{
		{"utf8", []byte{0xff}},
		{"utf16 odd", []byte{0xff, 0xfe, 'x'}},
		{"utf16 low surrogate", []byte{0xff, 0xfe, 0x00, 0xdc}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			window, err := ReadTextWindowReader(bytes.NewReader(tc.data), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
			if err != nil || window.Body != "1|\uFFFD" {
				t.Fatalf("window=%#v err=%v", window, err)
			}
		})
	}

	withBOM := append([]byte{0xef, 0xbb, 0xbf}, []byte("x")...)
	window, err := ReadTextWindowReader(bytes.NewReader(withBOM), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil || window.Body != "1|x" || window.EndsWithNewline == nil || *window.EndsWithNewline {
		t.Fatalf("BOM window=%#v err=%v", window, err)
	}
	empty, err := ReadTextWindowReader(strings.NewReader("x\n"), WindowOptions{Offset: 2, Limit: 1, ColumnOffset: 1})
	if err != nil || !empty.Empty || empty.EndsWithNewline == nil || !*empty.EndsWithNewline {
		t.Fatalf("empty window=%#v err=%v", empty, err)
	}
	explicitDefault, err := ReadTextWindowReader(strings.NewReader("x"), WindowOptions{Offset: 1, Limit: DefaultReadLimit, ColumnOffset: 1})
	if err != nil || explicitDefault.Body != "1|x" {
		t.Fatalf("default window=%#v err=%v", explicitDefault, err)
	}
	validUTF16, err := encodeFixture("x", "UTF-16LE", 2)
	if err != nil {
		t.Fatal(err)
	}
	utf16Window, err := ReadTextWindowReader(bytes.NewReader(validUTF16), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil || utf16Window.Body != "1|x" {
		t.Fatalf("UTF-16 EOF window=%#v err=%v", utf16Window, err)
	}
	if _, err := ReadTextWindowReader(errorReader{}, WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1}); err == nil || err.Error() != "read failed" {
		t.Fatalf("expected source read failure, got %v", err)
	}
}

func TestReadTextWindowLookahead(t *testing.T) {
	options := WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1}
	for _, tc := range []struct {
		reason, prefix string
		line, column   int
	}{
		{"line_limit", "first\n", 2, 1},
		{"byte_limit", strings.Repeat("a", MaxReadBodyBytes), 1, MaxReadBodyBytes + 1},
	} {
		t.Run(tc.reason, func(t *testing.T) {
			read := func(tail io.Reader) (TextWindow, error) {
				return ReadTextWindowReader(io.MultiReader(strings.NewReader(tc.prefix), tail), options)
			}
			w, err := read(strings.NewReader(""))
			if err != nil || w.Truncated || w.NextLine != 0 || w.NextColumn != 0 || w.EndsWithNewline == nil {
				t.Fatalf("EOF: next=%d:%d truncated=%v err=%v", w.NextLine, w.NextColumn, w.Truncated, err)
			}
			w, err = read(strings.NewReader("x"))
			if err != nil || !w.Truncated || w.TruncationReason != tc.reason || w.NextLine != tc.line || w.NextColumn != tc.column {
				t.Fatalf("continuation: next=%d:%d reason=%s err=%v", w.NextLine, w.NextColumn, w.TruncationReason, err)
			}
			failure := errors.New("lookahead failed")
			w, err = read(iotest.ErrReader(failure))
			if !errors.Is(err, failure) || w.Truncated || w.NextLine != 0 || w.NextColumn != 0 {
				t.Fatalf("failure: next=%d:%d truncated=%v err=%v", w.NextLine, w.NextColumn, w.Truncated, err)
			}
		})
	}
}

type errorReader struct{}

func (errorReader) Read([]byte) (int, error) { return 0, errors.New("read failed") }

// An additional blank line after a full byte budget is still a truncated window.
func TestReadTextWindowReaderCharacterBudgetTakesPrecedenceAtLineBoundary(t *testing.T) {
	text := strings.Repeat("x", MaxReadBodyBytes) + "\n\n"
	window, err := ReadTextWindowReader(strings.NewReader(text), WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 1})
	if err != nil || !window.Truncated || window.TruncationReason != "byte_limit" || window.NextLine != 2 || window.NextColumn != 1 {
		t.Fatalf("window=%#v err=%v", window, err)
	}
}

func TestReadWindowColumnOffsetUsesOneBasedColumnsAndCRSeparators(t *testing.T) {
	window, err := readTextWindow("abcdef\rnext\r\n", WindowOptions{Offset: 1, Limit: 1, ColumnOffset: 3})
	if err != nil {
		t.Fatal(err)
	}
	if window.Body != "1|cdef" || window.StartColumn != 3 || window.EndColumn != 6 || window.NextLine != 2 || window.NextColumn != 1 || !window.Truncated {
		t.Fatalf("window=%#v", window)
	}
}

func TestReadWindowEmptyRangeForEmptyFile(t *testing.T) {
	window, err := readTextWindow("", WindowOptions{Offset: 1, Limit: 10, ColumnOffset: 1})
	if err != nil || !window.Empty || window.Body != "" || window.EndsWithNewline == nil || *window.EndsWithNewline {
		t.Fatalf("window=%#v err=%v", window, err)
	}
	if formatted := formatTextWindow("empty.txt", window); !strings.Contains(formatted, "range: empty") {
		t.Fatalf("formatted empty window=%q", formatted)
	}
}

func TestMediaSniffIgnoresExtensionAndDetectsMagic(t *testing.T) {
	if got := DetectMediaType([]byte("%PDF-anything")); got != "application/pdf" {
		t.Fatalf("got %q", got)
	}
	if got := DetectMediaType([]byte("hello world")); got != "" {
		t.Fatalf("unexpected media type %q", got)
	}
	if got := DetectImageType([]byte{0xff, 0xd8, 0xff, 0}); got != "image/jpeg" {
		t.Fatalf("got %q", got)
	}
	if bytes.Equal([]byte(DetectImageType(nil)), []byte("image/png")) {
		t.Fatal("empty input recognized as image")
	}
}
