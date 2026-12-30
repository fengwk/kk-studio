package coding

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/fengwk/kk-studio/environment/internal/coding/search"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

type toolErrorKind uint8

const (
	toolInputRejected toolErrorKind = iota + 1
	toolCodecRejected
	toolRunFailed
	toolServiceFailed
	toolServiceUnavailable
)

type toolError struct {
	kind    toolErrorKind
	code    string
	message string
}

func (e *toolError) Error() string { return e.message }

func rejectInput(message string) error {
	return rejectInputWithCode(message, "INVALID_ARGUMENT")
}

func rejectInputWithCode(message, code string) error {
	return &toolError{kind: toolInputRejected, code: code, message: message}
}

// failCodec reports content the text codec refuses. It is decided before the tool touches the
// file, so the message carries its own guidance and no corrective next action is added.
func failCodec(message string) error {
	return &toolError{kind: toolCodecRejected, code: "CODEC", message: message}
}

func failRun(message, code string) error {
	return &toolError{kind: toolRunFailed, code: code, message: message}
}

func failService(message string) error {
	return &toolError{kind: toolServiceFailed, code: "SERVICE_FAILURE", message: message}
}

// failServiceUnavailable reports a service the tool needs before it can start executing anything.
func failServiceUnavailable(message string) error {
	return &toolError{kind: toolServiceUnavailable, code: "SERVICE_FAILURE", message: message}
}

func toCapabilityErrorResult(id string, err error) runtime.CapabilityResult {
	code, message, fact, next := "INTERNAL", "The capability failed while running and the underlying error is not repeated to avoid leaking details", "UNCERTAIN", verifyEffectNextAction
	var typed *toolError
	switch {
	case errors.As(err, &typed):
		code, message = typed.code, typed.message
		switch typed.kind {
		case toolInputRejected:
			fact, next = "NOT_EXECUTED", "Correct the arguments to match the tool schema, then call the tool again"
		case toolCodecRejected:
			fact, next = "NOT_EXECUTED", ""
		case toolServiceUnavailable:
			fact, next = "NOT_EXECUTED", "Restore the daemon service, then call the tool again"
		case toolRunFailed, toolServiceFailed:
			fact = "UNCERTAIN"
		}
	case errors.Is(err, context.Canceled):
		code, message, fact, next = "CANCELLED", "Operation cancelled", "UNCERTAIN", "Check whether the operation already took effect before deciding what to do next"
	case errors.Is(err, context.DeadlineExceeded):
		code, message, fact = "TIMEOUT", "Operation timed out", "UNCERTAIN"
		next = "Check whether the operation already took effect before deciding what to do next"
	case isFileSystemError(err):
		code, message = classifyFileSystemError(err)
		fact = "UNCERTAIN"
	}
	text := guideText(message, fact, next)
	return runtime.CapabilityResult{CallID: id, Error: true, Details: mustJSON(map[string]string{"code": code}), Contents: []runtime.ResultContent{{Type: "text", Text: text, Size: int64(len(text))}}}
}

func guideText(whatFailed, fact, next string) string {
	factText := map[string]string{
		"NOT_EXECUTED": "The tool was not executed.",
		"FAILED":       "The tool ran but failed; side effects may have occurred.",
		"UNCERTAIN":    "Whether the tool took effect cannot be confirmed.",
	}[fact]
	text := fmt.Sprintf("%s %s", errorSentence(whatFailed), factText)
	if next = errorSentence(next); next != "" {
		text += " " + next
	}
	return text
}

func errorSentence(text string) string {
	text = strings.TrimSpace(text)
	if text == "" {
		return ""
	}
	last := text[len(text)-1]
	if last == '.' || last == '!' || last == '?' {
		return text
	}
	return text + "."
}

const verifyEffectNextAction = "Verify whether the intended effect already took place before deciding what to do next"

func classifySearchError(err error) error {
	if errors.Is(err, search.ErrNotRegular) {
		return rejectInput(search.ErrNotRegular.Error())
	}
	var rejected *search.RejectedError
	if errors.As(err, &rejected) {
		return codecError(rejected.Path, rejected.Err, codecSearch)
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) || isFileSystemError(err) {
		return err
	}
	var pattern *search.PatternError
	if !errors.As(err, &pattern) {
		return failRun("search failed; results are incomplete", "FAILED")
	}
	if pattern.Kind == "regex" {
		return rejectInput("Invalid regex: " + pattern.Err.Error() + ". Use literal=true for exact text, or escape regex metacharacters.")
	}
	return rejectInput("Invalid glob: " + pattern.Err.Error())
}

func isFileSystemError(err error) bool {
	var pathErr *os.PathError
	return errors.As(err, &pathErr)
}

func classifyFileSystemError(err error) (string, string) {
	switch {
	case errors.Is(err, os.ErrPermission), errors.Is(err, syscall.EACCES), errors.Is(err, syscall.EPERM):
		return "PERMISSION_DENIED", "permission denied while accessing the path"
	case errors.Is(err, syscall.ENOTDIR):
		return "INVALID_ARGUMENT", "path is not a directory"
	case errors.Is(err, syscall.EISDIR):
		return "INVALID_ARGUMENT", "path is a directory"
	case errors.Is(err, syscall.ENOENT), errors.Is(err, os.ErrNotExist):
		return "NOT_FOUND", "path does not exist"
	case errors.Is(err, os.ErrExist), errors.Is(err, syscall.EEXIST):
		return "ALREADY_EXISTS", "path already exists"
	case errors.Is(err, syscall.ENOSPC):
		return "NO_SPACE", "no space left on the device"
	default:
		return "IO", "file system operation failed"
	}
}

// displayPath reports paths on the daemon host, using the same path syntax as the filesystem.
func displayPath(target, rawPath *string) string {
	if rawPath != nil && filepath.IsAbs(*rawPath) {
		return filepath.ToSlash(filepath.Clean(*rawPath))
	}
	if target != nil {
		return filepath.ToSlash(*target)
	}
	if rawPath == nil {
		return "<missing>"
	}
	return *rawPath
}

func resolveExistingPath(path string) (string, error) {
	if !filepath.IsAbs(path) {
		return "", rejectInput("path must be an absolute path")
	}
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return "", rejectInputWithCode("path does not exist", "NOT_FOUND")
		}
		return "", err
	}
	return resolved, nil
}
