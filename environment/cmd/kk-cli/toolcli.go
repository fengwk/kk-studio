package main

import (
	"context"
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"os"
	"sort"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

func runToolCommand(ctx context.Context, group, action string, op executionipc.Operation, operands []string, out io.Writer) error {
	if group != "mcp" {
		return toolError(group, action, "use kk-cli mcp list or call")
	}
	return runMCPCommand(ctx, op, operands, out, false)
}

func personalMCP(server string) bool { return strings.HasPrefix(server, "user:") }

// routeMCP is called by the execution dispatcher after local execution admission.
func routeMCP(ctx context.Context, identity executionipc.Identity, request executionipc.Request,
	forward executionipc.Handler, transfer pluginCallForward, networks *networkRuntimeStore,
	host func(context.Context, executionipc.Request) (json.RawMessage, error),
) (json.RawMessage, error) {
	switch request.Operation {
	case executionipc.MCPList:
		if len(request.Files) != 0 || len(request.Args) > 1 {
			return nil, executionipc.ErrInvalidArguments
		}
		if len(request.Args) == 0 || personalMCP(request.Args[0]) {
			return forward(ctx, identity, request)
		}
	case executionipc.MCPCall:
		if len(request.Args) < 3 || request.Args[1] != "--tool" || request.Args[2] == "" {
			return nil, executionipc.ErrInvalidArguments
		}
		if personalMCP(request.Args[0]) {
			return pluginCallWithTransfers(ctx, identity, request, forward, transfer, networks)
		}
		if len(request.Files) != 0 {
			return nil, executionipc.ErrInvalidArguments
		}
	default:
		return nil, executionipc.ErrUnavailable
	}
	return host(ctx, request)
}

func runMCPCommand(ctx context.Context, op executionipc.Operation, operands []string, out io.Writer, jsonOutput bool) error {
	if op == executionipc.MCPList {
		return runToolList(ctx, "mcp", op, operands, out, jsonOutput)
	}
	if op != executionipc.MCPCall {
		return toolError("mcp", "call", "invalid MCP operation")
	}
	return runToolCall(ctx, "mcp", op, operands, out, jsonOutput)
}

func runToolList(ctx context.Context, group string, op executionipc.Operation, operands []string, out io.Writer, jsonOutput bool) error {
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
	if allParameters && len(filtered) != 1 {
		return toolError(group, "list", "--all-parameters requires a server")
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
	rendered, err := renderMCPList(result, filtered, allParameters)
	if err != nil {
		var issue *toolcli.ToolError
		if errors.As(err, &issue) {
			return toolError(target, "list", issue.Issue)
		}
		return toolError(target, "list", "invalid tool list response")
	}
	if jsonOutput {
		rendered = string(result)
	}
	_, err = fmt.Fprintln(out, rendered)
	return err
}

func runToolCall(ctx context.Context, group string, op executionipc.Operation, operands []string, out io.Writer, jsonOutput bool) error {
	if len(operands) < 3 || !positional(operands[0]) || operands[1] != "--tool" || !positional(operands[2]) {
		return toolError(group, "call", "call requires SERVER --tool TOOL")
	}
	target, name := operands[0], operands[2]
	parameters, files, err := normalizeMCPParameters(operands[3:], os.Stdin, personalMCP(target))
	if err != nil {
		return toolError(target, name, err.Error())
	}
	requestArgs := append(append([]string(nil), operands[:3]...), parameters...)
	result, callErr := executionipc.Call(ctx, os.Getenv(executionipc.AddressEnv), os.Getenv(executionipc.HandleEnv),
		executionipc.Request{Operation: op, Args: requestArgs, Files: files})
	if callErr != nil {
		return ipcToolError(target, name, true, callErr)
	}
	rendered, err := toolcli.RenderCall(result)
	var toolErr *toolcli.ToolError
	if errors.As(err, &toolErr) {
		return toolError(target, name, toolErr.Issue)
	}
	if err != nil {
		return toolError(target, name, "invalid tool call response")
	}
	if jsonOutput {
		rendered = string(result)
	}
	_, err = fmt.Fprintln(out, rendered)
	return err
}

func normalizeMCPParameters(args []string, stdin io.Reader, personal bool) ([]string, map[string]string, error) {
	if len(args) > 0 && args[0] == "--args" {
		normalized, err := toolcli.NormalizeArguments(args, stdin, nil)
		if err != nil {
			return nil, nil, err
		}
		var object map[string]any
		if err := jsonv2.Unmarshal([]byte(normalized[1]), &object); err != nil || object == nil {
			return nil, nil, errors.New("--args requires a JSON object without duplicate keys")
		}
		return normalized, nil, nil
	}
	seen := make(map[string]bool)
	for i := 0; i < len(args); i++ {
		key, value, inline := strings.Cut(args[i], "=")
		if !strings.HasPrefix(key, "--") || len(key) == 2 || key == "--args" || key == "--tool" || seen[key] {
			return nil, nil, errors.New("invalid or duplicate tool argument flag")
		}
		seen[key] = true
		if !inline {
			if i+1 == len(args) || strings.HasPrefix(args[i+1], "--") {
				return nil, nil, errors.New("tool argument flag requires a value")
			}
			i++
			value = args[i]
		}
		if value == "@" {
			return nil, nil, errors.New("file argument requires a path")
		}
	}
	var normalized []string
	var files map[string]string
	var err error
	if personal {
		normalized, files, err = toolcli.NormalizePluginArguments(args, stdin)
	} else {
		normalized, err = toolcli.NormalizeArguments(args, stdin, readToolArgumentFile)
	}
	if err != nil {
		return nil, nil, err
	}
	params := make([]string, 0, len(normalized)*2)
	for _, entry := range normalized {
		key, value, _ := strings.Cut(entry, "=")
		params = append(params, "--"+key, value)
	}
	return params, files, nil
}

func renderMCPList(result json.RawMessage, filter []string, allParameters bool) (string, error) {
	var wire struct {
		Issue   string `json:"issue"`
		Servers []struct {
			Name        string
			Description string
		} `json:"servers"`
		Server string `json:"server"`
		Tools  []struct {
			Target         string          `json:"target"`
			Name           string          `json:"name"`
			Description    string          `json:"description"`
			InputSchema    json.RawMessage `json:"inputSchema"`
			FileParameters []string        `json:"fileParameters"`
		} `json:"tools"`
	}
	if err := json.Unmarshal(result, &wire); err != nil {
		return "", err
	}
	if wire.Issue != "" {
		return "", &toolcli.ToolError{Issue: wire.Issue}
	}
	if len(filter) == 0 && wire.Servers != nil {
		if len(wire.Servers) == 0 {
			return "No MCP servers available.", nil
		}
		sort.Slice(wire.Servers, func(i, j int) bool { return wire.Servers[i].Name < wire.Servers[j].Name })
		var output strings.Builder
		for _, server := range wire.Servers {
			fmt.Fprintf(&output, "%s", server.Name)
			if server.Description != "" {
				fmt.Fprintf(&output, "  %s", server.Description)
			}
			output.WriteByte('\n')
		}
		output.WriteString("\nInspect tools: kk-cli mcp list SERVER")
		return output.String(), nil
	}
	if len(filter) != 1 || wire.Server != filter[0] || wire.Tools == nil {
		return "", errors.New("invalid MCP list response")
	}
	if len(wire.Tools) == 0 {
		return "No MCP tools available.", nil
	}
	for i := range wire.Tools {
		tool := &wire.Tools[i]
		tool.Target = wire.Server
		if len(tool.FileParameters) > 0 {
			tool.Description += "\n  File inputs: --" + strings.Join(tool.FileParameters, " @path, --") + " @path"
		}
	}
	adapted, err := json.Marshal(wire)
	if err != nil {
		return "", err
	}
	rendered, err := toolcli.RenderList(adapted, allParameters)
	return rendered + "\n\nCall: kk-cli mcp call " + wire.Server + " --tool TOOL [--FIELD VALUE ...]", err
}

func readToolArgumentFile(path string) ([]byte, error) {
	file, _, err := openToolFile(path)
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
	case errors.Is(err, executionipc.ErrRequestTooLarge):
		issue = "tool arguments exceed the local execution request limit"
	default:
		if isCall {
			issue = toolcli.ToolResultUnknown
		}
	}
	return toolError(target, name, issue)
}
