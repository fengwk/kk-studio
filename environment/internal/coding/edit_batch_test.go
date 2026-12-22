package coding

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	goruntime "runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// writeEditFile seeds a file with content and returns its path.
func writeEditFile(t *testing.T, name, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), name)
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

// readEditFile returns the current bytes of path.
func readEditFile(t *testing.T, path string) string {
	t.Helper()
	written, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(written)
}

// editRejectedTail is the guidance every input rejection appends after the problem text.
const editRejectedTail = " The tool was not executed. Correct the arguments to match the tool schema, then call the tool again."

// requireEditProblem asserts the call is rejected with exactly the expected problem lines and no
// write. Messages name the resolved path, so the expectation is built from the same resolution.
func requireEditProblem(t *testing.T, path, original string, args any, message func(resolved string) string) {
	t.Helper()
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		t.Fatal(err)
	}
	result := invokeCoding(t, Provider{}, "fs.edit", args, nil)
	if !result.Error {
		t.Fatalf("edit accepted: %#v", result)
	}
	want := errorSentence(message(resolved))
	text := result.Contents[0].Text
	if !strings.HasPrefix(text, want) || !strings.HasSuffix(text, editRejectedTail) {
		t.Fatalf("result text=%q want=%q + %q", text, want, editRejectedTail)
	}
	if written := readEditFile(t, path); written != original {
		t.Fatalf("rejected edit changed the file to %q", written)
	}
}

// Source: pi-base docs/tools/edit.md, Matching semantics and batch validation.
// Every entry matches the original snapshot, not the result of an earlier entry.
func TestEditEntriesMatchOriginalSnapshot(t *testing.T) {
	path := writeEditFile(t, "snapshot.txt", "alpha beta\n")
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path,
		replace("alpha", "beta"),
		replace("beta", "gamma"),
	), nil)
	if result.Error {
		t.Fatalf("edit failed: %#v", result)
	}
	if written := readEditFile(t, path); written != "beta gamma\n" {
		t.Fatalf("written=%q", written)
	}
	if result.Contents[0].Text != "Edited successfully.\nReplacements: 2" {
		t.Fatalf("result text=%q", result.Contents[0].Text)
	}
}

// One rejected entry reports every problem in a single result so the model can fix them at once.
func TestEditReportsAllProblemsInOneResult(t *testing.T) {
	path := writeEditFile(t, "problems.txt", "keep this line\n")
	requireEditProblem(t, path, "keep this line\n", editArgs(path,
		replace("", "x"),
		replace("absent", "y"),
		replace("another missing value", "another missing value"),
	), func(resolved string) string {
		return strings.Join([]string{
			"Edit 1: old_string must not be empty",
			"Edit 2: Could not find old_string in " + resolved + ".",
			"Edit 3: Could not find old_string in " + resolved + ".",
		}, "\n")
	})
}

// A failing entry that copied read line-number prefixes gets one hint naming the first prefix.
func TestEditHintForReadLineNumberPrefixes(t *testing.T) {
	path := writeEditFile(t, "prefix.txt", "first\nsecond\n")
	requireEditProblem(t, path, "first\nsecond\n", editArgs(path,
		replace("  1|first\n  2|second", "replaced"),
	), func(resolved string) string {
		return "Edit 1: Could not find old_string in " + resolved + "." +
			` It includes read line-number prefixes such as "  1|"; copy only the text after the first "|" on each line.`
	})
}

// A whitespace-only difference names the single matching line.
func TestEditHintForWhitespaceIgnoredSingleLine(t *testing.T) {
	content := "one\n\tconst value = 1\nthree\n"
	path := writeEditFile(t, "spaces.txt", content)
	requireEditProblem(t, path, content, editArgs(path,
		replace("const value=1", "const value = 2"),
	), func(resolved string) string {
		return "Edit 1: Could not find old_string in " + resolved +
			". Lines 2 match it when whitespace is ignored; copy the exact text from read."
	})
}

// A whitespace-only difference across a multi-line span names the range plus further matches.
func TestEditHintForWhitespaceIgnoredMultipleRanges(t *testing.T) {
	block := "func a() {\n\treturn 1\n}\n"
	content := strings.Repeat(block, 4)
	path := writeEditFile(t, "ranges.txt", content)
	requireEditProblem(t, path, content, editArgs(path,
		replace("funca(){return1}", "func a() { return 2 }"),
	), func(resolved string) string {
		return "Edit 1: Could not find old_string in " + resolved +
			". Lines 1-3, 4-6, 7-9 and 1 more match it when whitespace is ignored; copy the exact text from read."
	})
}

