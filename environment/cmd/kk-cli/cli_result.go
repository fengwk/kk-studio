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
			// Local tools can explicitly provide a public diagnostic without a business outcome.
			if key == "" {
				return diagnostic
			}
			return &executionFailure{data: errorJSON("FAILED", "UNKNOWN", diagnostic.Error(), key)}
		}
		code, outcome, message := knownCLIError(err)
		if code != "" && key == "" {
			return err
		}
		if code == "" {
			// Without a reliable receipt, an opaque failure does not prove the operation was rejected.
			code, outcome = "OUTCOME_UNKNOWN", "UNKNOWN"
			message = "No reliable execution receipt was received. Check the current state before resending."
		}
		return &executionFailure{data: errorJSON(code, outcome, message, key)}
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
	var fields struct{ Code, Outcome, Message string }
	if json.Unmarshal(data, &fields) != nil || fields.Code == "" || fields.Message == "" {
		return false
	}
	return fields.Outcome == "NOT_STARTED" || fields.Outcome == "UNKNOWN" || fields.Outcome == "FAILED"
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
		writeExecutionError(w, jsonMode, failure.data)
	case errors.As(err, &toolErr):
		if jsonMode {
			_ = printCompactJSON(w, toolErr.JSON())
		} else {
			fmt.Fprintf(w, "kk-cli: %s %s: %s\n", safeText(toolErr.Target), safeText(toolErr.Tool), safeText(toolErr.Issue))
		}
	default:
		code, outcome, message := knownCLIError(err)
		if code != "" {
			writeExecutionError(w, jsonMode, errorJSON(code, outcome, message, ""))
		} else if jsonMode {
			_ = printCompactJSON(w, errorJSON("FAILED", "UNKNOWN", err.Error(), ""))
		} else {
			fmt.Fprintln(w, "kk-cli:", safeText(err.Error()))
		}
	}
}

func writeExecutionError(w io.Writer, jsonMode bool, data json.RawMessage) {
	if jsonMode {
		_ = printCompactJSON(w, data)
	} else {
		fmt.Fprintln(w, "kk-cli:", executionText(data))
	}
}

// Only explicit, public rejections establish that a call was not started.
func knownCLIError(err error) (code, outcome, message string) {
	var usage cliUsageError
	switch {
	case errors.Is(err, executionipc.ErrExecutionRequired):
		return "EXECUTION_REQUIRED", "NOT_STARTED", executionipc.ErrExecutionRequired.Error()
	case errors.Is(err, executionipc.ErrUnavailable):
		return "UNAVAILABLE", "NOT_STARTED", executionipc.ErrUnavailable.Error()
	case errors.Is(err, executionipc.ErrAuthorityUnavailable):
		return "UNAVAILABLE", "NOT_STARTED", executionipc.ErrAuthorityUnavailable.Error()
	case errors.Is(err, executionipc.ErrForbidden):
		return "FORBIDDEN", "NOT_STARTED", executionipc.ErrForbidden.Error()
	case errors.Is(err, executionipc.ErrInvalidArguments):
		return "INVALID_ARGUMENTS", "NOT_STARTED", executionipc.ErrInvalidArguments.Error()
	case errors.Is(err, executionipc.ErrRequestTooLarge):
		return "INVALID_ARGUMENTS", "NOT_STARTED", executionipc.ErrRequestTooLarge.Error()
	case errors.As(err, &usage):
		return "INVALID_ARGUMENTS", "NOT_STARTED", usage.Error()
	default:
		return "", "", ""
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
