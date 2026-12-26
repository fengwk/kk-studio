package coding

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	udiff "github.com/aymanbagabas/go-udiff"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/textcodec"
)

const (
	maxReviewBytes = 1 << 20
	maxShownLines  = 10
	maxShownRanges = 3
)

var (
	hunkHeader     = regexp.MustCompile(`^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@`)
	readLinePrefix = regexp.MustCompile(`^\s*\d+\|`)
)

// editEntry is one exact replacement. Every entry is matched against the original file content,
// never against the result of an earlier entry.
type editEntry struct {
	OldString  *string `json:"old_string"`
	NewString  *string `json:"new_string"`
	ReplaceAll bool    `json:"replace_all"`
}

// editArguments is the argument set of fs.edit. The schema model cannot express minItems, so the
// non-empty entry list is enforced at run time.
type editArguments struct {
	Path  string      `json:"path"`
	Edits []editEntry `json:"edits"`
}

// editReplacement is one exact occurrence of an entry, expressed in normalized-text coordinates.
type editReplacement struct {
	entry   int
	start   int
	end     int
	newText string
}

// editSource is the LF view of the decoded file plus the facts needed to write it back unchanged.
type editSource struct {
	text   string
	ending string
	mixed  bool
	// collapsed holds the normalized index of every CRLF collapse; each entry maps a normalized
	// boundary at or after it to one extra byte of the original text.
	collapsed []int
	lines     *lineIndex
}

// editTarget is the locked, reviewed state of one file before any edit is applied.
type editTarget struct {
	path         string
	checked      os.FileInfo
	original     []byte
	hash         string
	decoded      []byte
	existing     textcodec.Encoding
	replacements int
	closeTarget  func()
}

// EditReview is the approval review of an edit.
type EditReview struct {
	Path        string       `json:"path"`
	Diff        string       `json:"diff"`
	SHA256      string       `json:"sha256"`
	LossyDecode *LossyDecode `json:"lossyDecode,omitempty"`
}

func editFile(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext, preview bool) (runtime.CapabilityResult, error) {
	args, err := decodeEditArguments(call.Arguments)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if len(args.Edits) == 0 {
		return errorResult(call.InvocationID, rejectInput("edits must contain at least one entry; use one entry for a single change")), nil
	}
	if err = ctx.Err(); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	target, err := openEditTarget(args.Path, call.ExpectedFile)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	defer target.closeTarget()
	decoded := string(target.decoded)
	source := newEditSource(decoded)
	replacements, err := planEdits(target.path, source, args.Edits)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	updated, changes := applyEdits(decoded, source, replacements)
	if updated == decoded {
		return errorResult(call.InvocationID, rejectInput("No changes to apply: the edits would not change the file")), nil
	}
	if err := validateEditContent(target.path, target.existing, updated); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	encoded, err := textcodec.Splice(target.path, target.original, target.decoded, target.existing, changes, updated)
	if err != nil {
		return errorResult(call.InvocationID, codecError(target.path, err, codecEdit)), nil
	}
	if bytes.Equal(encoded, target.original) {
		return errorResult(call.InvocationID, rejectInput("No changes to apply: the edits would not change the file")), nil
	}
	var lossy *LossyDecode
	for _, change := range changes {
		if lossy = lossyDecode(target.existing, target.replacements, change.Text); lossy != nil {
			break
		}
	}
	review, completed, err := editReview(call.InvocationID, target.path, target.hash, source.text, updated, len(replacements), lossy)
	if err != nil {
		return errorResult(call.InvocationID, unchangedFileError(err)), nil
	}
	if err = ctx.Err(); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if preview {
		return runtime.CapabilityResult{CallID: call.InvocationID, Details: []byte(`{}`), Contents: []runtime.ResultContent{{Type: "json", JSON: mustJSON(review)}}}, nil
	}
	if err = writeInPlace(target.path, encoded, target.checked); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if capability.FileChanged != nil {
		capability.FileChanged(target.path)
	}
	completed.Details = mustJSON(map[string]any{"editReview": review})
	return completed, nil
}