// Duplicate matches list at most ten line numbers and report the remaining count.
func TestEditHintForDuplicateMatchesCapsLineList(t *testing.T) {
	lines := make([]string, 13)
	for index := range lines {
		lines[index] = "dup = 1"
	}
	content := strings.Join(lines, "\n") + "\n"
	path := writeEditFile(t, "duplicates.txt", content)
	requireEditProblem(t, path, content, editArgs(path, replace("dup = 1", "dup = 1")), func(resolved string) string {
		return "Edit 1: Found 13 exact matches for old_string in " + resolved +
			" at lines 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 and 3 more. Add surrounding context to make it unique, or set replace_all to true."
	})
}

// replace_all refuses self-overlapping occurrences instead of dropping replacements.
func TestEditReplaceAllRejectsSelfOverlap(t *testing.T) {
	path := writeEditFile(t, "overlap.txt", "aaa\n")
	requireEditProblem(t, path, "aaa\n", editArgs(path, replaceAll("aa", "aa")), func(resolved string) string {
		return "Edit 1: Found overlapping exact matches for old_string in " + resolved +
			" at lines 1, 1; replace_all cannot apply overlapping replacements. Use a more specific old_string."
	})
}

// Overlaps between entries are reported once per pair, including replace_all expansion.
func TestEditReportsCrossEntryOverlap(t *testing.T) {
	path := writeEditFile(t, "cross.txt", "abab\n")
	requireEditProblem(t, path, "abab\n", editArgs(path,
		replaceAll("ab", "ab"),
		replace("aba", "ABA"),
	), func(resolved string) string {
		return "Edits 1 and 2 overlap at line 1 in " + resolved + ". Entries must change separate parts of the original file."
	})
}

// Two entries with the same old_string overlap each other.
func TestEditReportsIdenticalOldStringAcrossEntries(t *testing.T) {
	path := writeEditFile(t, "identical.txt", "value\n")
	requireEditProblem(t, path, "value\n", editArgs(path,
		replace("value", "one"),
		replace("value", "two"),
	), func(resolved string) string {
		return "Edits 1 and 2 overlap at line 1 in " + resolved + ". Entries must change separate parts of the original file."
	})
}

// Ranges that only touch stay valid because they change separate parts of the file.
func TestEditAllowsTouchingRanges(t *testing.T) {
	path := writeEditFile(t, "touching.txt", "ab\n")
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path,
		replace("a", "A"),
		replace("b", "B"),
	), nil)
	if result.Error {
		t.Fatalf("edit failed: %#v", result)
	}
	if written := readEditFile(t, path); written != "AB\n" {
		t.Fatalf("written=%q", written)
	}
}

// An empty edits array is rejected before touching the file system.
func TestEditRejectsEmptyEdits(t *testing.T) {
	path := writeEditFile(t, "empty.txt", "content\n")
	expected := "edits must contain at least one entry; use one entry for a single change"
	requireEditProblem(t, path, "content\n", map[string]any{"path": path, "edits": []any{}}, func(string) string { return expected })
	requireEditProblem(t, path, "content\n", map[string]any{"path": path}, func(string) string { return expected })
}

// Fields outside the new contract are rejected at both levels instead of being ignored.
func TestEditRejectsUnknownFields(t *testing.T) {
	path := writeEditFile(t, "unknown.txt", "before\n")
	invalid := func(string) string { return "invalid arguments" }
	requireEditProblem(t, path, "before\n", map[string]any{"path": path, "old_string": "before", "new_string": "after"}, invalid)
	requireEditProblem(t, path, "before\n", map[string]any{"path": path, "edits": []any{map[string]any{"old_string": "before", "new_string": "after", "extra": true}}}, invalid)
}

