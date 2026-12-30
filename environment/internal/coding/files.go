package coding

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/fengwk/kk-studio/environment/internal/coding/keylock"
	"github.com/fengwk/kk-studio/environment/internal/textcodec"
)

const (
	staleWriteReviewMessage = "File changed since review; nothing was written. Review a new change before approving it."
	// maxMutationFileBytes caps whole-file reads in fs.write and fs.edit, matching textcodec's
	// declared-encoding whole-file decode ceiling so oversized files cannot exhaust daemon memory.
	maxMutationFileBytes int64 = 64 << 20
)

type ExpectedFile struct {
	Path   string
	SHA256 string
}

// LossyDecode discloses that the original file could not be decoded losslessly and that the saved
// text still shows U+FFFD, so the approval diff cannot show the bytes the save rewrites.
type LossyDecode struct {
	Encoding         string `json:"encoding"`
	InvalidSequences int    `json:"invalidSequences"`
}

type WriteReview struct {
	Path        string       `json:"path"`
	Diff        string       `json:"diff"`
	SHA256      *string      `json:"sha256"`
	LossyDecode *LossyDecode `json:"lossyDecode,omitempty"`
	NewFile     bool         `json:"-"`
}

var pathLocks keylock.Locks

// sha256Hex returns the lower-case hex SHA-256 of data.
func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func lockPath(path string) func() {
	return pathLocks.Lock(path)
}

// PreviewWrite computes an approval preview without modifying the target.
func PreviewWrite(path, content string) (WriteReview, error) {
	resolved, err := resolveWritePath(path)
	if err != nil {
		return WriteReview{}, err
	}
	unlock := lockPath(resolved)
	defer unlock()
	source, _, err := openWriteTarget(resolved, nil)
	if err != nil {
		return WriteReview{}, err
	}
	if source != nil {
		defer source.Close()
	}
	pending, err := planWrite(resolved, content, nil, source)
	if err != nil {
		return WriteReview{}, err
	}
	return pending.review, nil
}

// rejectNonRegularInfo refuses an existing target that write and preview cannot replace.
func rejectNonRegularInfo(path string, info os.FileInfo) error {
	if info.Mode()&os.ModeSymlink != 0 {
		return rejectInput(fmt.Sprintf("path is a symbolic link: %s", path))
	}
	if info.IsDir() {
		return rejectInput(fmt.Sprintf("path is a directory: %s", path))
	}
	if !info.Mode().IsRegular() {
		return rejectInput(fmt.Sprintf("path is not a regular file: %s", path))
	}
	return nil
}

// pendingWrite is one validated write: the review it shows, the bytes it commits and whether the
// approval has to disclose a lossy decode.
type pendingWrite struct {
	review WriteReview
	bytes  []byte
}

// planWrite validates content against the current file and prepares the review and bytes of a
// write. Nothing is modified here.
func planWrite(path, content string, expected *ExpectedFile, source *os.File) (pendingWrite, error) {
	exists := source != nil
	var original, decoded []byte
	var existing *textcodec.Encoding
	replacements := 0
	if exists {
		var err error
		if original, err = readBoundedMutationFile(source, "write"); err != nil {
			return pendingWrite{}, err
		}
		if expected != nil && expected.SHA256 != sha256Hex(original) {
			return pendingWrite{}, rejectInput(staleWriteReviewMessage)
		}
		var enc textcodec.Encoding
		if decoded, enc, replacements, err = textcodec.Decode(path, original); err != nil {
			return pendingWrite{}, codecError(path, err, codecWrite)
		}
		existing = &enc
	}
	written, err := encodeWriteContent(path, existing, content)
	if err != nil {
		return pendingWrite{}, err
	}
	if exists && bytes.Equal(original, written.bytes) {
		return pendingWrite{}, rejectInput(unchangedFileMessage)
	}
	diff, err := numberedDiffWithBudget(string(decoded), written.text, maxReviewBytes)
	switch {
	case errors.Is(err, errDiffBudgetExceeded):
		return pendingWrite{}, reviewBudgetExceededError("write")
	case errors.Is(err, errUnchangedFile):
		switch {
		case !exists && len(written.bytes) == 0:
			diff = "(Create an empty file.)"
		case !exists:
			diff = "(Create a file containing only a byte order mark.)"
		case !existing.BOM && replacements == 0 && strings.HasPrefix(content, bomRequest):
			diff = "(Add a byte order mark; text is unchanged.)"
		default:
			diff = "(Rewrite file bytes; decoded text is unchanged.)"
		}
	case err != nil:
		return pendingWrite{}, err
	}
	review := WriteReview{Path: path, Diff: diff, NewFile: !exists}
	if exists {
		hashText := sha256Hex(original)
		review.SHA256 = &hashText
		review.LossyDecode = lossyDecode(*existing, replacements, written.text)
	}
	if err := checkReviewBudget("write", review); err != nil {
		return pendingWrite{}, err
	}
	return pendingWrite{review: review, bytes: written.bytes}, nil
}

