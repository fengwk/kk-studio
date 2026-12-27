package search

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"regexp"
	"regexp/syntax"
	"strings"
	"sync"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/textcodec"
)

const (
	excerptWindowRunes   = 440
	excerptLeadRunes     = 220
	streamLineChunkBytes = 64 << 10
	// maxRegexLineBytes caps single-line buffering when an arbitrary regex must inspect the whole
	// line (anchors, alternations, etc.). Files containing a longer line are reported in TooLarge.
	maxRegexLineBytes = 4 << 20
	ctxCheckInterval  = 4096
)

var fileBuffers = sync.Pool{New: func() any { buffer := make([]byte, 0, 256*1024); return &buffer }}

var errStreamLineTooLarge = errors.New("line exceeds single-line regex buffer limit")

// readPooledContext opens path once and reuses a pooled whole-file buffer bounded to
// maxMultilineFileBytes+1 bytes so files growing after Stat cannot exhaust memory.
func readPooledContext(ctx context.Context, path string) ([]byte, func(), bool, error) {
	f, _, err := openRegular(path)
	if err != nil {
		return nil, func() {}, false, err
	}
	return readPooledReaderLimit(ctx, f, f.Close, maxMultilineFileBytes+1)
}

func readPooledReader(ctx context.Context, reader io.Reader, closeReader func() error) ([]byte, func(), bool, error) {
	return readPooledReaderLimit(ctx, reader, closeReader, maxMultilineFileBytes+1)
}

func readPooledReaderLimit(ctx context.Context, reader io.Reader, closeReader func() error, maxBytes int64) ([]byte, func(), bool, error) {
	buf := (*fileBuffers.Get().(*[]byte))[:0]
	released := false
	release := func() {
		if !released {
			releaseBuffer(buf)
			released = true
		}
	}
	for {
		if contextErr := ctx.Err(); contextErr != nil {
			closeErr := closeReader()
			if errors.Is(contextErr, context.DeadlineExceeded) {
				return buf, release, true, closeErr
			}
			release()
			return nil, func() {}, false, contextErr
		}
		if maxBytes > 0 && int64(len(buf)) >= maxBytes {
			break
		}
		if len(buf) == cap(buf) {
			next := cap(buf) * 2
			if next < 64*1024 {
				next = 64 * 1024
			}
			if maxBytes > 0 && int64(next) > maxBytes {
				next = int(maxBytes)
			}
			grown := make([]byte, len(buf), next)
			copy(grown, buf)
			buf = grown
		}
		limit := cap(buf)
		if maxBytes > 0 && int64(limit) > maxBytes {
			limit = int(maxBytes)
		}
		n, readErr := reader.Read(buf[len(buf):limit])
		buf = buf[:len(buf)+n]
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			_ = closeReader()
			release()
			return nil, func() {}, false, readErr
		}
		if n == 0 {
			break
		}
	}
	if err := closeReader(); err != nil {
		release()
		return nil, func() {}, false, err
	}
	return buf, release, false, nil
}

func releaseBuffer(buf []byte) {
	if cap(buf) <= 4*1024*1024 {
		fileBuffers.Put(&buf)
	}
}

// singleLineStreamOutcome captures the per-file result of a streaming single-line scan.
type singleLineStreamOutcome struct {
	limitReached bool
	timedOut     bool
	tooLarge     bool
}

// scanSingleLineStream decodes and matches one file incrementally through textcodec.Reader,
// stopping immediately on limit, cancellation, deadline, or an oversized regex line.
func scanSingleLineStream(
	ctx context.Context,
	decoder *textcodec.Reader,
	display string,
	spec patternSpec,
	remaining int,
	emit func(string) error,
) (singleLineStreamOutcome, error) {
	if spec.literal && !(spec.ignoreCase && !ascii(spec.text)) {
		return scanLiteralStream(ctx, decoder, display, spec, remaining, emit)
	}
	return scanRegexLineStream(ctx, decoder, display, spec, remaining, emit)
}

