package coding

import (
	"container/heap"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strings"

	imagescaler "github.com/fengwk/kk-studio/environment/internal/coding/image"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

const (
	readDirectoryBatchSize = 256
	// defaultMediaReadLimit caps direct non-image media reads when no per-call output budget is set.
	defaultMediaReadLimit int64 = 100 << 20
)

// Directory listing budgets are package vars so tests can verify boundary rejections cleanly.
var (
	maxReadDirectoryEntries   = 200_000
	maxReadDirectoryNameBytes = int64(16 << 20)
)

// lspStatusFunc reports the language the optional fs.read header names for a file.
type lspStatusFunc func(file string) (language string, available bool)

func (p Provider) readCapability(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	args, err := decodeReadArguments(call)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if err := ctx.Err(); err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	release, err := p.acquireReadPath(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	defer release()
	args.Path, err = resolveExistingPath(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}

	checked, err := statReadPath(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if !checked.IsDir() && !checked.Mode().IsRegular() {
		return errorResult(call.InvocationID, rejectInput("path is not a regular file")), nil
	}
	flags := readOpenFlags
	if checked.IsDir() {
		flags = readDirOpenFlags
	}
	file, err := os.OpenFile(args.Path, os.O_RDONLY|flags, 0)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	opened, err := verifyReadHandle(file, checked)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if opened.IsDir() {
		return readDirectory(ctx, call, args, file)
	}
	return readFile(ctx, call, args, file, opened.Size(), p.LSPStatus)
}

// verifyReadHandle checks the opened object's type and identity before any content is read.
// On failure it closes the handle; on success the reader takes ownership.
func verifyReadHandle(file *os.File, checked os.FileInfo) (os.FileInfo, error) {
	opened, err := file.Stat()
	if err == nil {
		switch {
		case checked.IsDir() && !opened.IsDir():
			err = rejectInput("path is not a directory")
		case !checked.IsDir() && !opened.Mode().IsRegular():
			err = rejectInput("path is not a regular file")
		case !os.SameFile(checked, opened):
			err = rejectInput("path changed before it could be read")
		}
	}
	if err != nil {
		return nil, errors.Join(err, file.Close())
	}
	return opened, nil
}

// acquireReadPath checks both the original path (so a replaced managed file
// cannot bypass the lease) and aliases that resolve to a managed file.
func (p Provider) acquireReadPath(path string) (func(), error) {
	if p.Temp == nil {
		return func() {}, nil
	}
	release, err := p.Temp.AcquirePath(path)
	if err != nil {
		return nil, err
	}
	resolved, err := resolveExistingPath(path)
	if err != nil {
		release()
		return nil, err
	}
	if resolved == filepath.Clean(path) {
		return release, nil
	}
	aliasRelease, err := p.Temp.AcquirePath(resolved)
	if err != nil {
		release()
		return nil, err
	}
	return func() { aliasRelease(); release() }, nil
}

// decodeReadArguments decodes fs.read arguments and fills omitted window options; range limits
// and their error text live in normalizeWindowOptions.
func decodeReadArguments(call runtime.CapabilityCall) (arguments, error) {
	args, err := decodeArguments(call)
	if err != nil {
		return args, err
	}
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(call.Arguments, &raw); err != nil {
		return args, rejectInput("invalid arguments")
	}
	if _, exists := raw["offset"]; !exists {
		args.Offset = 1
	}
	if _, exists := raw["limit"]; !exists {
		args.Limit = DefaultReadLimit
	}
	if column, exists := raw["column_offset"]; !exists || string(column) == "null" {
		args.ColumnOffset = 1
	}
	if _, err := normalizeWindowOptions(WindowOptions{Offset: args.Offset, Limit: args.Limit, ColumnOffset: args.ColumnOffset}); err != nil {
		return args, rejectInput(err.Error())
	}
	return args, nil
}

// readDirectory renders one page of a directory listing in deterministic lexicographic order,
// streaming ReadDir batches and capping both total entries and buffered entry-name memory.
func readDirectory(ctx context.Context, call runtime.CapabilityCall, args arguments, dir *os.File) (runtime.CapabilityResult, error) {
	defer dir.Close()

	windowCap := 0
	if args.Offset <= maxReadDirectoryEntries {
		end := int64(args.Offset-1) + int64(args.Limit)
		if end > int64(maxReadDirectoryEntries) {
			end = int64(maxReadDirectoryEntries)
		}
		windowCap = int(end)
	}

	var window maxStringHeap
	var windowBytes int64
	total := 0
	for {
		if ctxErr := ctx.Err(); ctxErr != nil {
			return errorResult(call.InvocationID, ctxErr), nil
		}
		entries, readErr := dir.ReadDir(readDirectoryBatchSize)
		for _, entry := range entries {
			total++
			if total > maxReadDirectoryEntries {
				return errorResult(call.InvocationID, rejectInput(fmt.Sprintf("Directory exceeds the %d-entry listing limit for fs.read; use find or bash with a narrower filter.", maxReadDirectoryEntries))), nil
			}
			if windowCap == 0 {
				continue
			}
			name := entry.Name()
			if entry.IsDir() {
				name += "/"
			}
			if len(window) < windowCap {
				windowBytes += int64(len(name))
				if windowBytes > maxReadDirectoryNameBytes {
					return errorResult(call.InvocationID, rejectInput(fmt.Sprintf("Directory listing exceeds the %d MiB entry-name memory limit for fs.read; use find or bash with a narrower filter.", maxReadDirectoryNameBytes/(1<<20)))), nil
				}
				heap.Push(&window, name)
			} else if name < window[0] {
				windowBytes += int64(len(name)) - int64(len(window[0]))
				if windowBytes > maxReadDirectoryNameBytes {
					return errorResult(call.InvocationID, rejectInput(fmt.Sprintf("Directory listing exceeds the %d MiB entry-name memory limit for fs.read; use find or bash with a narrower filter.", maxReadDirectoryNameBytes/(1<<20)))), nil
				}
				window[0] = name
				heap.Fix(&window, 0)
			}
		}
		if errors.Is(readErr, io.EOF) {
			break
		}
		if readErr != nil {
			return errorResult(call.InvocationID, readErr), nil
		}
	}

	names := []string(window)
	sort.Strings(names)
	prefix := fmt.Sprintf("path: %s\nkind: directory\n", filepath.ToSlash(args.Path))
	var listing string
	if args.Offset > total {
		listing = prefix + fmt.Sprintf("\n[Showing 0 entries of %d.]", total)
	} else {
		page, actualEnd, err := directoryPageWithTotal(names, total, args.Offset, args.Limit, len(prefix))
		if err != nil {
			return errorResult(call.InvocationID, err), nil
		}
		listing = prefix + "\n" + strings.Join(page, "\n")
		if actualEnd < total {
			listing += "\n\n" + directoryContinuation(args.Offset, actualEnd, total)
		}
	}
	result := textResult(call.InvocationID, listing)
	result.Details = mustJSON(map[string]string{"kind": "directory"})
	return result, nil
}

// maxStringHeap keeps the lexicographically smallest K directory entry names in O(K) memory.
type maxStringHeap []string

func (h maxStringHeap) Len() int           { return len(h) }
func (h maxStringHeap) Less(i, j int) bool { return h[i] > h[j] }
func (h maxStringHeap) Swap(i, j int)      { h[i], h[j] = h[j], h[i] }
func (h *maxStringHeap) Push(x any)        { *h = append(*h, x.(string)) }
func (h *maxStringHeap) Pop() any {
	old := *h
	n := len(old)
	item := old[n-1]
	*h = old[:n-1]
	return item
}

func directoryPageWithTotal(names []string, total, offset, limit, prefixBytes int) ([]string, int, error) {
	start := offset - 1
	end := min(len(names), start+limit)
	page := make([]string, 0, max(0, end-start))
	actualEnd := start
	entriesBytes := 0
	for index := start; index < end; index++ {
		candidateEnd := index + 1
		entryBytes := 1 + len(names[index])
		candidateBytes := prefixBytes + entriesBytes + entryBytes
		if candidateEnd < total {
			candidateBytes += 2 + len(directoryContinuation(offset, candidateEnd, total))
		}
		if candidateBytes > maxDirectoryResponseBytes {
			if index == start {
				return nil, start, rejectInput(fmt.Sprintf("directory read response exceeds %d bytes on first entry: %d bytes", maxDirectoryResponseBytes, candidateBytes))
			}
			break
		}
		entriesBytes += entryBytes
		page = append(page, names[index])
		actualEnd = candidateEnd
	}
	return page, actualEnd, nil
}

// directoryContinuation renders the notice that more entries follow the page.
func directoryContinuation(offset, shownEnd, total int) string {
	return fmt.Sprintf("[Showing entries %d-%d of %d. Next: offset=%d.]", offset, shownEnd, total, shownEnd+1)
}

// readFile dispatches a regular file to its image, other-media or text reader.
func readFile(ctx context.Context, call runtime.CapabilityCall, args arguments, file *os.File, size int64, lspStatus lspStatusFunc) (runtime.CapabilityResult, error) {
	probe, err := probeMedia(file)
	if err != nil {
		file.Close()
		return errorResult(call.InvocationID, err), nil
	}
	imageType := DetectImageType(probe)
	mediaType := DetectMediaType(probe)
	if imageType != "" {
		tier, tierErr := parseImageTier(call.ImageInputTier)
		if tierErr != nil {
			file.Close()
			return errorResult(call.InvocationID, tierErr), nil
		}
		if size > imagescaler.MaxInputBytes {
			file.Close()
			return imageInputLimitError(call, size), nil
		}
		if tier == imagescaler.Original && exceedsReadOutputLimit(call, size) {
			file.Close()
			return readOutputLimitError(call, size), nil
		}
		// The file can grow after Stat, so bound the read itself as well.
		readLimit := imagescaler.MaxInputBytes + 1
		if tier == imagescaler.Original && call.MaxOutputBytes > 0 && call.MaxOutputBytes < imagescaler.MaxInputBytes {
			readLimit = call.MaxOutputBytes + 1
		}
		data, err := readAllAndClose(file, size, readLimit)
		if err != nil {
			return errorResult(call.InvocationID, err), nil
		}
		if actualSize := int64(len(data)); actualSize > imagescaler.MaxInputBytes {
			return imageInputLimitError(call, actualSize), nil
		} else if tier == imagescaler.Original && exceedsReadOutputLimit(call, actualSize) {
			return readOutputLimitError(call, actualSize), nil
		}
		return readImage(ctx, call, imageType, tier, data)
	}
	if mediaType != "" && exceedsReadOutputLimit(call, size) {
		file.Close()
		return readOutputLimitError(call, size), nil
	}
	if mediaType != "" {
		// The file can grow after Stat, so bound the read by the tool output budget + 1 byte.
		data, err := readAllAndClose(file, size, mediaReadLimit(call))
		if err != nil {
			return errorResult(call.InvocationID, err), nil
		}
		if actualSize := int64(len(data)); exceedsReadOutputLimit(call, actualSize) {
			return readOutputLimitError(call, actualSize), nil
		} else if call.MaxOutputBytes <= 0 && actualSize > defaultMediaReadLimit {
			return errorResult(call.InvocationID, rejectInput(fmt.Sprintf("File exceeds the %d MiB media read limit.", defaultMediaReadLimit/(1<<20)))), nil
		}
		return readMedia(call, args.Path, mediaType, data)
	}
	return readText(file, call, args, lspStatus)
}

// probeMedia reads the leading bytes that identify a file's media type.
func probeMedia(file *os.File) ([]byte, error) {
	probe := make([]byte, 12)
	n, err := io.ReadFull(file, probe)
	if err != nil && !errors.Is(err, io.EOF) && !errors.Is(err, io.ErrUnexpectedEOF) {
		return nil, err
	}
	return probe[:n], nil
}

func exceedsReadOutputLimit(call runtime.CapabilityCall, size int64) bool {
	return call.MaxOutputBytes > 0 && size > call.MaxOutputBytes
}

func mediaReadLimit(call runtime.CapabilityCall) int64 {
	if call.MaxOutputBytes <= 0 {
		return defaultMediaReadLimit + 1
	}
	if call.MaxOutputBytes == math.MaxInt64 {
		return math.MaxInt64
	}
	return call.MaxOutputBytes + 1
}

func readOutputLimitError(call runtime.CapabilityCall, size int64) runtime.CapabilityResult {
	message := fmt.Sprintf("File is %s MiB, which exceeds the tool output size limit of %d MiB. The file was not read. Use a smaller file, for example by converting or splitting it with bash, or ask the user to raise the limit in system settings.", formatMiB(size, call.MaxOutputBytes), call.MaxOutputBytes/(1<<20))
	return codedErrorResult(call.InvocationID, "INVALID_ARGUMENT", message)
}

func imageInputLimitError(call runtime.CapabilityCall, size int64) runtime.CapabilityResult {
	message := fmt.Sprintf("Image is %s MiB, which exceeds the fs.read image input byte limit of %d MiB. The image was not decoded.", formatMiB(size, imagescaler.MaxInputBytes), imagescaler.MaxInputBytes/(1<<20))
	return codedErrorResult(call.InvocationID, "INVALID_ARGUMENT", message)
}

// readAllAndClose rewinds the file and reads up to limit bytes (zero means no limit).
func readAllAndClose(file *os.File, sizeHint, limit int64) ([]byte, error) {
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		file.Close()
		return nil, err
	}
	data, readErr := readBoundedStream(file, sizeHint, limit)
	closeErr := file.Close()
	if readErr != nil {
		return nil, readErr
	}
	if closeErr != nil {
		return nil, closeErr
	}
	return data, nil
}

// readImage scales one image to the requested input tier.
func readImage(ctx context.Context, call runtime.CapabilityCall, imageType string, tier imagescaler.Tier, data []byte) (runtime.CapabilityResult, error) {
	result, err := imagescaler.ScaleContext(ctx, imageType, data, tier, call.MaxOutputBytes)
	if err != nil {
		var limit *imagescaler.OutputLimitError
		switch {
		case errors.Is(err, context.Canceled), errors.Is(err, context.DeadlineExceeded):
			return errorResult(call.InvocationID, err), nil
		case errors.As(err, &limit):
			return readOutputLimitError(call, limit.ActualBytes), nil
		default:
			return errorResult(call.InvocationID, rejectInput(err.Error())), nil
		}
	}
	content := runtime.ResultContent{Type: "binary", Bytes: result.Bytes, MediaType: result.MediaType, Size: int64(len(result.Bytes))}
	details := map[string]int{"originalWidth": result.OriginalWidth, "originalHeight": result.OriginalHeight, "displayWidth": result.DisplayWidth, "displayHeight": result.DisplayHeight}
	return runtime.CapabilityResult{CallID: call.InvocationID, Details: mustJSON(map[string]any{"image": details}), Contents: []runtime.ResultContent{content}}, nil
}

// readMedia returns one non-image media file unchanged.
func readMedia(call runtime.CapabilityCall, path, mediaType string, data []byte) (runtime.CapabilityResult, error) {
	name := filepath.Base(path)
	content := runtime.ResultContent{Type: "binary", Bytes: data, MediaType: mediaType, Name: &name, Size: int64(len(data))}
	return runtime.CapabilityResult{CallID: call.InvocationID, Contents: []runtime.ResultContent{content}}, nil
}

// readText returns one window of a text file and, when the caller supplies lspStatus, the
// language a configured server would handle the file with.
func readText(file *os.File, call runtime.CapabilityCall, args arguments, lspStatus lspStatusFunc) (runtime.CapabilityResult, error) {
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		file.Close()
		return errorResult(call.InvocationID, err), nil
	}
	window, readErr := ReadTextWindowReader(file, WindowOptions{Path: args.Path, Offset: args.Offset, Limit: args.Limit, ColumnOffset: args.ColumnOffset})
	closeErr := file.Close()
	if readErr != nil {
		var typed *toolError
		if errors.As(readErr, &typed) {
			return errorResult(call.InvocationID, readErr), nil
		}
		return errorResult(call.InvocationID, rejectInput(readErr.Error())), nil
	}
	if closeErr != nil {
		return errorResult(call.InvocationID, closeErr), nil
	}
	if lspStatus != nil {
		language, available := lspStatus(args.Path)
		if available && language != "" {
			window.LSPStatus = "supported (" + language + ")"
		}
	}
	return textResult(call.InvocationID, formatTextWindow(args.Path, window)), nil
}
