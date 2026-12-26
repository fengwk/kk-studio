package coding

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	imagescaler "github.com/fengwk/kk-studio/environment/internal/coding/image"
	"github.com/fengwk/kk-studio/environment/internal/coding/search"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

const (
	defaultFindLimit          = 1000
	defaultGrepLimit          = 100
	maxSearchLimit            = 100000
	maxDirectoryResponseBytes = 48 * 1024
)

type arguments struct {
	Command      string `json:"command"`
	Workdir      string `json:"workdir"`
	Path         string `json:"path"`
	Content      string `json:"content"`
	Pattern      string `json:"pattern"`
	Include      string `json:"include"`
	Limit        int    `json:"limit"`
	Offset       int    `json:"offset"`
	ColumnOffset int    `json:"column_offset"`
	Literal      bool   `json:"literal"`
	IgnoreCase   bool   `json:"ignore_case"`
}

// Provider supplies local coding capability handlers.
type Provider struct {
	Temp *temp.Manager
	// Skills holds the Studio-managed skills selected by ID in agent.context.
	Skills *skillstore.Store
	// LSPStatus reports the available language for the optional fs.read header.
	LSPStatus func(file string) (language string, available bool)
}

func (p Provider) Capabilities() map[string]runtime.CapabilityExecutor {
	handlers := map[string]runtime.CapabilityExecutor{
		"agent.context":    p.agentContext,
		"host.directories": browseDirectories,
		"fs.read":          p.readCapability,
		"fs.write":         writeCapability,
		"fs.write.preview": previewWriteCapability,
		"fs.edit":          editCapability,
		"fs.edit.preview":  editPreviewCapability,
		"fs.find-files":    p.findCapability,
		"fs.grep":          p.grepCapability,
		"process.exec":     p.processCapability,
	}
	for id, handler := range handlers {
		handler = limitOutput(handler)
		if id != "process.exec" {
			handler = confirmExecutionExit(handler)
		}
		handlers[id] = handler
	}
	return handlers
}

// confirmExecutionExit reports that an in-process capability has no surviving
// execution scope. process.exec and LSP capabilities confirm their own process
// lifetimes instead.
func confirmExecutionExit(handler runtime.CapabilityExecutor) runtime.CapabilityExecutor {
	return func(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
		if capability.ConfirmExecutionExit != nil {
			defer capability.ConfirmExecutionExit()
		}
		return handler(ctx, call, capability)
	}
}

func limitOutput(handler runtime.CapabilityExecutor) runtime.CapabilityExecutor {
	return func(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
		result, err := handler(ctx, call, capability)
		if err != nil || call.MaxOutputBytes <= 0 {
			return result, err
		}
		size, hasNonText := resultContentPayloadBytes(result.Contents)
		if size > call.MaxOutputBytes {
			return outputLimitExceededResult(call, result, size, hasNonText), nil
		}
		return result, nil
	}
}

func resultContentPayloadBytes(contents []runtime.ResultContent) (int64, bool) {
	var total int64
	hasNonText := false
	for _, content := range contents {
		var contentSize int64
		switch content.Type {
		case "text":
			contentSize = int64(len(content.Text))
		case "json":
			hasNonText = true
			contentSize = int64(len(content.JSON))
		case "binary":
			hasNonText = true
			contentSize = int64(len(content.Bytes))
			if content.Size > contentSize {
				contentSize = content.Size
			}
		case "resource":
			hasNonText = true
			if content.Size > 0 {
				contentSize = content.Size
			}
		}
		if contentSize > math.MaxInt64-total {
			return math.MaxInt64, hasNonText
		}
		total += contentSize
	}
	return total, hasNonText
}