// openEditTarget locks and reads the edit target and refuses a file that changed since the review.
// It keeps the read handle open so the checked identity cannot be reused before commit.
func openEditTarget(rawPath string, expected *runtime.ExpectedFile) (*editTarget, error) {
	path, err := filepath.EvalSymlinks(rawPath)
	if err != nil {
		return nil, err
	}
	unlock := lockPath(path)
	checked, err := editableFileInfo(path)
	if err != nil {
		unlock()
		return nil, err
	}
	file, err := openCheckedFile(path, os.O_RDONLY, checked)
	if err != nil {
		unlock()
		return nil, err
	}
	closeTarget := func() {
		file.Close()
		unlock()
	}
	original, err := readBoundedMutationFile(file, "edit")
	if err != nil {
		closeTarget()
		return nil, err
	}
	hash := sha256Hex(original)
	if expected != nil && (expected.Path != path || expected.SHA256 != hash) {
		closeTarget()
		return nil, rejectInput(staleWriteReviewMessage)
	}
	decoded, existing, replacements, err := textcodec.Decode(path, original)
	if err != nil {
		closeTarget()
		return nil, codecError(path, err, codecEdit)
	}
	return &editTarget{path: path, checked: checked, original: original, hash: hash, decoded: decoded, existing: existing, replacements: replacements, closeTarget: closeTarget}, nil
}

// editableFileInfo stats the edit target and refuses anything but a regular file.
func editableFileInfo(path string) (os.FileInfo, error) {
	info, err := mutationLstat(path)
	if err != nil {
		return nil, err
	}
	if info.IsDir() {
		return nil, rejectInput(fmt.Sprintf("path must be a file: %s", path))
	}
	if !info.Mode().IsRegular() {
		return nil, rejectInput(fmt.Sprintf("path is not a regular file: %s", path))
	}
	return info, nil
}

// editReview renders the numbered diff an approval shows and the completed result that carries it.
func editReview(invocationID, path, hash, before, after string, replacements int, lossy *LossyDecode) (EditReview, runtime.CapabilityResult, error) {
	diff, err := numberedDiffWithBudget(before, normalizeEOL(after), maxReviewBytes)
	if err != nil {
		if errors.Is(err, errDiffBudgetExceeded) {
			return EditReview{}, runtime.CapabilityResult{}, reviewBudgetExceededError("edit")
		}
		return EditReview{}, runtime.CapabilityResult{}, err
	}
	review := EditReview{Path: path, Diff: diff, SHA256: hash, LossyDecode: lossy}
	if err := checkReviewBudget("edit", review); err != nil {
		return EditReview{}, runtime.CapabilityResult{}, err
	}
	message := fmt.Sprintf("Edited successfully.\nReplacements: %d", replacements)
	if lossy != nil {
		message += fmt.Sprintf("\nNote: the edit saved literal U+FFFD in replacements after %d original %s decode replacements; untouched bytes were preserved.", lossy.InvalidSequences, lossy.Encoding)
	}
	return review, textResult(invocationID, message), nil
}

// decodeEditArguments rejects unknown fields at both levels, so a misspelled entry field fails
// instead of being silently ignored.
func decodeEditArguments(raw json.RawMessage) (editArguments, error) {
	var args editArguments
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&args); err != nil {
		return args, rejectInput("invalid arguments")
	}
	var trailing json.RawMessage
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		return args, rejectInput("invalid arguments")
	}
	if err := validatePathArgument(args.Path); err != nil {
		return args, err
	}
	for index, entry := range args.Edits {
		if entry.OldString == nil {
			return args, rejectInput(fmt.Sprintf("edits[%d].old_string must be a string", index))
		}
		if entry.NewString == nil {
			return args, rejectInput(fmt.Sprintf("edits[%d].new_string must be a string", index))
		}
	}
	return args, nil
}