// readBoundedMutationFile enforces both a Stat pre-check and a read-time limit so files that
// exceed maxMutationFileBytes (or grow after Stat) are rejected before reading unbounded bytes.
func readBoundedMutationFile(file *os.File, tool string) ([]byte, error) {
	var sizeHint int64
	if info, err := file.Stat(); err == nil {
		if info.Size() > maxMutationFileBytes {
			return nil, rejectInput(fmt.Sprintf("File exceeds the %d MiB size limit for %s; use a smaller file or modify it with bash.", maxMutationFileBytes/(1<<20), tool))
		}
		sizeHint = info.Size()
	}
	data, err := readBoundedStream(file, sizeHint, maxMutationFileBytes+1)
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxMutationFileBytes {
		return nil, rejectInput(fmt.Sprintf("File exceeds the %d MiB size limit for %s; use a smaller file or modify it with bash.", maxMutationFileBytes/(1<<20), tool))
	}
	return data, nil
}

// readBoundedStream reads up to limit bytes (when limit > 0), pre-sizing once from sizeHint
// without bytes.Buffer.ReadFrom's trailing MinRead doubling on EOF.
func readBoundedStream(r io.Reader, sizeHint, limit int64) ([]byte, error) {
	if limit > 0 {
		r = io.LimitReader(r, limit)
	}
	capacity := int64(512)
	if sizeHint > capacity {
		capacity = sizeHint + 1
	}
	if limit > 0 && capacity > limit {
		capacity = limit
	}
	buf := make([]byte, 0, int(capacity))
	for {
		if len(buf) == cap(buf) {
			if limit > 0 && int64(len(buf)) >= limit {
				return buf, nil
			}
			next := cap(buf) * 2
			if next < 512 {
				next = 512
			}
			if limit > 0 && int64(next) > limit {
				next = int(limit)
			}
			grown := make([]byte, len(buf), next)
			copy(grown, buf)
			buf = grown
		}
		n, err := r.Read(buf[len(buf):cap(buf)])
		buf = buf[:len(buf)+n]
		if err != nil {
			if errors.Is(err, io.EOF) {
				return buf, nil
			}
			return nil, err
		}
	}
}

func reviewBudgetExceededError(tool string) error {
	return rejectInput(fmt.Sprintf("Complete %s diff exceeds the review transport limit; split the change into several smaller %s calls.", tool, tool))
}

// checkReviewBudget refuses a review that cannot travel in one result frame, so the refusal happens
// before the target is touched.
func checkReviewBudget(tool string, review any) error {
	details := mustJSON(map[string]any{tool + "Review": review})
	if len(details) > maxReviewBytes {
		return reviewBudgetExceededError(tool)
	}
	return nil
}

// Write creates or rewrites a regular text file in place. expected, when present, binds the write
// to the exact file snapshot shown in an approval preview.
func Write(path, content string, expected *ExpectedFile) (WriteReview, error) {
	resolved, err := resolveWritePath(path)
	if err != nil {
		return WriteReview{}, err
	}
	unlock := lockPath(resolved)
	defer unlock()
	source, checked, err := openWriteTarget(resolved, expected)
	if err != nil {
		return WriteReview{}, err
	}
	if source != nil {
		defer source.Close() // Keep the checked file alive so its identity cannot be reused.
	}
	pending, err := planWrite(resolved, content, expected, source)
	if err != nil {
		return WriteReview{}, err
	}
	if err = os.MkdirAll(filepath.Dir(resolved), 0o755); err != nil {
		return WriteReview{}, err
	}
	if err = writeInPlace(resolved, pending.bytes, checked); err != nil {
		return WriteReview{}, err
	}
	return pending.review, nil
}