// Arguments must be exactly one JSON object; trailing content is not silently ignored.
func TestEditRejectsTrailingArguments(t *testing.T) {
	path := writeEditFile(t, "trailing.txt", "before\n")
	arguments := []byte(`{"path":"` + path + `","edits":[{"old_string":"before","new_string":"after"}]}{}`)
	result, err := editCapability(context.Background(), runtime.CapabilityCall{InvocationID: "trailing", Arguments: arguments}, runtime.CapabilityContext{})
	if err != nil || !result.Error || !strings.HasPrefix(result.Contents[0].Text, "invalid arguments") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	if written := readEditFile(t, path); written != "before\n" {
		t.Fatalf("rejected edit changed the file to %q", written)
	}
}

// A normalized no-op still validates and counts, but does not rewrite its original CRLF bytes.
func TestEditAllowsNoOpEntryWithChangedEntry(t *testing.T) {
	original := "one\r\ntwo\r\n"
	path := writeEditFile(t, "eol-noop.txt", original)
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path,
		replace("one\r\n", "one\n"),
		replace("two", "TWO"),
	), nil)
	if result.Error || result.Contents[0].Text != "Edited successfully.\nReplacements: 2" {
		t.Fatalf("edit=%#v", result)
	}
	if written := readEditFile(t, path); written != "one\r\nTWO\r\n" {
		t.Fatalf("written=%q", written)
	}
}

// No-op replace_all matches are counted, and normalized no-op spans preserve mixed line endings.
func TestEditNoOpEntriesWithEffectiveEdits(t *testing.T) {
	for _, test := range []struct {
		name     string
		original string
		edits    []map[string]any
		want     string
		count    int
	}{
		{
			name:     "replace-all-counts-every-no-op-match",
			original: "same same change\n",
			edits:    []map[string]any{replaceAll("same", "same"), replace("change", "changed")},
			want:     "same same changed\n",
			count:    3,
		},
		{
			name:     "mixed-newline-no-op-span-is-preserved",
			original: "a\r\nb\nc\rd\r\n",
			edits:    []map[string]any{replace("a\r\nb\nc\r", "a\nb\nc\n"), replace("d", "D")},
			want:     "a\r\nb\nc\rD\r\n",
			count:    2,
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			path := writeEditFile(t, "no-op.txt", test.original)
			result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, test.edits...), nil)
			if result.Error || result.Contents[0].Text != fmt.Sprintf("Edited successfully.\nReplacements: %d", test.count) {
				t.Fatalf("edit=%#v", result)
			}
			if written := readEditFile(t, path); written != test.want {
				t.Fatalf("written=%q want=%q", written, test.want)
			}
		})
	}
}

// Touching entries whose combined effect rebuilds the original decoded text do not write.
func TestEditRejectsNoOpCall(t *testing.T) {
	path := writeEditFile(t, "noop.txt", "ab")
	requireEditProblem(t, path, "ab", editArgs(path,
		replace("a", ""),
		replace("b", "ab"),
	), func(string) string {
		return "No changes to apply: the edits would not change the file"
	})
}

// A whole-text no-op is detected before encoding, preserving lossy bytes and avoiding observers.
func TestEditNoOpDoesNotRewriteLossyFile(t *testing.T) {
	path := writeFixture(t, "lossy-noop.txt", []byte("bad: \xff\n"))
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	call, err := json.Marshal(editArgs(path, replace("\ufffd", "\ufffd")))
	if err != nil {
		t.Fatal(err)
	}
	changed := 0
	result, err := editCapability(context.Background(), runtime.CapabilityCall{InvocationID: "noop", Arguments: call}, runtime.CapabilityContext{FileChanged: func(string) { changed++ }})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "No changes to apply: the edits would not change the file") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if content := readEditFile(t, path); content != "bad: \xff\n" || !after.ModTime().Equal(before.ModTime()) || changed != 0 {
		t.Fatalf("content=%q before=%v after=%v fileChanged=%d", content, before.ModTime(), after.ModTime(), changed)
	}
}

