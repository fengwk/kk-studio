package coding

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"hash"
	"log/slog"
	"path/filepath"
	"strings"
	"sync"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

const (
	inlineOutputBytes    = 50 * 1024
	inlineOutputLines    = 2000
	previewHeadBytes     = 4 * 1024
	previewTailBytes     = 8 * 1024
	defaultCaptureBudget = 1 << 30
)

// outputRedactor replaces one exact value before bytes reach an output sink.
// Only a suffix that could start a match is withheld between writes.
type outputRedactor struct {
	secret  []byte
	pending []byte
}

func (r *outputRedactor) write(data []byte, emit func([]byte)) {
	if len(r.secret) == 0 {
		emit(data)
		return
	}
	if len(r.pending) > 0 {
		data = append(r.pending, data...)
		r.pending = nil
	}
	if bytes.Contains(data, r.secret) {
		// The brackets cannot be part of a base64url execution handle.
		data = bytes.ReplaceAll(data, r.secret, []byte("[REDACTED]"))
	}
	for n := min(len(data), len(r.secret)-1); n > 0; n-- {
		if bytes.HasSuffix(data, r.secret[:n]) {
			r.pending = bytes.Clone(data[len(data)-n:])
			data = data[:len(data)-n]
			break
		}
	}
	if len(data) > 0 {
		emit(data)
	}
}

func (r *outputRedactor) flush(emit func([]byte)) {
	if len(r.pending) > 0 {
		emit(r.pending)
		r.pending = nil
	}
}

// outputCapture owns the Studio preview and streams non-inline text into Temp.
type outputCapture struct {
	mu                                                    sync.Mutex
	temp                                                  *temp.Manager
	cwd, callID                                           string
	budget                                                int64
	memory                                                []byte
	file                                                  *temp.Writer
	digest                                                hash.Hash
	captured, total, lineBreaks                           int64
	last                                                  byte
	hasBytes, spilled, truncated, failed, tempUnavailable bool
	head, tail                                            []byte
}

func newOutputCapture(manager *temp.Manager, cwd, callID string) *outputCapture {
	return &outputCapture{temp: manager, cwd: cwd, callID: callID, budget: defaultCaptureBudget}
}

// Write captures output while keeping bounded head and tail previews.
func (s *outputCapture) Write(data []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(data) == 0 {
		return
	}
	s.observe(data)
	if s.truncated || s.failed {
		return
	}
	if !s.spilled {
		if s.total <= inlineOutputBytes && s.totalLines() <= inlineOutputLines {
			s.memory = append(s.memory, data...)
			return
		}
		if !s.spill() || s.truncated {
			return
		}
	}
	s.writeCaptured(data)
}

// observe counts the bytes and line breaks of data and extends the bounded previews.
func (s *outputCapture) observe(data []byte) {
	for _, b := range data {
		if b == '\r' {
			s.lineBreaks++
		} else if b == '\n' && s.last != '\r' {
			s.lineBreaks++
		}
		s.last = b
	}
	s.total += int64(len(data))
	s.hasBytes = true
	s.head = appendBoundedHead(s.head, data, previewHeadBytes)
	s.tail = appendBoundedTail(s.tail, data, previewTailBytes)
}

// spill moves the captured output into a staging file and reports whether capture continues.
func (s *outputCapture) spill() bool {
	s.spilled = true
	if s.temp == nil {
		s.tempUnavailable = true
		s.fail(errors.New("temporary output storage is unavailable"))
		s.memory = nil
		return false
	}
	file, err := s.temp.Reserve(s.cwd, "output.log", 0)
	if err != nil {
		s.fail(err)
		s.memory = nil
		return false
	}
	s.file, s.digest = file, sha256.New()
	s.writeCaptured(s.memory)
	s.memory = nil
	return !s.failed
}

// IsTempUnavailable reports whether spilling failed solely because Temp storage is unconfigured.
func (s *outputCapture) IsTempUnavailable() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.tempUnavailable
}

func (s *outputCapture) totalLines() int64 {
	if !s.hasBytes {
		return 0
	}
	if s.last == '\n' || s.last == '\r' {
		return s.lineBreaks
	}
	return s.lineBreaks + 1
}

// IsCaptureTruncated reports whether capture stopped at the configured byte budget.
func (s *outputCapture) IsCaptureTruncated() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.truncated
}

// CaptureTruncatedTailPreview returns the bounded valid-UTF-8 tail used for a live snapshot.
func (s *outputCapture) CaptureTruncatedTailPreview() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	start := utf8Prefix(s.tail)
	end := alignUTF8(s.tail, len(s.tail))
	return strings.ToValidUTF8(string(s.tail[start:end]), "�")
}

// Finish finalizes the captured output and returns an inline result or bounded preview.
func (s *outputCapture) Finish(failed bool, note string) runtime.CapabilityResult {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.spilled {
		text := strings.ToValidUTF8(string(s.memory), "�")
		if note != "" {
			if text != "" && !strings.HasSuffix(text, "\n") {
				text += "\n"
			}
			text += note
		}
		return runtime.CapabilityResult{CallID: s.callID, Error: failed, Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}}}
	}
	published := s.publish()
	text := s.preview(published)
	if note != "" {
		text += "\n" + note
	}
	textOutput := map[string]any{"totalBytes": s.total, "totalLines": s.totalLines(), "capturedBytes": s.captured, "captureTruncated": s.truncated, "captureFailed": s.failed || published == ""}
	if published != "" {
		textOutput["path"] = published
		textOutput["readHint"] = "read pages the file with offset/limit; grep searches it"
	}
	return runtime.CapabilityResult{CallID: s.callID, Error: failed, Details: mustJSON(map[string]any{"textOutput": textOutput}), Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}}}
}

