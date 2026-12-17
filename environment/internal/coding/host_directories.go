package coding

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

const directoryPageSize = 64

type hostDirectoryPage struct {
	Path        string   `json:"path"`
	Parent      string   `json:"parent"`
	Roots       []string `json:"roots"`
	Directories []string `json:"directories"`
	HasMore     bool     `json:"hasMore"`
}

// This UI operation only enumerates directory metadata: never run a shell or open a regular file.
func browseDirectories(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	var input struct {
		Path  string `json:"path"`
		After string `json:"after"`
	}
	if err := json.Unmarshal(call.Arguments, &input); err != nil {
		return errorResult(call.InvocationID, rejectInput("invalid directory query")), nil
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	target := input.Path
	if target == "" {
		target = home
	}
	if !validPickerPath(target, home) || (input.After != "" && filepath.Base(input.After) != input.After) {
		return errorResult(call.InvocationID, rejectInput("expected an absolute host directory and a child name")), nil
	}
	page, err := listHostDirectories(ctx, filepath.Clean(target), input.After)
	if err != nil {
		return errorResult(call.InvocationID, err), nil
	}
	details := mustJSON(page)
	if call.MaxOutputBytes > 0 && int64(len(details)) > call.MaxOutputBytes {
		return codedErrorResult(call.InvocationID, "FAILED", "directory listing exceeds the result size limit"), nil
	}
	return runtime.CapabilityResult{CallID: call.InvocationID, Details: details}, nil
}

func validPickerPath(path, home string) bool {
	if !filepath.IsAbs(path) || !utf8.ValidString(path) || strings.IndexFunc(path, unicode.IsControl) >= 0 {
		return false
	}
	// A client cannot use browsing to contact an arbitrary UNC server or Windows device.
	volume := filepath.ToSlash(filepath.VolumeName(path))
	return !strings.HasPrefix(volume, "//") || (!strings.HasPrefix(volume, "//?") && !strings.HasPrefix(volume, "//.") && strings.EqualFold(volume, filepath.ToSlash(filepath.VolumeName(home))))
}

func listHostDirectories(ctx context.Context, path, after string) (hostDirectoryPage, error) {
	var page hostDirectoryPage
	root, err := os.OpenRoot(path)
	if err != nil {
		return page, err
	}
	defer root.Close()
	dir, err := root.Open(".")
	if err != nil {
		return page, err
	}
	defer dir.Close()

	// Keep at most one page plus a batch in memory even for very large directories.
	names := make([]string, 0, directoryPageSize+1)
	for {
		if err := ctx.Err(); err != nil {
			return page, err
		}
		entries, err := dir.ReadDir(256)
		if err != nil && !errors.Is(err, io.EOF) {
			return page, err
		}
		for _, entry := range entries {
			name := entry.Name()
			if !entry.IsDir() || name <= after || !utf8.ValidString(name) || strings.TrimSpace(name) == "" || strings.IndexFunc(name, unicode.IsControl) >= 0 {
				continue
			}
			names = append(names, name)
		}
		slices.Sort(names)
		if len(names) > directoryPageSize+1 {
			names = names[:directoryPageSize+1]
		}
		if errors.Is(err, io.EOF) {
			break
		}
	}
	roots, err := pickerRoots(path)
	if err != nil {
		return page, err
	}
	page = hostDirectoryPage{Path: filepath.ToSlash(path), Parent: filepath.ToSlash(filepath.Dir(path)), Roots: roots, Directories: names, HasMore: len(names) > directoryPageSize}
	if page.HasMore {
		page.Directories = names[:directoryPageSize]
	}
	return page, nil
}