// newEditSource builds the LF view of text and remembers the original spelling of every line
// break, which is what the spliced result and the diagnostics need.
func newEditSource(text string) *editSource {
	source := &editSource{lines: &lineIndex{starts: []int{0}}}
	var builder strings.Builder
	builder.Grow(len(text))
	for offset := 0; offset < len(text); {
		lineBreak := lineBreakAt(text, offset)
		if lineBreak == "" {
			builder.WriteByte(text[offset])
			offset++
			continue
		}
		if source.ending == "" {
			source.ending = lineBreak
		} else if source.ending != lineBreak {
			source.mixed = true
		}
		if lineBreak == "\r\n" {
			source.collapsed = append(source.collapsed, builder.Len())
		}
		builder.WriteByte('\n')
		source.lines.ends = append(source.lines.ends, lineBreak)
		offset += len(lineBreak)
		if offset < len(text) {
			source.lines.starts = append(source.lines.starts, builder.Len())
		}
	}
	source.text = builder.String()
	for len(source.lines.ends) < len(source.lines.starts) {
		source.lines.ends = append(source.lines.ends, "")
	}
	return source
}

// originalOffset maps a normalized boundary to a UTF-8 byte offset in the decoded text.
func (s *editSource) originalOffset(index int) int {
	return index + sort.SearchInts(s.collapsed, index)
}

// planEdits validates every entry against the original snapshot and returns the replacements in
// ascending order, or one error listing every problem the call has to fix.
func planEdits(path string, source *editSource, entries []editEntry) ([]editReplacement, error) {
	var problems []string
	var replacements []editReplacement
	for index, entry := range entries {
		number := index + 1
		oldText := normalizeEOL(*entry.OldString)
		newText := normalizeEOL(*entry.NewString)
		if oldText == "" {
			problems = append(problems, editProblem(number, "old_string must not be empty"))
			continue
		}
		starts := findOverlappingText(source.text, oldText)
		if len(starts) == 0 {
			problems = append(problems, editProblem(number, missingOldStringMessage(path, source, oldText)))
			continue
		}
		if !entry.ReplaceAll && len(starts) > 1 {
			problems = append(problems, editProblem(number, duplicateOldStringMessage(path, source.lines, starts)))
			continue
		}
		if entry.ReplaceAll && overlappingStarts(starts, len(oldText)) {
			problems = append(problems, editProblem(number, overlappingOldStringMessage(path, source.lines, starts)))
			continue
		}
		for _, start := range starts {
			replacements = append(replacements, editReplacement{entry: number, start: start, end: start + len(oldText), newText: newText})
		}
	}
	problems = append(problems, overlappingEditMessages(path, source.lines, replacements)...)
	if len(problems) > 0 {
		return nil, rejectInput(strings.Join(problems, "\n"))
	}
	sort.SliceStable(replacements, func(i, j int) bool { return replacements[i].start < replacements[j].start })
	return replacements, nil
}

// applyEdits computes the intended text and the actual changes in decoded coordinates.
func applyEdits(text string, source *editSource, replacements []editReplacement) (string, []textcodec.Replacement) {
	var builder strings.Builder
	builder.Grow(len(text))
	var changes []textcodec.Replacement
	previous := 0
	for _, replacement := range replacements {
		if source.text[replacement.start:replacement.end] == replacement.newText {
			continue
		}
		start := source.originalOffset(replacement.start)
		end := source.originalOffset(replacement.end)
		newText := source.replacementLineBreaks(replacement.newText, text, start, end)
		changes = append(changes, textcodec.Replacement{Start: start, End: end, Text: newText})
		builder.WriteString(text[previous:start])
		builder.WriteString(newText)
		previous = end
	}
	builder.WriteString(text[previous:])
	return builder.String(), changes
}

func editProblem(number int, message string) string {
	return fmt.Sprintf("Edit %d: %s", number, message)
}