func outputLimitExceededResult(call runtime.CapabilityCall, result runtime.CapabilityResult, size int64, hasNonText bool) runtime.CapabilityResult {
	message := fmt.Sprintf("Tool output is %s MiB, which exceeds the tool output size limit of %d MiB. The tool ran but its output was discarded; side effects may have occurred. Request a smaller result, for example a narrower read range or filtered command output, or ask the user to raise the limit in system settings.", formatMiB(size, call.MaxOutputBytes), call.MaxOutputBytes/(1<<20))
	if !result.Error {
		return codedErrorResult(call.InvocationID, "FAILED", message)
	}
	details := preservedErrorDetails(result.Details)
	text := appendPreservedFailureContext(message, details)
	// Never replace a short text-only error diagnostic with a longer exceeded message
	// (e.g. when a test configures a tiny sub-KiB budget and a preflight check fails).
	if !hasNonText && size <= int64(len(text)) {
		return result
	}
	return runtime.CapabilityResult{
		CallID:   call.InvocationID,
		Error:    true,
		Details:  mustJSON(details),
		Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}},
	}
}

func preservedErrorDetails(raw json.RawMessage) map[string]any {
	var parsed map[string]any
	if len(raw) > 0 && len(raw) <= maxReviewBytes {
		_ = json.Unmarshal(raw, &parsed)
	}
	if parsed == nil {
		parsed = make(map[string]any)
	}
	if code, ok := parsed["code"].(string); !ok || code == "" {
		parsed["code"] = "FAILED"
	}
	return parsed
}

func appendPreservedFailureContext(message string, details map[string]any) string {
	var notes []string
	if proc, ok := details["process"].(map[string]any); ok {
		switch {
		case proc["outcome"] == "TIMED_OUT":
			notes = append(notes, "[Command timed out and was terminated.]")
		case proc["outcome"] == "CANCELLED":
			notes = append(notes, "[Operation cancelled by the caller.]")
		case proc["signal"] != nil:
			notes = append(notes, fmt.Sprintf("[Command was terminated by signal %v.]", proc["signal"]))
		case proc["exitCode"] != nil:
			notes = append(notes, fmt.Sprintf("[Command exited with code %v.]", proc["exitCode"]))
		}
	}
	if textOutput, ok := details["textOutput"].(map[string]any); ok {
		if path, ok := textOutput["path"].(string); ok && path != "" {
			notes = append(notes, fmt.Sprintf("[Full output saved to: %s]", path))
		}
	}
	if len(notes) == 0 {
		return message
	}
	return message + "\n" + strings.Join(notes, "\n")
}

func formatMiB(sizeBytes, limitBytes int64) string {
	limit := float64(limitBytes) / (1 << 20)
	value := float64(sizeBytes) / (1 << 20)
	for digits := 1; digits <= 6; digits++ {
		text := strconv.FormatFloat(value, 'f', digits, 64)
		if parsed, err := strconv.ParseFloat(text, 64); err == nil && parsed != limit {
			return trimMiB(text)
		}
	}
	text := strconv.FormatFloat(value, 'f', 6, 64)
	return trimMiB(text)
}

func trimMiB(text string) string {
	text = strings.TrimRight(strings.TrimRight(text, "0"), ".")
	if !strings.Contains(text, ".") {
		return text + ".0"
	}
	return text
}

func parseImageTier(value runtime.ImageInputTier) (imagescaler.Tier, error) {
	switch value {
	case runtime.ImageInputTierP720:
		return imagescaler.P720, nil
	case runtime.ImageInputTierP1080:
		return imagescaler.P1080, nil
	case runtime.ImageInputTierOriginal:
		return imagescaler.Original, nil
	case "":
		return 0, rejectInput("image input tier is required for fs.read")
	default:
		return 0, rejectInput(fmt.Sprintf("invalid image input tier %q", value))
	}
}

func validateRequiredString(rawJSON json.RawMessage, name string) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(rawJSON, &raw); err != nil {
		return rejectInput("invalid arguments")
	}
	value, ok := raw[name]
	if !ok || strings.TrimSpace(string(value)) == "null" {
		return rejectInput(name + " must be a string")
	}
	var text string
	if err := json.Unmarshal(value, &text); err != nil {
		return rejectInput(name + " must be a string")
	}
	return nil
}

