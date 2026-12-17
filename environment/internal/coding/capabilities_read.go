package coding

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"

	imagescaler "github.com/fengwk/kk-studio/environment/internal/coding/image"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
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

	info, err := os.Stat(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	if info.IsDir() {
		return readDirectory(call, args)
	}
	if !info.Mode().IsRegular() {
		return errorResult(call.InvocationID, failRun("path is not a regular file", "INVALID_ARGUMENT")), nil
	}
	return readFile(ctx, call, args, info.Size(), p.LSPStatus)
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

// decodeReadArguments decodes the fs.read arguments and applies the defaults and range limits
// that read enforces on top of the shared argument shape.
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
	if args.Offset < 1 || args.Offset > 2147483647 {
		return args, rejectInput("offset must be a positive integer")
	}
	if args.Limit < 1 || args.Limit > MaxReadLimit {
		return args, rejectInput("limit must be a positive integer no greater than 2000")
	}
	if column, exists := raw["column_offset"]; exists && string(column) != "null" {
		if err := json.Unmarshal(column, &args.ColumnOffset); err != nil || args.ColumnOffset < 1 {
			return args, rejectInput("column_offset must be a positive integer")
		}
	} else {
		args.ColumnOffset = 1
	}
	return args, nil
}

// readDirectory renders one page of a directory listing, bounded by maxDirectoryResponseBytes.
func readDirectory(call runtime.CapabilityCall, args arguments) (runtime.CapabilityResult, error) {
	entries, err := os.ReadDir(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	var names []string
	for _, entry := range entries {
		name := entry.Name()
		if entry.IsDir() {
			name += "/"
		}
		names = append(names, name)
	}
	sort.Strings(names)
	prefix := fmt.Sprintf("path: %s\nkind: directory\n", filepath.ToSlash(args.Path))
	var listing string
	if args.Offset > len(names) {
		listing = prefix + fmt.Sprintf("\n[Showing 0 entries of %d.]", len(names))
	} else {
		page, actualEnd, err := directoryPage(names, args.Offset, args.Limit, len(prefix))
		if err != nil {
			return errorResult(call.InvocationID, err), nil
		}
		listing = prefix + "\n" + strings.Join(page, "\n")
		if actualEnd < len(names) {
			listing += "\n\n" + directoryContinuation(args.Offset, actualEnd, len(names))
		}
	}
	result := textResult(call.InvocationID, listing)
	result.Details = mustJSON(map[string]string{"kind": "directory"})
	return result, nil
}

// directoryPage collects the entries that fit in one response and reports the last entry shown.
// An entry that overflows the bound on its own is an error, not a silently empty page.
func directoryPage(names []string, offset, limit, prefixBytes int) ([]string, int, error) {
	start := offset - 1
	end := min(len(names), start+limit)
	page := make([]string, 0, end-start)
	actualEnd := start
	entriesBytes := 0
	for index := start; index < end; index++ {
		candidateEnd := index + 1
		entryBytes := 1 + len(names[index])
		candidateBytes := prefixBytes + entriesBytes + entryBytes
		if candidateEnd < len(names) {
			candidateBytes += 2 + len(directoryContinuation(offset, candidateEnd, len(names)))
		}
		if candidateBytes > maxDirectoryResponseBytes {
			if index == start {
				return nil, start, fmt.Errorf("directory read response exceeds %d bytes on first entry: %d bytes", maxDirectoryResponseBytes, candidateBytes)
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
	return fmt.Sprintf("[Showing entries %d-%d of %d. Re-run read with offset=%d to continue.]", offset, shownEnd, total, shownEnd+1)
}

// readFile dispatches a regular file to its image, other-media or text reader.
func readFile(ctx context.Context, call runtime.CapabilityCall, args arguments, size int64, lspStatus lspStatusFunc) (runtime.CapabilityResult, error) {
	file, err := os.Open(args.Path)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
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
		data, err := readAllAndClose(file, imagescaler.MaxInputBytes+1)
		if err != nil {
			return errorResult(call.InvocationID, err), nil
		}
		if size := int64(len(data)); size > imagescaler.MaxInputBytes {
			return imageInputLimitError(call, size), nil
		}
		return readImage(ctx, call, imageType, tier, data)
	}
	if mediaType != "" && exceedsReadOutputLimit(call, size) {
		file.Close()
		return readOutputLimitError(call, size), nil
	}
	if mediaType != "" {
		data, err := readAllAndClose(file, 0)
		if err != nil {
			return errorResult(call.InvocationID, err), nil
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

func readOutputLimitError(call runtime.CapabilityCall, size int64) runtime.CapabilityResult {
	message := fmt.Sprintf("File is %s MiB, which exceeds the tool output size limit of %d MiB. The file was not read. Use a smaller file, for example by converting or splitting it with bash, or ask the user to raise the limit in system settings.", formatMiB(size, call.MaxOutputBytes), call.MaxOutputBytes/(1<<20))
	return codedErrorResult(call.InvocationID, "INVALID_ARGUMENT", message)
}

func imageInputLimitError(call runtime.CapabilityCall, size int64) runtime.CapabilityResult {
	message := fmt.Sprintf("Image is %s MiB, which exceeds the fs.read image input byte limit of %d MiB. The image was not decoded.", formatMiB(size, imagescaler.MaxInputBytes), imagescaler.MaxInputBytes/(1<<20))
	return codedErrorResult(call.InvocationID, "INVALID_ARGUMENT", message)
}

// readAllAndClose rewinds the file and reads up to limit bytes (zero means no limit).
func readAllAndClose(file *os.File, limit int64) ([]byte, error) {
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		file.Close()
		return nil, err
	}
	var input io.Reader = file
	if limit > 0 {
		input = io.LimitReader(file, limit)
	}
	data, readErr := io.ReadAll(input)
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
		return errorResult(call.InvocationID, err), nil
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