// findOverlappingText returns every exact occurrence start, advancing one byte after each hit so
// self-overlapping occurrences stay visible to the caller.
func findOverlappingText(text, needle string) []int {
	var starts []int
	for offset := 0; offset <= len(text)-len(needle); {
		found := strings.Index(text[offset:], needle)
		if found < 0 {
			break
		}
		start := offset + found
		starts = append(starts, start)
		offset = start + 1
	}
	return starts
}

func overlappingStarts(starts []int, length int) bool {
	for index := 1; index < len(starts); index++ {
		if starts[index] < starts[index-1]+length {
			return true
		}
	}
	return false
}

// missingOldStringMessage adds at most one hint, in a fixed order, so a failing entry is actionable
// without ever applying a fuzzy match.
func missingOldStringMessage(path string, source *editSource, oldText string) string {
	message := fmt.Sprintf("Could not find old_string in %s.", path)
	if prefixHint := readPrefixHint(oldText); prefixHint != "" {
		return message + prefixHint
	}
	return message + whitespaceHint(source, oldText)
}

func readPrefixHint(oldText string) string {
	first := ""
	for _, line := range strings.Split(oldText, "\n") {
		if line == "" {
			continue
		}
		prefix := readLinePrefix.FindString(line)
		if prefix == "" {
			return ""
		}
		if first == "" {
			first = prefix
		}
	}
	if first == "" {
		return ""
	}
	return fmt.Sprintf(" It includes read line-number prefixes such as %q; copy only the text after the first \"|\" on each line.", first)
}

// whitespaceHint reports the original line ranges that match once Unicode whitespace is removed
// from both the entry and the file; the hint never performs the replacement itself.
func whitespaceHint(source *editSource, oldText string) string {
	needle := stripWhitespace(oldText).text
	if needle == "" {
		return ""
	}
	haystack := stripWhitespace(source.text)
	var ranges []lineSpan
	total := 0
	first := lineCursor{starts: haystack.lineStarts}
	last := lineCursor{starts: haystack.lineStarts}
	var previous lineSpan
	for offset := 0; offset <= len(haystack.text)-len(needle); {
		found := strings.Index(haystack.text[offset:], needle)
		if found < 0 {
			break
		}
		start := offset + found
		offset = start + len(needle)
		span := lineSpan{first: first.lineOf(start), last: last.lineOf(start + len(needle) - 1)}
		// Whitespace differences inside one line collapse into the same range; report it once.
		if total > 0 && span == previous {
			continue
		}
		previous = span
		total++
		if len(ranges) < maxShownRanges {
			ranges = append(ranges, span)
		}
	}
	if total == 0 {
		return ""
	}
	shown := make([]string, 0, len(ranges))
	for _, span := range ranges {
		if span.first == span.last {
			shown = append(shown, strconv.Itoa(span.first))
			continue
		}
		shown = append(shown, fmt.Sprintf("%d-%d", span.first, span.last))
	}
	message := " Lines " + strings.Join(shown, ", ")
	if total > len(ranges) {
		message += fmt.Sprintf(" and %d more", total-len(ranges))
	}
	return message + " match it when whitespace is ignored; copy the exact text from read."
}

func duplicateOldStringMessage(path string, lines *lineIndex, starts []int) string {
	return fmt.Sprintf("Found %d exact matches for old_string in %s at lines %s. Add surrounding context to make it unique, or set replace_all to true.", len(starts), path, shownLines(lines, starts))
}

func overlappingOldStringMessage(path string, lines *lineIndex, starts []int) string {
	return fmt.Sprintf("Found overlapping exact matches for old_string in %s at lines %s; replace_all cannot apply overlapping replacements. Use a more specific old_string.", path, shownLines(lines, starts))
}

func shownLines(lines *lineIndex, starts []int) string {
	shown := make([]string, 0, min(maxShownLines, len(starts)))
	for index, start := range starts {
		if index == maxShownLines {
			break
		}
		shown = append(shown, strconv.Itoa(lines.lineOf(start)))
	}
	text := strings.Join(shown, ", ")
	if len(starts) > maxShownLines {
		text += fmt.Sprintf(" and %d more", len(starts)-maxShownLines)
	}
	return text
}