func scanLiteralStream(
	ctx context.Context,
	decoder *textcodec.Reader,
	display string,
	spec patternSpec,
	remaining int,
	emit func(string) error,
) (singleLineStreamOutcome, error) {
	if len(spec.text) == 0 {
		return singleLineStreamOutcome{}, nil
	}
	needle := []byte(spec.text)
	if spec.ignoreCase {
		needle = asciiFoldBytes(needle)
	}
	overlap := len(needle) - 1
	chunkCap := max(streamLineChunkBytes, len(needle)+excerptWindowRunes*utf8.UTFMax+4096)
	lineBuf := (*fileBuffers.Get().(*[]byte))[:0]
	defer func() { releaseBuffer(lineBuf) }()
	var foldedBuf []byte

	var out singleLineStreamOutcome
	lineNum := 1
	emitted := 0
	skipLF := false
	lineMatched := false
	lineDroppedPrefix := false
	searchStart := 0
	runesSinceCheck := 0

	emitLine := func(matchPos int, hasTrailing bool) (bool, error) {
		excerpt := centeredExcerptWindow(lineBuf, matchPos, lineDroppedPrefix, hasTrailing)
		record := fmt.Sprintf("%s:%d:%s", display, lineNum, excerpt)
		if emit != nil {
			if err := emit(record); err != nil {
				return true, err
			}
		}
		emitted++
		if remaining > 0 && emitted >= remaining {
			out.limitReached = true
			return true, nil
		}
		return false, nil
	}

	resetLine := func() {
		lineBuf = lineBuf[:0]
		lineMatched = false
		lineDroppedPrefix = false
		searchStart = 0
		lineNum++
	}

	for {
		runesSinceCheck++
		if runesSinceCheck >= ctxCheckInterval {
			runesSinceCheck = 0
			if ctxErr := ctx.Err(); ctxErr != nil {
				if errors.Is(ctxErr, context.DeadlineExceeded) {
					out.timedOut = true
					break
				}
				return out, ctxErr
			}
		}
		r, _, err := decoder.ReadRune()
		if err != nil {
			if errors.Is(err, io.EOF) {
				break
			}
			return out, err
		}
		if skipLF {
			skipLF = false
			if r == '\n' {
				continue
			}
		}
		if r == '\r' || r == '\n' {
			skipLF = r == '\r'
			if !lineMatched && len(lineBuf) > 0 {
				if matchPos := indexLiteral(lineBuf, searchStart, needle, spec.ignoreCase, &foldedBuf); matchPos >= 0 {
					stop, emitErr := emitLine(matchPos, false)
					if emitErr != nil || stop {
						return out, emitErr
					}
				}
			}
			resetLine()
			continue
		}
		if lineMatched {
			continue
		}
		lineBuf = utf8.AppendRune(lineBuf, r)
		if len(lineBuf) < chunkCap {
			continue
		}
		if matchPos := indexLiteral(lineBuf, searchStart, needle, spec.ignoreCase, &foldedBuf); matchPos >= 0 {
			hasTrailing, hitEOF, hitLineBreak, nextSkipLF, readErr := extendRightContext(ctx, decoder, &lineBuf, matchPos)
			if readErr != nil {
				if errors.Is(readErr, context.DeadlineExceeded) {
					out.timedOut = true
				} else {
					return out, readErr
				}
			}
			stop, emitErr := emitLine(matchPos, hasTrailing)
			if emitErr != nil || stop {
				return out, emitErr
			}
			if out.timedOut || hitEOF {
				return out, nil
			}
			if hitLineBreak {
				skipLF = nextSkipLF
				resetLine()
			} else {
				lineMatched = true
			}
			continue
		}
		lineBuf, searchStart = slideLineWindow(lineBuf, overlap)
		lineDroppedPrefix = true
	}

	if !lineMatched && len(lineBuf) > 0 {
		if matchPos := indexLiteral(lineBuf, searchStart, needle, spec.ignoreCase, &foldedBuf); matchPos >= 0 {
			if _, emitErr := emitLine(matchPos, false); emitErr != nil {
				return out, emitErr
			}
		}
	}
	return out, nil
}

// extendRightContext ensures lineBuf holds enough runes after matchPos to render the exact
// 440-code-point excerpt and reports whether the line continues beyond the excerpt window.
func extendRightContext(ctx context.Context, decoder *textcodec.Reader, lineBuf *[]byte, matchPos int) (hasTrailing, hitEOF, hitLineBreak, skipLF bool, err error) {
	rightRunes := countRunesBounded((*lineBuf)[matchPos:], excerptWindowRunes+1)
	if rightRunes > excerptWindowRunes {
		return true, false, false, false, nil
	}
	for rightRunes <= excerptWindowRunes {
		if ctxErr := ctx.Err(); ctxErr != nil {
			return true, false, false, false, ctxErr
		}
		r, _, readErr := decoder.ReadRune()
		if readErr != nil {
			if errors.Is(readErr, io.EOF) {
				return false, true, false, false, nil
			}
			return false, false, false, false, readErr
		}
		if r == '\r' || r == '\n' {
			return false, false, true, r == '\r', nil
		}
		*lineBuf = utf8.AppendRune(*lineBuf, r)
		rightRunes++
	}
	return true, false, false, false, nil
}

