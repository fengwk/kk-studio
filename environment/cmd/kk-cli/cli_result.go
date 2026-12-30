package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"slices"
	"strconv"
	"strings"
	"unicode"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

type executionFailure struct {
	data json.RawMessage
}

func (e *executionFailure) Error() string { return string(e.data) }

func writeExecutionResult(out io.Writer, jsonMode bool, op executionipc.Operation, key string, data json.RawMessage, err error) error {
	if err != nil {
		var diagnostic executionipc.Diagnostic
		if errors.As(err, &diagnostic) {
			if raw := json.RawMessage(diagnostic); isBusinessError(raw) {
				return &executionFailure{data: raw}
			}
		}
		if key == "" {
			return err
		}
		code, outcome := errorStatus(err)
		return &executionFailure{data: errorJSON(code, outcome, err.Error(), key)}
	}
	if isBusinessError(data) {
		return &executionFailure{data: data}
	}
	if op == executionipc.EnvCopy {
		if err := copyCLIResult(data); err != nil {
			return err
		}
	}
	if jsonMode {
		return printCompactJSON(out, data)
	}
	if op == executionipc.ResourceDownload {
		var file struct {
			Path, MediaType string
			SizeBytes       *int64
		}
		if json.Unmarshal(data, &file) != nil || file.Path == "" || file.MediaType == "" || file.SizeBytes == nil || *file.SizeBytes < 0 {
			return errors.New("invalid resource download response")
		}
		_, err = fmt.Fprintf(out, "%s\n%s  %d bytes\n", safeText(file.Path), safeText(file.MediaType), *file.SizeBytes)
		return err
	}
	if op == executionipc.LSPGotoDefinition || op == executionipc.LSPWorkspaceSymbols || op == executionipc.LSPJavaDecompile {
		var text string
		if json.Unmarshal(data, &text) != nil {
			return errors.New("invalid LSP query response")
		}
		parts := strings.Split(text, "\n")
		for i, part := range parts {
			parts[i] = safeText(part)
		}
		_, err = fmt.Fprintln(out, strings.Join(parts, "\n"))
		return err
	}
	_, err = fmt.Fprintln(out, executionText(data))
	return err
}

func isBusinessError(data json.RawMessage) bool {
	var fields struct{ Code, Message string }
	return json.Unmarshal(data, &fields) == nil && fields.Code != "" && fields.Message != ""
}

func printCompactJSON(w io.Writer, data json.RawMessage) error {
	var compact bytes.Buffer
	if err := json.Compact(&compact, data); err != nil {
		return errors.New("invalid execution result")
	}
	_, err := fmt.Fprintln(w, compact.String())
	return err
}

func executionText(data json.RawMessage) string {
	var fields map[string]json.RawMessage
	if json.Unmarshal(data, &fields) == nil && fields != nil {
		parts := make([]string, 0, len(fields))
		for _, name := range slices.Sorted(maps.Keys(fields)) {
			parts = append(parts, safeText(name)+"="+resultValue(fields[name]))
		}
		return strings.Join(parts, "  ")
	}
	return resultValue(data)
}

func resultValue(value json.RawMessage) string {
	var s string
	if len(value) > 0 && value[0] == '"' && json.Unmarshal(value, &s) == nil {
		return strconv.Quote(s)
	}
	var compact bytes.Buffer
	if json.Compact(&compact, value) == nil {
		return safeText(compact.String())
	}
	return safeText(string(value))
}

func safeText(s string) string {
	var result strings.Builder
	for _, c := range s {
		if unicode.IsControl(c) {
			quoted := strconv.QuoteRune(c)
			result.WriteString(quoted[1 : len(quoted)-1])
		} else {
			result.WriteRune(c)
		}
	}
	return result.String()
}

func writeCLIError(w io.Writer, jsonMode bool, err error) {
	var failure *executionFailure
	var toolErr *toolcli.CLIError
	switch {
	case errors.As(err, &failure):
		if jsonMode {
			_ = printCompactJSON(w, failure.data)
		} else {
			fmt.Fprintln(w, "kk-cli:", executionText(failure.data))
		}
	case errors.As(err, &toolErr):
		if jsonMode {
			_ = printCompactJSON(w, toolErr.JSON())
		} else {
			fmt.Fprintf(w, "kk-cli: %s %s: %s\n", safeText(toolErr.Target), safeText(toolErr.Tool), safeText(toolErr.Issue))
		}
	case jsonMode:
		code, outcome := errorStatus(err)
		_ = printCompactJSON(w, errorJSON(code, outcome, err.Error(), ""))
	default:
		fmt.Fprintln(w, "kk-cli:", safeText(err.Error()))
	}
}

func errorStatus(err error) (code, outcome string) {
	var usage cliUsageError
	switch {
	case errors.Is(err, executionipc.ErrExecutionRequired):
		return "EXECUTION_REQUIRED", "NOT_STARTED"
	case errors.Is(err, executionipc.ErrUnavailable):
		return "UNAVAILABLE", "NOT_STARTED"
	case errors.Is(err, executionipc.ErrForbidden):
		return "FORBIDDEN", "NOT_STARTED"
	case errors.As(err, &usage), errors.Is(err, executionipc.ErrInvalidArguments), errors.Is(err, executionipc.ErrRequestTooLarge):
		return "INVALID_ARGUMENTS", "NOT_STARTED"
	default:
		return "FAILED", "UNKNOWN"
	}
}

func errorJSON(code, outcome, message, key string) json.RawMessage {
	data, _ := json.Marshal(struct {
		Code    string `json:"code"`
		Outcome string `json:"outcome"`
		Message string `json:"message"`
		Key     string `json:"key,omitempty"`
	}{code, outcome, message, key})
	return data
}