// overlappingEditMessages reports every pair of entries whose replacements intersect; ranges that
// only touch stay valid because they change separate parts of the original file.
func overlappingEditMessages(path string, lines *lineIndex, replacements []editReplacement) []string {
	sorted := make([]editReplacement, len(replacements))
	copy(sorted, replacements)
	sort.SliceStable(sorted, func(i, j int) bool {
		if sorted[i].start != sorted[j].start {
			return sorted[i].start < sorted[j].start
		}
		return sorted[i].end < sorted[j].end
	})
	var problems []string
	reported := make(map[[2]int]bool, len(sorted))
	var active []editReplacement
	for _, current := range sorted {
		kept := active[:0]
		for _, previous := range active {
			if previous.end > current.start {
				kept = append(kept, previous)
			}
		}
		active = kept
		for _, previous := range active {
			pair := [2]int{min(previous.entry, current.entry), max(previous.entry, current.entry)}
			if reported[pair] {
				continue
			}
			reported[pair] = true
			problems = append(problems, fmt.Sprintf("Edits %d and %d overlap at line %d in %s. Entries must change separate parts of the original file.", pair[0], pair[1], lines.lineOf(current.start), path))
		}
		active = append(active, current)
	}
	return problems
}

// replacementLineBreaks preserves each consumed ending in mixed files; newly inserted
// endings without a consumed counterpart use LF, as in pi-base src/edit-core.ts.
func (s *editSource) replacementLineBreaks(newText string, text string, start, end int) string {
	if !s.mixed {
		if s.ending == "" || s.ending == "\n" {
			return newText
		}
		return strings.ReplaceAll(newText, "\n", s.ending)
	}
	var consumed []string
	for offset := start; offset < end; offset++ {
		if ending := lineBreakAt(text, offset); ending != "" {
			consumed = append(consumed, ending)
			offset += len(ending) - 1
		}
	}
	var out strings.Builder
	index := 0
	for _, part := range strings.SplitAfter(newText, "\n") {
		if !strings.HasSuffix(part, "\n") {
			out.WriteString(part)
			continue
		}
		out.WriteString(strings.TrimSuffix(part, "\n"))
		ending := "\n"
		if index < len(consumed) {
			ending = consumed[index]
		}
		out.WriteString(ending)
		index++
	}
	return out.String()
}

// lineBreakAt returns the line-break spelling starting at index, or "" for any other byte.
func lineBreakAt(text string, index int) string {
	switch text[index] {
	case '\r':
		if index+1 < len(text) && text[index+1] == '\n' {
			return "\r\n"
		}
		return "\r"
	case '\n':
		return "\n"
	}
	return ""
}

// lineIndex resolves normalized offsets to the 1-based lines that read shows and keeps the original
// spelling of every line break.
type lineIndex struct {
	starts []int
	ends   []string
}

func (l *lineIndex) lineOf(index int) int {
	return sort.SearchInts(l.starts, index+1)
}

// lineSpan is one inclusive 1-based line range.
type lineSpan struct {
	first int
	last  int
}

// strippedText is text without Unicode whitespace plus the offsets where its lines start. Removing
// line breaks keeps line k aligned with line k of the original file.
type strippedText struct {
	text       string
	lineStarts []int
}

func stripWhitespace(text string) strippedText {
	var builder strings.Builder
	builder.Grow(len(text))
	lineStarts := []int{0}
	for offset := 0; offset < len(text); {
		value, size := utf8.DecodeRuneInString(text[offset:])
		if unicode.IsSpace(value) {
			if value == '\n' {
				lineStarts = append(lineStarts, builder.Len())
			}
			offset += size
			continue
		}
		builder.WriteString(text[offset : offset+size])
		offset += size
	}
	return strippedText{text: builder.String(), lineStarts: lineStarts}
}

// lineCursor resolves monotonically increasing stripped offsets without rescanning line starts.
type lineCursor struct {
	starts []int
	line   int
}