// slideLineWindow retains the suffix needed to match across a chunk boundary plus 440 preceding
// runes so centeredExcerptWindow can still build an exact excerpt near the end of a long line.
func slideLineWindow(lineBuf []byte, overlap int) ([]byte, int) {
	anchor := max(0, len(lineBuf)-overlap)
	for anchor > 0 && !utf8.RuneStart(lineBuf[anchor]) {
		anchor--
	}
	keepStart := anchor
	for count := 0; count < excerptWindowRunes && keepStart > 0; count++ {
		_, size := utf8.DecodeLastRune(lineBuf[:keepStart])
		keepStart -= size
	}
	if keepStart == 0 {
		return lineBuf, anchor
	}
	kept := copy(lineBuf, lineBuf[keepStart:])
	return lineBuf[:kept], anchor - keepStart
}

func scanRegexLineStream(
	ctx context.Context,
	decoder *textcodec.Reader,
	display string,
	spec patternSpec,
	remaining int,
	emit func(string) error,
) (singleLineStreamOutcome, error) {
	lineBuf := (*fileBuffers.Get().(*[]byte))[:0]
	defer func() { releaseBuffer(lineBuf) }()
	var out singleLineStreamOutcome
	lineNum := 1
	emitted := 0
	skipLF := false
	runesSinceCheck := 0

	matchLine := func() (bool, error) {
		if len(spec.required) > 0 && bytes.Index(lineBuf, spec.required) < 0 {
			return false, nil
		}
		loc := spec.re.FindIndex(lineBuf)
		if loc == nil {
			return false, nil
		}
		excerpt := centeredExcerptBytes(lineBuf, loc[0])
		record := fmt.Sprintf("%s:%d:%s", display, lineNum, excerpt)
		if emit != nil {
			if err := emit(record); err != nil {
				return true, err
			}
		}
		emitted++
		if remaining > 0 && emitted >= remaining {
			out.limitReached = true
			return true, nil
		}
		return false, nil
	}

	for {
		runesSinceCheck++
		if runesSinceCheck >= ctxCheckInterval {
			runesSinceCheck = 0
			if ctxErr := ctx.Err(); ctxErr != nil {
				if errors.Is(ctxErr, context.DeadlineExceeded) {
					out.timedOut = true
					break
				}
				return out, ctxErr
			}
		}
		r, _, err := decoder.ReadRune()
		if err != nil {
			if errors.Is(err, io.EOF) {
				break
			}
			return out, err
		}
		if skipLF {
			skipLF = false
			if r == '\n' {
				continue
			}
		}
		if r == '\r' || r == '\n' {
			skipLF = r == '\r'
			stop, matchErr := matchLine()
			if matchErr != nil || stop {
				return out, matchErr
			}
			lineBuf = lineBuf[:0]
			lineNum++
			continue
		}
		if len(lineBuf)+utf8.RuneLen(r) > maxRegexLineBytes {
			out.tooLarge = true
			return out, nil
		}
		lineBuf = utf8.AppendRune(lineBuf, r)
	}

	if len(lineBuf) > 0 {
		if _, matchErr := matchLine(); matchErr != nil {
			return out, matchErr
		}
	}
	return out, nil
}

func indexLiteral(lineBuf []byte, start int, needle []byte, ignoreCase bool, foldedBuf *[]byte) int {
	if start >= len(lineBuf) || len(needle) == 0 {
		return -1
	}
	slice := lineBuf[start:]
	if !ignoreCase {
		idx := bytes.Index(slice, needle)
		if idx < 0 {
			return -1
		}
		return start + idx
	}
	if cap(*foldedBuf) < len(slice) {
		*foldedBuf = make([]byte, len(slice))
	} else {
		*foldedBuf = (*foldedBuf)[:len(slice)]
	}
	folded := *foldedBuf
	for i, b := range slice {
		folded[i] = asciiFold(b)
	}
	idx := bytes.Index(folded, needle)
	if idx < 0 {
		return -1
	}
	return start + idx
}

func asciiFoldBytes(data []byte) []byte {
	out := make([]byte, len(data))
	for i, b := range data {
		out[i] = asciiFold(b)
	}
	return out
}

func asciiFold(b byte) byte {
	if b >= 'A' && b <= 'Z' {
		return b + ('a' - 'A')
	}
	return b
}

func ascii(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] >= 0x80 {
			return false
		}
	}
	return true
}

