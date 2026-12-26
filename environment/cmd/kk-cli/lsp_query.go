package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func runLSPQuery(ctx context.Context, op executionipc.Operation, args []string, out io.Writer, invalid error) error {
	if len(args) < 2 || len(args) > 3 || strings.TrimSpace(args[0]) == "" || strings.TrimSpace(args[1]) == "" {
		return invalid
	}
	switch op {
	case executionipc.LSPGotoDefinition:
		for _, arg := range args[1:] {
			if value, err := strconv.ParseUint(arg, 10, strconv.IntSize-1); err != nil || value == 0 {
				return invalid
			}
		}
	case executionipc.LSPWorkspaceSymbols:
		if len(args) == 3 {
			if limit, err := strconv.ParseUint(args[2], 10, 16); err != nil || limit > 500 {
				return invalid
			}
		}
	case executionipc.LSPJavaDecompile:
		if len(args) != 2 {
			return invalid
		}
	}
	args = append([]string(nil), args...)
	path, err := filepath.Abs(args[0])
	if err != nil {
		return errors.New("cannot resolve the LSP source path")
	}
	args[0] = path
	if op == executionipc.LSPJavaDecompile && !strings.Contains(args[1], "jdt://") && !strings.HasPrefix(args[1], "file://") {
		target, err := filepath.Abs(args[1])
		if err != nil {
			return errors.New("cannot resolve the Java target path")
		}
		args[1] = target
	}
	result, err := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: args})
	if err != nil {
		return err
	}
	var text *string
	if err := json.Unmarshal(result, &text); err != nil || text == nil {
		return errors.New("invalid LSP query response")
	}
	if strings.HasSuffix(*text, "\n") || *text == "" {
		_, err = io.WriteString(out, *text)
	} else {
		_, err = fmt.Fprintln(out, *text)
	}
	return err
}