func (c *lineCursor) lineOf(index int) int {
	for c.line < len(c.starts)-1 && c.starts[c.line+1] <= index {
		c.line++
	}
	return c.line + 1
}

func normalizeEOL(text string) string {
	return strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\r", "\n")
}

func countDiffLines(text string) int {
	if text == "" {
		return 1
	}
	n := strings.Count(text, "\n")
	if strings.HasSuffix(text, "\n") {
		return n
	}
	return n + 1
}

// errUnchangedFile reports identical diff inputs, so there is
// nothing to write. The caller reports it as an input rejection.
var (
	errUnchangedFile      = errors.New("content is identical to the current file")
	errDiffBudgetExceeded = errors.New("diff exceeds review budget")
)

const unchangedFileMessage = "The content is identical to the current file; nothing was written."

// unchangedFileError reports an empty diff as the no-change rejection and passes other errors on.
func unchangedFileError(err error) error {
	if errors.Is(err, errUnchangedFile) {
		return rejectInput(unchangedFileMessage)
	}
	return err
}

func numberedDiff(oldText, newText string) (string, error) {
	return numberedDiffWithBudget(oldText, newText, 0)
}

// numberedDiffWithBudget computes a numbered unified diff and aborts early whenever the diff
// mathematically or incrementally exceeds maxBytes (zero means unbounded).
func numberedDiffWithBudget(oldText, newText string, maxBytes int) (string, error) {
	if oldText == newText {
		return "", errUnchangedFile
	}
	if maxBytes > 0 {
		diffLen := len(oldText) - len(newText)
		if diffLen < 0 {
			diffLen = -diffLen
		}
		if diffLen > maxBytes || byteHistogramL1Exceeds(oldText, newText, maxBytes) {
			return "", errDiffBudgetExceeded
		}
	}
	edits := udiff.Lines(oldText, newText)
	if len(edits) == 0 {
		return "", errUnchangedFile
	}
	if maxBytes > 0 {
		changed := 0
		for _, edit := range edits {
			changed += (edit.End - edit.Start) + len(edit.New)
			if changed > maxBytes {
				return "", errDiffBudgetExceeded
			}
		}
	}
	patch, err := udiff.ToUnified("old", "new", oldText, edits, 4)
	if err != nil {
		return "", err
	}
	oldLines, newLines := countDiffLines(oldText), countDiffLines(newText)
	d := &diffNumbering{
		width:     max(2, len(strconv.Itoa(max(oldLines, newLines)))),
		maxBytes:  maxBytes,
		oldCursor: 1,
		newCursor: 1,
	}
	rest := patch
	for {
		line, next, hasNext := cutDiffLine(rest)
		if hasNext && peekDiffLine(next) != noNewlineMarker && strings.HasPrefix(line, " ") {
			line = strings.TrimSuffix(line, "\r")
		}
		if err := d.add(line); err != nil {
			return "", err
		}
		if !hasNext {
			break
		}
		rest = next
	}
	if !d.seen {
		return "", errUnchangedFile
	}
	if d.oldCursor > 0 && d.oldCursor <= oldLines || d.newCursor > 0 && d.newCursor <= newLines {
		if err := d.appendLine("...", false); err != nil {
			return "", err
		}
	}
	return d.buf.String(), nil
}

// byteHistogramL1Exceeds checks a zero-allocation lower bound on deleted + inserted bytes:
// every byte count mismatch between oldText and newText must be emitted as '-' or '+' in the diff.
func byteHistogramL1Exceeds(oldText, newText string, limit int) bool {
	var counts [256]int
	for i := 0; i < len(oldText); i++ {
		counts[oldText[i]]++
	}
	for i := 0; i < len(newText); i++ {
		counts[newText[i]]--
	}
	l1 := 0
	for _, delta := range counts {
		if delta < 0 {
			l1 -= delta
		} else {
			l1 += delta
		}
		if l1 > limit {
			return true
		}
	}
	return false
}