// openWriteTarget returns the checked source of an existing write, or nils for a new file.
func openWriteTarget(path string, expected *ExpectedFile) (*os.File, os.FileInfo, error) {
	info, err := mutationLstat(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, nil, err
	}
	if expected != nil && (expected.Path != path || (info == nil && expected.SHA256 != "")) {
		return nil, nil, rejectInput(staleWriteReviewMessage)
	}
	if info == nil {
		return nil, nil, nil
	}
	if err := rejectNonRegularInfo(path, info); err != nil {
		return nil, nil, err
	}
	file, err := openCheckedFile(path, os.O_RDONLY, info)
	if err != nil {
		return nil, nil, err
	}
	return file, info, nil
}

// openCheckedFile opens an existing file without truncating or following its last component.
// Only a handle to the same regular file that was checked may be read from or written to.
func openCheckedFile(path string, flags int, checked os.FileInfo) (*os.File, error) {
	file, err := os.OpenFile(path, flags|mutationOpenFlags, 0)
	if err != nil {
		if errors.Is(err, syscall.ELOOP) {
			return nil, rejectInput(staleWriteReviewMessage)
		}
		return nil, err
	}
	actual, err := file.Stat()
	if err == nil && (!actual.Mode().IsRegular() || !os.SameFile(checked, actual)) {
		err = rejectInput(staleWriteReviewMessage)
	}
	if err != nil {
		return nil, errors.Join(err, file.Close())
	}
	return file, nil
}

func resolveWritePath(path string) (string, error) {
	if !filepath.IsAbs(path) {
		return "", rejectInput("path must be absolute")
	}
	abs, err := filepath.Abs(filepath.Clean(path))
	if err != nil {
		return "", err
	}
	parent, err := filepath.EvalSymlinks(filepath.Dir(abs))
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return "", err
		}
		parent, err = resolveExistingParent(filepath.Dir(abs))
		if err != nil {
			return "", err
		}
	}
	return filepath.Join(parent, filepath.Base(abs)), nil
}

func resolveExistingParent(path string) (string, error) {
	missing := []string{}
	for {
		resolved, err := filepath.EvalSymlinks(path)
		if err == nil {
			for i := len(missing) - 1; i >= 0; i-- {
				resolved = filepath.Join(resolved, missing[i])
			}
			return resolved, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return "", err
		}
		parent := filepath.Dir(path)
		if parent == path {
			return "", err
		}
		missing = append(missing, filepath.Base(path))
		path = parent
	}
}

// writeInPlace writes data in place, so an existing file keeps its inode, owner, mode and hard
// links, and a new file is created exclusively with 0644 (the umask applies). The file is synced;
// a new file also syncs its parent directory. The write is not crash-atomic: a failed write leaves
// the truncated or partial file behind and is reported as such.
func writeInPlace(path string, data []byte, checked os.FileInfo) error {
	return writeInPlaceWithSync(path, data, checked, (*os.File).Sync)
}

func writeInPlaceWithSync(path string, data []byte, checked os.FileInfo, syncFile func(*os.File) error) error {
	var file *os.File
	var err error
	if checked == nil {
		file, err = os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	} else {
		file, err = openCheckedFile(path, os.O_WRONLY, checked)
	}
	if err != nil {
		return err
	}
	if checked != nil {
		if err = file.Truncate(0); err != nil {
			return errors.Join(err, file.Close())
		}
	}
	if _, err = file.Write(data); err != nil {
		return errors.Join(err, file.Close())
	}
	if err = syncFile(file); err != nil {
		return errors.Join(err, file.Close())
	}
	if err = file.Close(); err != nil {
		return err
	}
	if checked != nil {
		return nil
	}
	return syncParentDirectory(filepath.Dir(path))
}

// lossyDecode reports the honest approval disclosure: the original file decoded with replacements,
// the saved text still shows U+FFFD and it was encoded successfully.
func lossyDecode(existing textcodec.Encoding, replacements int, text string) *LossyDecode {
	if replacements == 0 || !strings.Contains(text, "\uFFFD") {
		return nil
	}
	return &LossyDecode{Encoding: existing.Name, InvalidSequences: replacements}
}

// lossyDecodeNote renders the model-facing line that discloses a lossy save.
func lossyDecodeNote(lossy *LossyDecode) string {
	sequences := fmt.Sprintf("%d byte sequences that are", lossy.InvalidSequences)
	if lossy.InvalidSequences == 1 {
		sequences = "1 byte sequence that is"
	}
	return fmt.Sprintf("Note: the original file contains %s not valid %s, shown as U+FFFD (�); those still present were saved as U+FFFD, so their original bytes are lost.",
		sequences, lossy.Encoding)
}