func decodeArguments(call runtime.CapabilityCall) (arguments, error) {
	var args arguments
	if err := json.Unmarshal(call.Arguments, &args); err != nil {
		return args, rejectInput("invalid arguments")
	}
	if err := validatePathArgument(args.Path); err != nil {
		return args, err
	}
	return args, nil
}

func validatePathArgument(path string) error {
	if path == "" {
		return rejectInput("path must be a non-empty string")
	}
	if !filepath.IsAbs(path) {
		return rejectInput("path must be an absolute path")
	}
	return nil
}

func formatTextWindow(path string, window TextWindow) string {
	lines := []string{"path: " + filepath.ToSlash(path)}
	if window.Encoding != "" && window.Encoding != "UTF-8" {
		lines = append(lines, "encoding: "+window.Encoding)
	}
	if window.EndsWithNewline != nil {
		value := "no"
		if *window.EndsWithNewline {
			value = "yes"
		}
		lines = append(lines, "ends_with_newline: "+value)
	}
	if window.Empty {
		lines = append(lines, "range: empty")
	} else {
		lines = append(lines, fmt.Sprintf("range: %d:%d-%d:%d", window.StartLine, window.StartColumn, window.EndLine, window.EndColumn))
	}
	if window.Truncated {
		lines = append(lines, "truncated: yes", "truncation_reason: "+window.TruncationReason, fmt.Sprintf("next: %d:%d", window.NextLine, window.NextColumn))
	}
	if window.LSPStatus != "" {
		lines = append(lines, "lsp: "+window.LSPStatus)
	}
	if window.Body != "" {
		lines = append(lines, "", window.Body)
	}
	if window.Truncated {
		if window.Body != "" {
			lines = append(lines, "")
		}
		next := fmt.Sprintf("offset=%d", window.NextLine)
		if window.NextColumn != 1 {
			next += fmt.Sprintf(", column_offset=%d", window.NextColumn)
		}
		lines = append(lines, "[TRUNCATED: More file content remains. Next: "+next+".]")
	}
	return strings.Join(lines, "\n")
}

func writeCapability(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	if err := validateRequiredString(call.Arguments, "content"); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	args, err := decodeArguments(call)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if err = ctx.Err(); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	var expected *ExpectedFile
	if call.ExpectedFile != nil {
		expected = &ExpectedFile{Path: call.ExpectedFile.Path, SHA256: call.ExpectedFile.SHA256}
	}
	review, err := Write(args.Path, args.Content, expected)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if capability.FileChanged != nil {
		capability.FileChanged(review.Path)
	}
	action := "Overwrote "
	if review.NewFile {
		action = "Created "
	}
	message := action + review.Path + " successfully."
	if review.LossyDecode != nil {
		message += "\n" + lossyDecodeNote(review.LossyDecode)
	}
	result := textResult(call.InvocationID, message)
	result.Details = mustJSON(map[string]any{"writeReview": review})
	return result, nil
}

func editCapability(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	return editFile(ctx, call, capability, false)
}

func editPreviewCapability(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	return editFile(ctx, call, capability, true)
}

func previewWriteCapability(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	if err := validateRequiredString(call.Arguments, "content"); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	args, err := decodeArguments(call)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if err = ctx.Err(); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	review, err := PreviewWrite(args.Path, args.Content)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	return runtime.CapabilityResult{CallID: call.InvocationID, Details: json.RawMessage(`{}`), Contents: []runtime.ResultContent{{Type: "json", JSON: mustJSON(review)}}}, nil
}

var errTempStorageUnavailable = errors.New("temporary output storage is unavailable")