func cutDiffLine(s string) (line, rest string, hasNext bool) {
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		return s[:i], s[i+1:], true
	}
	return s, "", false
}

func peekDiffLine(s string) string {
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		return s[:i]
	}
	return s
}

// diffNumbering renders unified-diff hunk lines directly into a bounded builder.
type diffNumbering struct {
	width         int
	maxBytes      int
	buf           strings.Builder
	hasLines      bool
	lastWasChange bool
	oldCursor     int
	newCursor     int
	inHunk        bool
	seen          bool
}

const noNewlineMarker = `\ No newline at end of file`

func (d *diffNumbering) appendLine(line string, isChange bool) error {
	extra := len(line)
	if d.hasLines {
		extra++
	}
	if d.maxBytes > 0 && d.buf.Len()+extra > d.maxBytes {
		return errDiffBudgetExceeded
	}
	if d.hasLines {
		d.buf.WriteByte('\n')
	}
	d.buf.WriteString(line)
	d.hasLines = true
	d.lastWasChange = isChange
	return nil
}

func (d *diffNumbering) appendNumbered(prefix byte, lineNumber int, body string, isChange bool) error {
	numText := strconv.Itoa(lineNumber)
	pad := max(0, d.width-len(numText))
	extra := 1 + pad + len(numText) + 1 + len(body)
	if d.hasLines {
		extra++
	}
	if d.maxBytes > 0 && d.buf.Len()+extra > d.maxBytes {
		return errDiffBudgetExceeded
	}
	if d.hasLines {
		d.buf.WriteByte('\n')
	}
	d.buf.WriteByte(prefix)
	for i := 0; i < pad; i++ {
		d.buf.WriteByte(' ')
	}
	d.buf.WriteString(numText)
	d.buf.WriteByte('|')
	d.buf.WriteString(body)
	d.hasLines = true
	d.lastWasChange = isChange
	return nil
}

// add renders one line of the unified diff and skips the parts the numbered view omits.
func (d *diffNumbering) add(line string) error {
	if line == "" {
		return nil
	}
	if strings.HasPrefix(line, "@@ ") {
		return d.startHunk(line)
	}
	if !d.inHunk {
		return nil
	}
	if line == noNewlineMarker {
		if d.lastWasChange {
			return d.appendLine(line, false)
		}
		return nil
	}
	if line == "\\" {
		return nil
	}
	if strings.IndexByte(line, '\r') >= 0 {
		line = strings.ReplaceAll(line, "\r", "␍")
	}
	switch line[0] {
	case ' ':
		if err := d.appendNumbered(' ', d.oldCursor, line[1:], false); err != nil {
			return err
		}
		d.oldCursor++
		d.newCursor++
	case '-':
		if err := d.appendNumbered('-', d.oldCursor, line[1:], true); err != nil {
			return err
		}
		d.oldCursor++
	case '+':
		if err := d.appendNumbered('+', d.newCursor, line[1:], true); err != nil {
			return err
		}
		d.newCursor++
	default:
		return fmt.Errorf("invalid unified diff line: %s", line)
	}
	return nil
}

// startHunk positions the cursors at a new hunk and marks the gap that hides unshown lines.
func (d *diffNumbering) startHunk(line string) error {
	match := hunkHeader.FindStringSubmatch(line)
	if match == nil {
		return fmt.Errorf("invalid unified diff hunk: %s", line)
	}
	oldStart, _ := strconv.Atoi(match[1])
	newStart, _ := strconv.Atoi(match[3])
	if d.seen && (oldStart > d.oldCursor || newStart > d.newCursor) {
		if err := d.appendLine("...", false); err != nil {
			return err
		}
	}
	if !d.seen && (oldStart > 1 || newStart > 1) {
		if err := d.appendLine("...", false); err != nil {
			return err
		}
	}
	d.oldCursor, d.newCursor, d.inHunk, d.seen = oldStart, newStart, true, true
	return nil
}