func requiredLiteralPattern(pattern string) []byte {
	ast, err := syntax.Parse(pattern, syntax.Perl)
	if err != nil {
		return nil
	}
	return requiredLiteral(ast)
}

// crossLinePattern mirrors Grep's compiled flags when deciding whether the pattern can span lines.
func crossLinePattern(pattern string, literal, ignoreCase bool) bool {
	if literal {
		return strings.ContainsAny(pattern, "\r\n")
	}
	body := pattern
	flags := "(?m)"
	if ignoreCase {
		flags = "(?im)"
	}
	ast, err := syntax.Parse(flags+"(?:"+body+")", syntax.Perl)
	return err == nil && hasCrossLineOperator(ast)
}

func hasCrossLineOperator(ast *syntax.Regexp) bool {
	if ast.Op == syntax.OpAnyChar {
		return true
	}
	if ast.Op == syntax.OpLiteral {
		for _, r := range ast.Rune {
			if r == '\n' {
				return true
			}
		}
	}
	for _, sub := range ast.Sub {
		if hasCrossLineOperator(sub) {
			return true
		}
	}
	return false
}

// grepMultilineStream matches a cross-line pattern against one bounded buffer, stopping as soon
// as maxMatches matches are found and streaming each covered line directly to emit.
func grepMultilineStream(ctx context.Context, data []byte, path string, re *regexp.Regexp, maxMatches int, emit func(string) error) (int, bool, error) {
	if len(data) == 0 || maxMatches < 0 {
		return 0, false, nil
	}
	normalized := stripCRLF(data)
	limit := -1
	if maxMatches > 0 {
		limit = maxMatches
	}
	locations := re.FindAllIndex(normalized, limit)
	lines := &lineCollector{data: normalized, path: path, number: 1, lastOutput: -1}
	lines.end = lines.lineEnd(0)
	emittedMatches := 0
	for _, loc := range locations {
		if ctxErr := ctx.Err(); ctxErr != nil {
			if errors.Is(ctxErr, context.DeadlineExceeded) {
				return emittedMatches, true, nil
			}
			return emittedMatches, false, ctxErr
		}
		emittedMatches++
		if loc[0] == loc[1] {
			continue
		}
		start := loc[0]
		end := loc[1] - 1
		for pos := start; pos <= end; {
			if record, ok := lines.formatAt(pos); ok && emit != nil {
				if err := emit(record); err != nil {
					return emittedMatches, false, err
				}
			}
			lineTerminator := lines.lineEnd(pos)
			if lineTerminator > end {
				break
			}
			pos = lineTerminator + 1
		}
	}
	return emittedMatches, false, nil
}

// requiredLiteral returns a guaranteed literal fragment from an RE2 syntax tree.
func requiredLiteral(r *syntax.Regexp) []byte {
	switch r.Op {
	case syntax.OpLiteral:
		if r.Flags&syntax.FoldCase != 0 {
			return nil
		}
		return []byte(string(r.Rune))
	case syntax.OpCapture:
		return requiredLiteral(r.Sub[0])
	case syntax.OpConcat:
		var best []byte
		for _, sub := range r.Sub {
			if b := requiredLiteral(sub); len(b) > len(best) {
				best = b
			}
		}
		return best
	case syntax.OpPlus:
		return requiredLiteral(r.Sub[0])
	case syntax.OpRepeat:
		if r.Min > 0 {
			return requiredLiteral(r.Sub[0])
		}
	case syntax.OpAlternate:
		if len(r.Sub) == 0 {
			return nil
		}
		common := requiredLiteral(r.Sub[0])
		for _, sub := range r.Sub[1:] {
			other := requiredLiteral(sub)
			n := 0
			for n < len(common) && n < len(other) && common[n] == other[n] {
				n++
			}
			common = common[:n]
		}
		return common
	}
	return nil
}

type lineCollector struct {
	data                           []byte
	path                           string
	start, end, number, lastOutput int
	crCursor                       int
	crLoaded                       bool
}

// lineEnd reports where the line that starts at start ends. Like read, CRLF, CR and LF are all
// line breaks, so a lone CR ends a line. The next carriage return is cached because the
// collector only moves forward, which keeps the search to one pass over the scanned text.
func (c *lineCollector) lineEnd(start int) int {
	end := lineEnd(c.data, start)
	if cr := c.nextCarriageReturn(start); cr < end {
		return cr
	}
	return end
}