func (p Provider) findCapability(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	args, err := decodeArguments(call)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if args.Pattern == "" {
		return errorResult(call.InvocationID, rejectInput("pattern must be a non-empty string; use '*' to match all files")), nil
	}
	if strings.ContainsRune(args.Pattern, '\u0000') {
		return errorResult(call.InvocationID, rejectInput("pattern must not contain NUL")), nil
	}
	if args.Limit == 0 {
		args.Limit = defaultFindLimit
	}
	if args.Limit < 0 || args.Limit > maxSearchLimit {
		return errorResult(call.InvocationID, rejectInput("limit must be between 1 and 100000")), nil
	}
	info, err := os.Stat(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if !info.IsDir() {
		return errorResult(call.InvocationID, rejectInput("path must be a directory")), nil
	}
	writer := newSearchOutputWriter(p.Temp, args.Path, call.InvocationID)
	defer writer.Close()
	outcome, err := search.FindStream(ctx, args.Path, args.Pattern, args.Limit, writer.WriteRecord)
	if err != nil {
		return searchCapabilityError(call.InvocationID, err), nil
	}
	return writer.Finish(call, outcome, args.Limit, "No files matched the pattern", "results"), nil
}

func (p Provider) grepCapability(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	args, err := decodeArguments(call)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if args.Limit == 0 {
		args.Limit = defaultGrepLimit
	}
	if args.Limit < 0 || args.Limit > maxSearchLimit {
		return errorResult(call.InvocationID, rejectInput("limit must be between 1 and 100000")), nil
	}
	if strings.ContainsRune(args.Pattern, '\u0000') {
		return errorResult(call.InvocationID, rejectInput("pattern must not contain NUL")), nil
	}
	if strings.ContainsRune(args.Include, '\u0000') {
		return errorResult(call.InvocationID, rejectInput("include must not contain NUL")), nil
	}
	writer := newSearchOutputWriter(p.Temp, p.searchWorkspace(args.Path), call.InvocationID)
	defer writer.Close()
	outcome, err := search.GrepStreamWithReadLease(ctx, args.Path, args.Pattern, args.Literal, args.IgnoreCase, args.Include, args.Limit, p.acquireReadPath, writer.WriteRecord)
	if err != nil {
		return searchCapabilityError(call.InvocationID, err), nil
	}
	return writer.Finish(call, outcome, args.Limit, "No matches found", "matches"), nil
}

func searchCapabilityError(callID string, err error) runtime.CapabilityResult {
	if errors.Is(err, errTempStorageUnavailable) {
		return errorResult(callID, failService("temporary output storage is unavailable"))
	}
	result := errorResult(callID, classifySearchError(err))
	if errors.Is(err, context.Canceled) {
		const cancelledText = "[Search cancelled; results are incomplete.]"
		result.Details = mustJSON(map[string]any{"code": "CANCELLED", "search": map[string]any{"outcome": "CANCELLED", "incomplete": true}})
		result.Contents = []runtime.ResultContent{{Type: "text", Text: cancelledText, Size: int64(len(cancelledText))}}
	}
	return result
}

func (p Provider) searchWorkspace(path string) string {
	if resolved, err := filepath.EvalSymlinks(path); err == nil {
		path = resolved
	}
	if p.Temp != nil {
		if cwd, ok := p.Temp.WorkspaceForPath(path); ok {
			return cwd
		}
	}
	if info, err := os.Stat(path); err == nil && !info.IsDir() {
		return filepath.Dir(path)
	}
	return path
}

type searchOutputWriter struct {
	capture    *outputCapture
	hasContent bool
}

func newSearchOutputWriter(manager *temp.Manager, cwd, callID string) *searchOutputWriter {
	return &searchOutputWriter{capture: newOutputCapture(manager, cwd, callID)}
}

func (w *searchOutputWriter) Close() {
	if w.capture != nil {
		w.capture.Close()
	}
}

func (w *searchOutputWriter) WriteRecord(record string) error {
	if w.hasContent {
		w.capture.Write([]byte("\n"))
	}
	w.capture.Write([]byte(record))
	if w.capture.IsTempUnavailable() {
		return errTempStorageUnavailable
	}
	w.hasContent = true
	return nil
}

func (w *searchOutputWriter) writeChunk(chunk string) error {
	if chunk == "" {
		return nil
	}
	w.capture.Write([]byte(chunk))
	if w.capture.IsTempUnavailable() {
		return errTempStorageUnavailable
	}
	w.hasContent = true
	return nil
}

func (w *searchOutputWriter) Finish(call runtime.CapabilityCall, outcome search.SearchOutcome, limit int, emptyText, limitUnit string) runtime.CapabilityResult {
	if err := writeSearchNotices(call, outcome, limit, emptyText, limitUnit, w.hasContent, w.writeChunk); err != nil {
		return searchCapabilityError(call.InvocationID, err)
	}
	result := w.capture.Finish(false, "")
	if outcome.StopReason == "TIMED_OUT" || outcome.StopReason == "BUDGET_EXCEEDED" {
		var details map[string]any
		if err := json.Unmarshal(result.Details, &details); err != nil {
			details = make(map[string]any)
		}
		details["search"] = map[string]any{"outcome": outcome.StopReason, "incomplete": true}
		result.Details = mustJSON(details)
	}
	return result
}

func (p Provider) formatSearchResult(call runtime.CapabilityCall, cwd string, outcome search.SearchOutcome, limit int, emptyText, limitUnit string) runtime.CapabilityResult {
	writer := newSearchOutputWriter(p.Temp, cwd, call.InvocationID)
	defer writer.Close()
	for _, record := range outcome.Results {
		if err := writer.WriteRecord(record); err != nil {
			return searchCapabilityError(call.InvocationID, err)
		}
	}
	return writer.Finish(call, outcome, limit, emptyText, limitUnit)
}

// searchResultText renders records and notices into one string for small unit-test assertions.
func searchResultText(call runtime.CapabilityCall, outcome search.SearchOutcome, limit int, emptyText, limitUnit string) string {
	var out strings.Builder
	for i, record := range outcome.Results {
		if i > 0 {
			out.WriteByte('\n')
		}
		out.WriteString(record)
	}
	_ = writeSearchNotices(call, outcome, limit, emptyText, limitUnit, out.Len() > 0, func(chunk string) error {
		out.WriteString(chunk)
		return nil
	})
	return out.String()
}

// writeSearchNotices streams the notices that describe a search outcome directly to emit without
// joining all search records in memory first.
func writeSearchNotices(call runtime.CapabilityCall, outcome search.SearchOutcome, limit int, emptyText, limitUnit string, hasContent bool, emit func(string) error) error {
	appendPart := func(separator, notice string) error {
		if notice == "" {
			return nil
		}
		if hasContent {
			if err := emit(separator); err != nil {
				return err
			}
		}
		hasContent = true
		return emit(notice)
	}
	resultCount := max(len(outcome.Results), outcome.ResultCount)
	skippedCount := max(len(outcome.Skipped), outcome.SkippedCount)
	tooLargeCount := max(len(outcome.TooLarge), outcome.TooLargeCount)
	rejectedCount := max(len(outcome.Rejected), outcome.RejectedCount)

	if !hasContent && skippedCount == 0 && !outcome.Incomplete && !outcome.LimitReached {
		if err := appendPart("", emptyText); err != nil {
			return err
		}
	}
	if outcome.LimitReached {
		if err := appendPart("\n\n", fmt.Sprintf("[%d %s limit reached; more may exist. Narrow path or refine the pattern, or raise limit.]", limit, limitUnit)); err != nil {
			return err
		}
	}
	if outcome.StopReason == "TIMED_OUT" {
		seconds := strconv.FormatFloat(float64(call.TimeoutMillis)/1000, 'f', -1, 64)
		if err := appendPart("\n\n", "[Search timed out after "+seconds+"s; results are incomplete. Narrow the path or pattern, or raise timeout_seconds.]"); err != nil {
			return err
		}
	}
	if outcome.StopReason == "BUDGET_EXCEEDED" {
		reason := outcome.BudgetReason
		if reason == "" {
			reason = "search discovery budget was exceeded"
		}
		if err := appendPart("\n\n", "[Search stopped because "+reason+"; results are incomplete. Narrow the path or refine the pattern.]"); err != nil {
			return err
		}
	}
	if resultCount == 0 && outcome.IgnoreSkippedCount > 0 {
		if err := appendPart("\n", formatHintList("No matches. Not searched because of ignore rules: ", outcome.IgnoreSkipped, outcome.IgnoreSkippedCount)); err != nil {
			return err
		}
	}
	var groups []string
	if outcome.BinaryCount > 0 {
		groups = append(groups, fmt.Sprintf("binary: %d", outcome.BinaryCount))
	}
	for _, group := range []struct {
		reason string
		paths  []string
		count  int
	}{
		{"unreadable", outcome.Skipped, skippedCount},
		{"size limit", outcome.TooLarge, tooLargeCount},
		{"declared encoding unavailable", outcome.Rejected, rejectedCount},
	} {
		if group.count > 0 {
			groups = append(groups, fmt.Sprintf("%s: %d (%s)", group.reason, group.count, strings.Join(group.paths[:min(len(group.paths), 10)], ", ")))
		}
	}
	if len(groups) > 0 {
		if err := appendPart("\n\n", "Not searched:\n"+strings.Join(groups, "\n")); err != nil {
			return err
		}
	}
	return nil
}

// formatHintList renders one bracketed notice that names at most the first ten paths.
func formatHintList(lead string, paths []string, count int) string {
	shown := paths[:min(len(paths), 10)]
	entries := strings.Join(shown, ", ")
	if count > len(shown) {
		if entries != "" {
			entries += ", "
		}
		entries += fmt.Sprintf("… and %d more", count-len(shown))
	}
	return "[" + lead + entries + "]"
}

func (p Provider) processCapability(ctx context.Context, call runtime.CapabilityCall, capability runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	executing := false
	defer func() {
		if !executing && capability.ConfirmExecutionExit != nil {
			capability.ConfirmExecutionExit()
		}
	}()
	var args arguments
	if err := json.Unmarshal(call.Arguments, &args); err != nil {
		return errorResult(call.InvocationID, rejectInput("invalid arguments")), nil
	}
	if strings.TrimSpace(args.Command) == "" {
		return errorResult(call.InvocationID, rejectInput("command must be a non-empty string")), nil
	}
	if strings.TrimSpace(args.Workdir) == "" {
		return errorResult(call.InvocationID, rejectInput("workdir is required")), nil
	}
	if !filepath.IsAbs(args.Workdir) {
		return errorResult(call.InvocationID, rejectInput("workdir must be an absolute path (a relative or non-absolute value was given)")), nil
	}
	args.Workdir = filepath.Clean(args.Workdir)
	resolvedWorkdir, err := filepath.EvalSymlinks(args.Workdir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return errorResult(call.InvocationID, rejectInputWithCode("workdir does not exist: "+displayPath(nil, &args.Workdir), "NOT_FOUND")), nil
		}
		return errorResult(call.InvocationID, err), nil
	}
	info, err := os.Stat(resolvedWorkdir)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if !info.IsDir() {
		return errorResult(call.InvocationID, rejectInput("workdir is not a directory: "+displayPath(&resolvedWorkdir, &args.Workdir))), nil
	}
	args.Workdir = resolvedWorkdir
	executing = true
	return p.executeProcess(ctx, call, capability, args.Command, args.Workdir)
}

func textResult(id, text string) runtime.CapabilityResult {
	return runtime.CapabilityResult{CallID: id, Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}}}
}

func errorResult(id string, err error) runtime.CapabilityResult {
	return toCapabilityErrorResult(id, err)
}

func codedErrorResult(id, code, message string) runtime.CapabilityResult {
	return runtime.CapabilityResult{CallID: id, Error: true, Details: mustJSON(map[string]string{"code": code}), Contents: []runtime.ResultContent{{Type: "text", Text: message, Size: int64(len(message))}}}
}

func mustJSON(v any) json.RawMessage {
	data, _ := json.Marshal(v)
	return data
}