// Two real edits can cancel in decoded text; the gate must preserve the original invalid bytes.
func TestEditCancellingEffectsOnLossyFileDoesNotWrite(t *testing.T) {
	original := []byte("bad: \xffleft/right")
	path := writeFixture(t, "lossy-cancel.txt", original)
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	edits := []map[string]any{replace("left/", ""), replace("right", "left/right")}
	decoded := "bad: \ufffdleft/right"
	source := newEditSource(decoded)
	replacements, err := planEdits(path, source, []editEntry{
		{OldString: stringPointer("left/"), NewString: stringPointer("")},
		{OldString: stringPointer("right"), NewString: stringPointer("left/right")},
	})
	updated, _ := applyEdits(decoded, source, replacements)
	if err != nil || updated != decoded || len(replacements) != 2 {
		t.Fatalf("updated=%q replacements=%d err=%v", updated, len(replacements), err)
	}
	call, err := json.Marshal(editArgs(path, edits...))
	if err != nil {
		t.Fatal(err)
	}
	changed := 0
	result, err := editCapability(context.Background(), runtime.CapabilityCall{InvocationID: "lossy-cancel", Arguments: call}, runtime.CapabilityContext{FileChanged: func(string) { changed++ }})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "No changes to apply: the edits would not change the file") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if written := []byte(readEditFile(t, path)); !bytes.Equal(written, original) || !after.ModTime().Equal(before.ModTime()) || changed != 0 {
		t.Fatalf("written=%q before=%v after=%v fileChanged=%d", written, before.ModTime(), after.ModTime(), changed)
	}
}

// Cancellation at the final checkpoint leaves a multi-entry edit completely unapplied.
func TestEditCancellationAfterReviewDoesNotWriteOrNotify(t *testing.T) {
	original := "alpha beta\n"
	path := writeEditFile(t, "cancelled.txt", original)
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	call, err := json.Marshal(editArgs(path, replace("alpha", "ALPHA"), replace("beta", "BETA")))
	if err != nil {
		t.Fatal(err)
	}
	changed := 0
	ctx := &cancelOnNthErrContext{Context: context.Background(), cancelAt: 2}
	result, err := editCapability(ctx, runtime.CapabilityCall{InvocationID: "cancelled", Arguments: call}, runtime.CapabilityContext{FileChanged: func(string) { changed++ }})
	if err != nil || !result.Error || !strings.Contains(result.Contents[0].Text, "Operation cancelled") {
		t.Fatalf("result=%#v err=%v", result, err)
	}
	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if content := readEditFile(t, path); content != original || !after.ModTime().Equal(before.ModTime()) || changed != 0 {
		t.Fatalf("content=%q before=%v after=%v fileChanged=%d", content, before.ModTime(), after.ModTime(), changed)
	}
}

type cancelOnNthErrContext struct {
	context.Context
	errChecks int
	cancelAt  int
}

func (ctx *cancelOnNthErrContext) Err() error {
	ctx.errChecks++
	if ctx.errChecks >= ctx.cancelAt {
		return context.Canceled
	}
	return nil
}

// The last context check lets us replace the reviewed path without racing a goroutine. The old
// O_TRUNC reopen followed the symlink or truncated the replacement before checking its identity.
func TestEditRejectsTargetSwapAfterReview(t *testing.T) {
	if goruntime.GOOS == "windows" {
		t.Skip("renaming an open Go file requires Unix file sharing semantics")
	}
	for _, kind := range []string{"regular file", "symlink"} {
		t.Run(kind, func(t *testing.T) {
			path := writeEditFile(t, "target.txt", "original")
			dir := filepath.Dir(path)
			original := filepath.Join(dir, "original.txt")
			replacement := filepath.Join(dir, "replacement.txt")
			if err := os.WriteFile(replacement, []byte("sentinel"), 0o600); err != nil {
				t.Fatal(err)
			}
			args, err := json.Marshal(editArgs(path, replace("original", "updated")))
			if err != nil {
				t.Fatal(err)
			}
			ctx := &beforeEditCommitContext{Context: t.Context(), beforeCommit: func() {
				if err := os.Rename(path, original); err != nil {
					t.Fatal(err)
				}
				if kind == "symlink" {
					if err := os.Symlink(replacement, path); err != nil {
						t.Fatal(err)
					}
				} else if err := os.Rename(replacement, path); err != nil {
					t.Fatal(err)
				}
			}}
			changed := false
			result, err := editCapability(ctx, runtime.CapabilityCall{InvocationID: "swapped", Arguments: args}, runtime.CapabilityContext{FileChanged: func(string) { changed = true }})
			if ctx.errChecks != 2 {
				t.Fatalf("edit did not reach the commit checkpoint: result=%#v err=%v", result, err)
			}
			if got := readEditFile(t, path); got != "sentinel" {
				t.Errorf("replacement was written: %q", got)
			}
			if got := readEditFile(t, original); got != "original" {
				t.Errorf("moved original was written: %q", got)
			}
			if err != nil || !result.Error || changed {
				t.Fatalf("result=%#v err=%v fileChanged=%v", result, err, changed)
			}
		})
	}
}