func (s *outputCapture) publish() string {
	if s.file == nil || s.failed {
		return ""
	}
	receipt, err := s.file.Publish(s.captured, [sha256.Size]byte(s.digest.Sum(nil)))
	if err != nil {
		s.fail(err)
		return ""
	}
	return filepath.Join(s.cwd, receipt.RelativePath)
}

func (s *outputCapture) Close() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.closeWriter()
}

func (s *outputCapture) writeCaptured(data []byte) {
	accepted := int(min(int64(len(data)), s.budget-s.captured))
	if accepted > 0 {
		if err := s.file.Grow(int64(accepted)); err != nil {
			s.fail(err)
			return
		}
		n, err := s.file.Write(data[:accepted])
		if err != nil {
			s.fail(err)
			return
		}
		_, _ = s.digest.Write(data[:n])
		s.captured += int64(n)
	}
	s.truncated = accepted < len(data)
}

func (s *outputCapture) fail(err error) {
	s.failed = true
	slog.Warn("Temporary output could not be captured", "error", err)
	s.closeWriter()
}

func (s *outputCapture) closeWriter() {
	if s.file != nil {
		if err := s.file.Close(); err != nil {
			slog.Warn("Temporary output staging cleanup failed", "error", err)
		}
		s.file = nil
	}
}

// preview renders the bounded head and tail around one omission notice and the storage footer.
func (s *outputCapture) preview(published string) string {
	headEnd := alignUTF8(s.head, len(s.head))
	tailStart := utf8Prefix(s.tail)
	tailEnd := alignUTF8(s.tail, len(s.tail))
	tailAbsolute := s.total - int64(len(s.tail)) + int64(tailStart)
	skip := int64(0)
	if int64(headEnd) > tailAbsolute {
		skip = int64(headEnd) - tailAbsolute
	}
	if skip > int64(tailEnd-tailStart) {
		skip = int64(tailEnd - tailStart)
	}
	if skip >= int64(tailEnd-tailStart) {
		tailStart = 0
		tailEnd = 0
	} else {
		tailStart += int(skip)
	}
	omitted := tailAbsolute + skip - int64(headEnd)
	text := strings.ToValidUTF8(string(s.head[:headEnd]), "�")
	if omitted > 0 {
		text = endWithLineBreak(text)
		text += fmt.Sprintf("[... %d bytes omitted here; the middle of the output is not shown ...]\n", omitted)
	}
	text += strings.ToValidUTF8(string(s.tail[tailStart:tailEnd]), "�")
	if text != "" && !strings.HasSuffix(text, "\n") {
		text += "\n"
	}
	text += "\n"
	if published == "" {
		footer := fmt.Sprintf("[Full output (%d bytes, %d lines) could not be saved to local storage; only this bounded preview is available.", s.total, s.totalLines())
		return text + s.withBudgetStop(footer) + "]"
	}
	footer := fmt.Sprintf("[Full output: %d bytes, %d lines. Saved to: %s\nUse read with offset/limit to page through the file, or grep to search it.]", s.total, s.totalLines(), published)
	return text + s.withBudgetStop(footer)
}

// endWithLineBreak appends a line break unless text is empty or already ends with one.
func endWithLineBreak(text string) string {
	if text != "" && !strings.HasSuffix(text, "\n") {
		return text + "\n"
	}
	return text
}

// withBudgetStop reports the local capture budget when capture stopped at it.
func (s *outputCapture) withBudgetStop(footer string) string {
	if s.truncated {
		footer += fmt.Sprintf(" Capture stopped at the local %d-byte daemon budget; the command itself ran to completion and its exit code is meaningful.", s.budget)
	}
	return footer
}

func appendBoundedHead(head, data []byte, capacity int) []byte {
	if len(head) >= capacity {
		return head
	}
	n := min(capacity-len(head), len(data))
	return append(head, data[:n]...)
}

func appendBoundedTail(tail, data []byte, capacity int) []byte {
	if len(data) >= capacity {
		return append(tail[:0], data[len(data)-capacity:]...)
	}
	excess := len(tail) + len(data) - capacity
	if excess > 0 {
		tail = append(tail[:0], tail[excess:]...)
	}
	return append(tail, data...)
}

func alignUTF8(data []byte, end int) int {
	end = min(end, len(data))
	if end == 0 {
		return 0
	}
	index := end - 1
	continuations := 0
	for index >= 0 && data[index]&0xc0 == 0x80 {
		continuations++
		index--
	}
	if index < 0 {
		return max(0, end-3)
	}
	lead := data[index]
	expected := 1
	switch {
	case lead&0xe0 == 0xc0:
		expected = 2
	case lead&0xf0 == 0xe0:
		expected = 3
	case lead&0xf8 == 0xf0:
		expected = 4
	}
	available := continuations + 1
	if expected > 1 && available < expected {
		return index
	}
	return end
}

func utf8Prefix(data []byte) int {
	index := 0
	for index < len(data) && data[index]&0xc0 == 0x80 {
		index++
	}
	return index
}
