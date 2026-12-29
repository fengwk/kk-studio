// Contract source: pi-base docs/tools/write.md; src/write-core.ts (KK additionally refuses symlinks and no-op writes).
package coding

import (
	"bytes"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	goruntime "runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// writeReviewJSON decodes the review an approval carries.
func writeReviewJSON(t *testing.T, data []byte) WriteReview {
	t.Helper()
	var review WriteReview
	if err := json.Unmarshal(data, &review); err != nil {
		t.Fatal(err)
	}
	return review
}

// An in-place write keeps the inode, the mode and every hard link of the file.
func TestWriteCommitsInPlace(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "linked.txt")
	if err := os.WriteFile(path, []byte("alpha\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	alias := filepath.Join(dir, "alias.txt")
	if err := os.Link(path, alias); err != nil {
		t.Skipf("hard links unavailable: %v", err)
	}
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = Write(path, "beta\n", nil); err != nil {
		t.Fatalf("write: %v", err)
	}
	after, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if !os.SameFile(before, after) {
		t.Fatal("the in-place write replaced the file instead of rewriting it")
	}
	if after.Mode().Perm() != before.Mode().Perm() {
		t.Fatalf("mode changed from %#o to %#o", before.Mode().Perm(), after.Mode().Perm())
	}
	linked, err := os.ReadFile(alias)
	if err != nil || string(linked) != "beta\n" {
		t.Fatalf("hard link contents=%q err=%v", linked, err)
	}
}

// A writable file in a read-only directory can be rewritten in place, by write and by edit.
func TestWriteAndEditSucceedInReadOnlyDirectory(t *testing.T) {
	if goruntime.GOOS == "windows" {
		t.Skip("POSIX directory permissions are required")
	}
	dir := filepath.Join(t.TempDir(), "ro")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "file.txt")
	if err := os.WriteFile(path, []byte("alpha\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(dir, 0o555); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(dir, 0o755)
	if _, err := Write(path, "beta\n", nil); err != nil {
		t.Fatalf("write: %v", err)
	}
	if data, err := os.ReadFile(path); err != nil || string(data) != "beta\n" {
		t.Fatalf("contents=%q err=%v", data, err)
	}
	result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, replace("beta", "gamma")), nil)
	if result.Error {
		t.Fatalf("edit failed: %#v", result)
	}
	if data, err := os.ReadFile(path); err != nil || string(data) != "gamma\n" {
		t.Fatalf("edited contents=%q err=%v", data, err)
	}
}

// Creating a new file never replaces a path that exists.
func TestWriteCreatesNewFileExclusively(t *testing.T) {
	path := filepath.Join(t.TempDir(), "existing.txt")
	if err := os.WriteFile(path, []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := writeInPlace(path, []byte("clobber"), nil); !errors.Is(err, os.ErrExist) {
		t.Fatalf("exclusive create error=%v", err)
	}
	if data, err := os.ReadFile(path); err != nil || string(data) != "keep" {
		t.Fatalf("contents=%q err=%v", data, err)
	}
}

// A leading U+FEFF asks write for a byte order mark: a UTF-16 or UTF-32 declaration writes the
// requested order, a legacy declaration is refused, and the request itself is never content.
func TestWriteBOMRequest(t *testing.T) {
	dir := t.TempDir()
	utf16Path := filepath.Join(dir, "utf16.xml")
	if _, err := Write(utf16Path, "\uFEFF<?xml version=\"1.0\" encoding=\"UTF-16\"?><r>中</r>", nil); err != nil {
		t.Fatalf("UTF-16 request: %v", err)
	}
	if data := mustRead(t, utf16Path); !bytes.HasPrefix(data, []byte{0xff, 0xfe}) {
		t.Fatalf("UTF-16 bytes=%x", data)
	}
	read := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": utf16Path}, nil)
	if read.Error || !strings.Contains(read.Contents[0].Text, "encoding: UTF-16LE\n") || !strings.Contains(read.Contents[0].Text, "中") {
		t.Fatalf("read=%#v", read)
	}
	bePath := filepath.Join(dir, "utf16be.xml")
	if _, err := Write(bePath, "\uFEFF<?xml version=\"1.0\" encoding=\"UTF-16BE\"?><r/>", nil); err != nil {
		t.Fatalf("UTF-16BE request: %v", err)
	}
	if data := mustRead(t, bePath); !bytes.HasPrefix(data, []byte{0xfe, 0xff}) {
		t.Fatalf("UTF-16BE bytes=%x", data)
	}
	if read := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": bePath}, nil); read.Error || !strings.Contains(read.Contents[0].Text, "encoding: UTF-16BE\n") || !strings.Contains(read.Contents[0].Text, "<r/>") {
		t.Fatalf("UTF-16BE read=%#v", read)
	}
	utf32Path := filepath.Join(dir, "utf32.xml")
	if _, err := Write(utf32Path, "\uFEFF<?xml encoding=\"UTF-32\"?><r/>", nil); err != nil {
		t.Fatalf("UTF-32 request: %v", err)
	}
	if data := mustRead(t, utf32Path); !bytes.HasPrefix(data, []byte{0xff, 0xfe, 0, 0}) {
		t.Fatalf("UTF-32 bytes=%x", data)
	}
	if read := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": utf32Path}, nil); read.Error || !strings.Contains(read.Contents[0].Text, "encoding: UTF-32LE\n") || !strings.Contains(read.Contents[0].Text, "<r/>") {
		t.Fatalf("UTF-32 read=%#v", read)
	}
	utf8Path := filepath.Join(dir, "utf8.txt")
	if _, err := Write(utf8Path, "\uFEFFplain", nil); err != nil {
		t.Fatalf("UTF-8 request: %v", err)
	}
	if data := mustRead(t, utf8Path); string(data) != "\xef\xbb\xbfplain" {
		t.Fatalf("UTF-8 bytes=%x", data)
	}
	// Without the request a UTF-16 declaration cannot be backed and nothing is created.
	plain := filepath.Join(dir, "plain.xml")
	if _, err := Write(plain, `<?xml version="1.0" encoding="UTF-16LE"?><r/>`, nil); err == nil || !strings.Contains(err.Error(), "Start the content with U+FEFF to write it with a byte order mark") {
		t.Fatalf("missing request err=%v", err)
	}
	if _, err := os.Stat(plain); !os.IsNotExist(err) {
		t.Fatalf("refused write created the file: %v", err)
	}
	// A legacy encoding has no byte order mark.
	gbk := filepath.Join(dir, "gbk.xml")
	if _, err := Write(gbk, "\uFEFF<?xml encoding=\"GBK\"?><r/>", nil); err == nil || !strings.Contains(err.Error(), "has no byte order mark") {
		t.Fatalf("legacy request err=%v", err)
	}
	if _, err := os.Stat(gbk); !os.IsNotExist(err) {
		t.Fatalf("refused write created the file: %v", err)
	}
}