type beforeEditCommitContext struct {
	context.Context
	errChecks    int
	beforeCommit func()
}

func (ctx *beforeEditCommitContext) Err() error {
	ctx.errChecks++
	if ctx.errChecks == 2 {
		ctx.beforeCommit()
	}
	return ctx.Context.Err()
}

// Source: pi-base docs/tools/edit.md and src/edit-core.ts: mixed files keep consumed endings; new endings use LF.
func TestEditMixedLineEndingsUseLFForInsertedBreak(t *testing.T) {
	path := writeEditFile(t, "mixed.txt", "x\ny\r\nx\r\n")
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, replace("y", "x\nz")), nil)
	if result.Error {
		t.Fatalf("edit failed: %#v", result)
	}
	if written := readEditFile(t, path); written != "x\nx\nz\r\nx\r\n" {
		t.Fatalf("written=%q", written)
	}
}

// BOM and UTF-16 encoding survive a call with several entries.
func TestEditPreservesBOMAndUTF16AcrossEntries(t *testing.T) {
	path := filepath.Join(t.TempDir(), "utf16.txt")
	original, err := encodeFixture("one\r\ntwo\r\nthree\r\n", "UTF-16LE", 2)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, original, 0o600); err != nil {
		t.Fatal(err)
	}
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path,
		replace("one\r\n", "one\n"),
		replace("three", "THREE"),
	), nil)
	if result.Error || result.Contents[0].Text != "Edited successfully.\nReplacements: 2" {
		t.Fatalf("edit failed: %#v", result)
	}
	decoded, encoding, err := decodeFixture([]byte(readEditFile(t, path)))
	if err != nil {
		t.Fatal(err)
	}
	if encoding.Name != "UTF-16LE" || !encoding.BOM || decoded != "one\r\ntwo\r\nTHREE\r\n" {
		t.Fatalf("decoded=%q encoding=%#v", decoded, encoding)
	}
}

// Preview and execution compute the same review for a multi-entry call.
func TestEditPreviewDiffMatchesExecution(t *testing.T) {
	path := writeEditFile(t, "review.txt", "one\ntwo\nthree\n")
	args := editArgs(path, replace("one", "ONE"), replace("two", "two"), replace("three", "THREE"))
	preview := invokeCoding(t, Provider{}, "fs.edit.preview", args, nil)
	if preview.Error {
		t.Fatalf("preview=%#v", preview)
	}
	var review struct{ Path, Diff, SHA256 string }
	if err := json.Unmarshal(preview.Contents[0].JSON, &review); err != nil {
		t.Fatal(err)
	}
	commit := invokeCoding(t, Provider{}, "fs.edit", args, &runtime.ExpectedFile{Path: review.Path, SHA256: review.SHA256})
	if commit.Error || commit.Contents[0].Text != "Edited successfully.\nReplacements: 3" {
		t.Fatalf("commit=%#v", commit)
	}
	var details struct {
		EditReview struct{ Path, Diff, SHA256 string } `json:"editReview"`
	}
	if err := json.Unmarshal(commit.Details, &details); err != nil {
		t.Fatal(err)
	}
	if details.EditReview.Diff != review.Diff || details.EditReview.SHA256 != review.SHA256 {
		t.Fatalf("preview=%#v commit=%#v", review, details.EditReview)
	}
	hash := sha256.Sum256([]byte("one\ntwo\nthree\n"))
	if review.SHA256 != hex.EncodeToString(hash[:]) {
		t.Fatalf("preview hash=%q", review.SHA256)
	}
}

// Source: pi-base src/edit-core.ts resolveInsertedEnding; do not collapse distinct consumed endings.
func TestEditMixedSpanPreservesEachConsumedEnding(t *testing.T) {
	path := writeEditFile(t, "mixed.txt", "a\r\nb\nc\rd")
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, replace("a\nb\nc", "x\ny\nz")), nil)
	if result.Error || readEditFile(t, path) != "x\r\ny\nz\rd" {
		t.Fatalf("result=%#v bytes=%q", result, readEditFile(t, path))
	}
}
