package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// runLSPQuery sends the query to the Daemon, which validates it. Only paths are resolved here,
// because they are relative to the directory of this command.
func runLSPQuery(ctx context.Context, op executionipc.Operation, args []string, out io.Writer) error {
	args = slices.Clone(args)
	for i, arg := range args {
		isPath := i == 0 || (i == 1 && op == executionipc.LSPJavaDecompile && !strings.Contains(arg, "://"))
		if !isPath {
			continue
		}
		path, err := filepath.Abs(arg)
		if err != nil {
			return err
		}
		args[i] = path
	}
	result, err := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: args})
	if err != nil {
		return err
	}
	var text string
	if err := json.Unmarshal(result, &text); err != nil {
		return errors.New("invalid LSP query response")
	}
	_, err = fmt.Fprintln(out, text)
	return err
}