// An existing BOM file keeps its encoding and never gains a second byte order mark.
func TestWriteBOMRequestOnExistingBOMFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "bom.txt")
	if err := os.WriteFile(path, []byte("\xef\xbb\xbfold\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Write(path, "\uFEFFnew\n", nil); err != nil {
		t.Fatal(err)
	}
	if data := mustRead(t, path); string(data) != "\xef\xbb\xbfnew\n" {
		t.Fatalf("bytes=%x", data)
	}
}

// Preview and commit disclose a lossy decode: the approval cannot show the bytes the save rewrites.
func TestWriteDisclosesLossyDecode(t *testing.T) {
	path := filepath.Join(t.TempDir(), "lossy.txt")
	if err := os.WriteFile(path, []byte("bad: \xff\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	preview := invokeCoding(t, Provider{}, "fs.write.preview", map[string]any{"path": path, "content": "bad: \ufffd!\n"}, nil)
	if preview.Error {
		t.Fatalf("preview=%#v", preview)
	}
	pending := writeReviewJSON(t, preview.Contents[0].JSON)
	if pending.LossyDecode == nil || pending.LossyDecode.Encoding != "UTF-8" || pending.LossyDecode.InvalidSequences != 1 {
		t.Fatalf("preview review=%#v", pending)
	}
	result := invokeCoding(t, Provider{}, "fs.write", map[string]any{"path": path, "content": "bad: \ufffd!\n"}, nil)
	if result.Error {
		t.Fatalf("write=%#v", result)
	}
	note := "Note: the original file contains 1 byte sequence that is not valid UTF-8, shown as U+FFFD (�); those still present were saved as U+FFFD, so their original bytes are lost."
	if !strings.Contains(result.Contents[0].Text, note) {
		t.Fatalf("text=%q", result.Contents[0].Text)
	}
	var details struct {
		WriteReview WriteReview `json:"writeReview"`
	}
	if err := json.Unmarshal(result.Details, &details); err != nil {
		t.Fatal(err)
	}
	if details.WriteReview.LossyDecode == nil || details.WriteReview.LossyDecode.InvalidSequences != 1 {
		t.Fatalf("details=%s", result.Details)
	}
	if data := mustRead(t, path); string(data) != "bad: \xef\xbf\xbd!\n" {
		t.Fatalf("bytes=%x", data)
	}
}

func TestWriteReviewsExistenceAndRawBytes(t *testing.T) {
	for _, tc := range []struct {
		name, before, content, after, diff string
		exists, lossy                      bool
	}{
		{name: "empty", diff: "Create an empty file"},
		{name: "BOM only file", content: "\ufeff", after: "\ufeff", diff: "only a byte order mark"},
		{name: "add BOM", before: "same\n", content: "\ufeffsame\n", after: "\ufeffsame\n", diff: "Add a byte order mark", exists: true},
		{name: "lossy bytes", before: "bad: \xff\n", content: "bad: \ufffd\n", after: "bad: \ufffd\n", diff: "decoded text is unchanged", exists: true, lossy: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "file.txt")
			if tc.exists {
				if err := os.WriteFile(path, []byte(tc.before), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			args := map[string]any{"path": path, "content": tc.content}
			preview := invokeCoding(t, Provider{}, "fs.write.preview", args, nil)
			if preview.Error {
				t.Fatalf("preview=%#v", preview)
			}
			review := writeReviewJSON(t, preview.Contents[0].JSON)
			if !strings.Contains(review.Diff, tc.diff) || (review.LossyDecode != nil) != tc.lossy {
				t.Fatalf("review=%+v", review)
			}
			var expected *runtime.ExpectedFile
			if tc.exists {
				if review.SHA256 == nil || *review.SHA256 != sha256Hex([]byte(tc.before)) || string(mustRead(t, path)) != tc.before {
					t.Fatalf("preview did not retain the original bytes and hash: %+v", review)
				}
				expected = &runtime.ExpectedFile{Path: review.Path, SHA256: *review.SHA256}
			} else if _, err := os.Stat(path); review.SHA256 != nil || !os.IsNotExist(err) {
				t.Fatalf("preview must not create the file: review=%+v stat=%v", review, err)
			}
			result := invokeCoding(t, Provider{}, "fs.write", args, expected)
			if result.Error || string(mustRead(t, path)) != tc.after {
				t.Fatalf("write=%#v, want bytes %x", result, tc.after)
			}
			for _, capability := range []string{"fs.write.preview", "fs.write"} {
				result = invokeCoding(t, Provider{}, capability, args, nil)
				if !result.Error || !strings.Contains(result.Contents[0].Text, unchangedFileMessage) || !strings.Contains(result.Contents[0].Text, "The tool was not executed.") || !strings.Contains(string(result.Details), `"code":"INVALID_ARGUMENT"`) {
					t.Fatalf("%s accepted identical bytes: %#v", capability, result)
				}
			}
		})
	}
}

// A new file never carries the disclosure, and a lossless write never carries it either.
func TestWriteOmitsLossyDecodeWithoutLoss(t *testing.T) {
	dir := t.TempDir()
	created := invokeCoding(t, Provider{}, "fs.write.preview", map[string]any{"path": filepath.Join(dir, "new.txt"), "content": "bad: \ufffd\n"}, nil)
	if created.Error || strings.Contains(string(created.Contents[0].JSON), "lossyDecode") {
		t.Fatalf("new file review=%s", created.Contents[0].JSON)
	}
	path := filepath.Join(dir, "clean.txt")
	if err := os.WriteFile(path, []byte("clean\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	clean := invokeCoding(t, Provider{}, "fs.write.preview", map[string]any{"path": path, "content": "changed\n"}, nil)
	if clean.Error || strings.Contains(string(clean.Contents[0].JSON), "lossyDecode") {
		t.Fatalf("lossless review=%s", clean.Contents[0].JSON)
	}
}

// A GBK file whose characters are also valid UTF-8 keeps working across write, read, write
// and edit.
func TestWriteGBKTextThatIsValidUTF8RoundTrips(t *testing.T) {
	path := filepath.Join(t.TempDir(), "a.xml")
	first := "<?xml version=\"1.0\" encoding=\"GBK\"?>\n<name>茅</name>\n"
	if _, err := Write(path, first, nil); err != nil {
		t.Fatalf("write: %v", err)
	}
	if data := mustRead(t, path); !bytes.Equal(data, declaredBytes(t, "GBK", first)) {
		t.Fatalf("bytes=%x want=%x", data, declaredBytes(t, "GBK", first))
	}
	read := invokeCoding(t, Provider{}, "fs.read", map[string]any{"path": path}, nil)
	if read.Error || !strings.Contains(read.Contents[0].Text, "茅") || !strings.Contains(read.Contents[0].Text, "encoding: GBK\n") {
		t.Fatalf("read=%#v", read)
	}
	second := "<?xml version=\"1.0\" encoding=\"GBK\"?>\n<name>茅2</name>\n"
	if _, err := Write(path, second, nil); err != nil {
		t.Fatalf("second write: %v", err)
	}
	if data := mustRead(t, path); !bytes.Equal(data, declaredBytes(t, "GBK", second)) {
		t.Fatalf("bytes=%x want=%x", data, declaredBytes(t, "GBK", second))
	}
	if result := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, replace("茅2", "茅3")), nil); result.Error {
		t.Fatalf("edit=%#v", result)
	}
	third := "<?xml version=\"1.0\" encoding=\"GBK\"?>\n<name>茅3</name>\n"
	if data := mustRead(t, path); !bytes.Equal(data, declaredBytes(t, "GBK", third)) {
		t.Fatalf("bytes=%x want=%x", data, declaredBytes(t, "GBK", third))
	}
}

// Source: pi-base docs/tools/write.md and edit.md, file-change queue semantics.
// Independent calls observe prior success; a later rejection does not roll it back.
func TestWriteThenEditCallsUseCommittedContent(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sequence.txt")
	created := invokeCoding(t, Provider{}, "fs.write", map[string]any{"path": path, "content": "alpha\r\n"}, nil)
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		t.Fatal(err)
	}
	if created.Error || created.Contents[0].Text != "Created "+resolved+" successfully." {
		t.Fatalf("create=%#v", created)
	}
	edited := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, replace("alpha\n", "beta\n")), nil)
	if edited.Error || edited.Contents[0].Text != "Edited successfully.\nReplacements: 1" || string(mustRead(t, path)) != "beta\r\n" {
		t.Fatalf("edit=%#v", edited)
	}
	unchanged := invokeCoding(t, Provider{}, "fs.edit", editArgs(path, replace("beta", "beta")), nil)
	want := "No changes to apply: the edits would not change the file." + editRejectedTail
	if !unchanged.Error || unchanged.Contents[0].Text != want || string(mustRead(t, path)) != "beta\r\n" {
		t.Fatalf("no-op=%#v", unchanged)
	}
}