// nextCarriageReturn reports the first carriage return at or after from, or len(data).
func (c *lineCollector) nextCarriageReturn(from int) int {
	if c.crLoaded && c.crCursor >= from {
		return c.crCursor
	}
	c.crLoaded = true
	c.crCursor = len(c.data)
	if i := bytes.IndexByte(c.data[from:], '\r'); i >= 0 {
		c.crCursor = from + i
	}
	return c.crCursor
}

func (c *lineCollector) bounds(pos int) (int, int, bool) {
	if pos < 0 || pos > len(c.data) || (pos == len(c.data) && len(c.data) > 0 && c.data[len(c.data)-1] == '\n') {
		return c.start, c.end, false
	}
	for pos > c.end && c.end < len(c.data) {
		c.start = c.end + 1
		if c.start < len(c.data) && c.data[c.end] == '\r' && c.data[c.start] == '\n' {
			c.start++
		}
		c.number++
		c.end = c.lineEnd(c.start)
	}
	return c.start, c.end, c.start <= pos && pos <= c.end
}

func (c *lineCollector) formatAt(pos int) (string, bool) {
	start, end, ok := c.bounds(pos)
	if !ok || start == c.lastOutput {
		return "", false
	}
	line := bytes.TrimSuffix(c.data[start:end], []byte{'\r'})
	matchOffset := min(max(0, pos-start), len(line))
	text := centeredExcerptBytes(line, matchOffset)
	c.lastOutput = start
	return fmt.Sprintf("%s:%d:%s", c.path, c.number, text), true
}

func centeredExcerpt(line string, matchStart int) string {
	if len(line) <= excerptWindowRunes {
		return line
	}
	offset := 0
	for runes := 0; runes < matchStart && offset < len(line); runes++ {
		_, size := utf8.DecodeRuneInString(line[offset:])
		offset += size
	}
	return centeredExcerptWindow([]byte(line), offset, false, false)
}

func centeredExcerptBytes(line []byte, matchByteOffset int) string {
	if len(line) <= excerptWindowRunes {
		return string(line)
	}
	return centeredExcerptWindow(line, matchByteOffset, false, false)
}

// centeredExcerptWindow builds a 440-code-point window centered on matchByteOffset directly on
// UTF-8 byte boundaries without converting the full line to []rune.
func centeredExcerptWindow(line []byte, matchByteOffset int, droppedPrefix, hasTrailing bool) string {
	pos := min(max(0, matchByteOffset), len(line))
	for pos > 0 && !utf8.RuneStart(line[pos]) {
		pos--
	}
	left := pos
	leftRunes := 0
	for leftRunes < excerptLeadRunes && left > 0 {
		_, size := utf8.DecodeLastRune(line[:left])
		left -= size
		leftRunes++
	}
	right := pos
	rightRunes := 0
	targetRight := excerptWindowRunes - leftRunes
	for rightRunes < targetRight && right < len(line) {
		_, size := utf8.DecodeRune(line[right:])
		right += size
		rightRunes++
	}
	if right == len(line) && !hasTrailing && leftRunes+rightRunes < excerptWindowRunes && left > 0 {
		extra := excerptWindowRunes - (leftRunes + rightRunes)
		for i := 0; i < extra && left > 0; i++ {
			_, size := utf8.DecodeLastRune(line[:left])
			left -= size
		}
	}
	leftTruncated := droppedPrefix || left > 0
	rightTruncated := hasTrailing || right < len(line)
	if !leftTruncated && !rightTruncated {
		return string(line)
	}
	var out strings.Builder
	const prefix = "... "
	const suffix = " ... (line truncated to 500 chars)"
	need := right - left
	if leftTruncated {
		need += len(prefix)
	}
	if rightTruncated {
		need += len(suffix)
	}
	out.Grow(need)
	if leftTruncated {
		out.WriteString(prefix)
	}
	out.Write(line[left:right])
	if rightTruncated {
		out.WriteString(suffix)
	}
	return out.String()
}

func countRunesBounded(data []byte, limit int) int {
	count := 0
	for i := 0; i < len(data) && count < limit; {
		_, size := utf8.DecodeRune(data[i:])
		i += size
		count++
	}
	return count
}

// lineEnd reports where the line that starts at start ends when only line feeds count.
func lineEnd(data []byte, start int) int {
	if start >= len(data) {
		return len(data)
	}
	if i := bytes.IndexByte(data[start:], '\n'); i >= 0 {
		return start + i
	}
	return len(data)
}

func stripCRLF(data []byte) []byte {
	w := 0
	for r := 0; r < len(data); r++ {
		if data[r] == '\r' && r+1 < len(data) && data[r+1] == '\n' {
			continue
		}
		data[w] = data[r]
		w++
	}
	return data[:w]
}
