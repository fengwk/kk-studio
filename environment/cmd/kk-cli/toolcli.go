package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

func runToolCommand(ctx context.Context, group, action string, op executionipc.Operation, operands []string, out io.Writer) error {
	if action == "list" {
		return runToolList(ctx, group, op, operands, out)
	}
	return runToolCall(ctx, group, op, operands, out)
}

func runToolList(ctx context.Context, group string, op executionipc.Operation, operands []string, out io.Writer) error {
	filtered := make([]string, 0, len(operands))
	allParameters := false
	for _, arg := range operands {
		if arg == "--all-parameters" {
			if allParameters {
				return toolError(group, "list", "--all-parameters may be specified only once")
			}
			allParameters = true
			continue
		}
		filtered = append(filtered, arg)
	}
	if len(filtered) > 1 || (len(filtered) == 1 && !positional(filtered[0])) {
		return toolError(group, "list", "list accepts at most one target filter")
	}
	target := group
	if len(filtered) == 1 {
		target = filtered[0]
	}
	result, err := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: filtered})
	if err != nil {
		return ipcToolError(target, "list", false, err)
	}
	rendered, err := toolcli.RenderList(result, allParameters)
	if err != nil {
		return toolError(target, "list", "invalid tool list response")
	}
	_, err = fmt.Fprintln(out, rendered)
	return err
}

func runToolCall(ctx context.Context, group string, op executionipc.Operation, operands []string, out io.Writer) error {
	if len(operands) == 0 || !positional(operands[0]) {
		return toolError(group, "call", "call requires a target.tool identifier")
	}
	target, name, err := toolcli.TargetTool(operands[0])
	if err != nil {
		return toolError(group, "call", err.Error())
	}
	var canonical []string
	var files map[string]string
	if op == executionipc.PluginCall {
		canonical, files, err = toolcli.NormalizePluginArguments(operands[1:], os.Stdin)
	} else {
		canonical, err = toolcli.NormalizeArguments(operands[1:], os.Stdin, readToolArgumentFile)
	}
	if err != nil {
		return toolError(target, name, err.Error())
	}
	requestArgs := append([]string{operands[0]}, canonical...)
	result, callErr := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: requestArgs, Files: files})
	if callErr != nil {
		return ipcToolError(target, name, true, callErr)
	}
	rendered, err := toolcli.RenderCall(result)
	if errors.Is(err, toolcli.ErrToolResultUnknown) {
		return toolError(target, name, toolcli.ToolResultUnknown)
	}
	if errors.Is(err, toolcli.ErrToolFailed) {
		return toolError(target, name, "tool execution failed")
	}
	if err != nil {
		return toolError(target, name, "invalid tool call response")
	}
	_, err = fmt.Fprintln(out, rendered)
	return err
}

func readToolArgumentFile(path string) ([]byte, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	return toolcli.ReadArgumentText(file)
}

func toolError(target, name, issue string) error {
	return &toolcli.CLIError{Target: target, Tool: name, Issue: issue}
}

func ipcToolError(target, name string, isCall bool, err error) error {
	issue := "tool execution failed"
	switch {
	case errors.Is(err, executionipc.ErrExecutionRequired):
		issue = "an active Agent execution is required"
	case errors.Is(err, executionipc.ErrForbidden):
		issue = "tool operation is not permitted"
	case errors.Is(err, executionipc.ErrInvalidArguments):
		issue = "tool operation arguments were rejected"
	case errors.Is(err, executionipc.ErrAuthorityUnavailable):
		issue = executionipc.ErrAuthorityUnavailable.Error()
		if isCall {
			issue = "tool was not executed: " + issue
		}
	case errors.Is(err, executionipc.ErrUnavailable):
		issue = "tool operation is unavailable"
	case strings.Contains(err.Error(), "invalid local execution request"):
		issue = "tool arguments exceed the local execution request limit"
	default:
		if isCall {
			issue = toolcli.ToolResultUnknown
		}
	}
	return toolError(target, name, issue)
}
