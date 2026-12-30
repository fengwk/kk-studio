package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"log/slog"
	"path/filepath"
	"slices"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

// Local tools do not forward the operation itself, so consult Studio at each authorization point.
func authorizeLocalOperation(ctx context.Context, forward executionipc.Handler, identity executionipc.Identity, op executionipc.Operation) error {
	if forward == nil {
		return executionipc.ErrUnavailable
	}
	raw, err := forward(ctx, identity, executionipc.Request{Operation: "cli.capabilities"})
	if err != nil {
		return err
	}
	var granted struct {
		Operations []executionipc.Operation `json:"operations"`
	}
	if json.Unmarshal(raw, &granted) != nil {
		return executionipc.ErrUnavailable
	}
	if !slices.Contains(granted.Operations, op) {
		return executionipc.ErrForbidden
	}
	return nil
}

func executionTools(forward executionipc.Handler, transfer pluginCallForward, networks *networkRuntimeStore, mcp *hostmcp.Manager, servers *lsp.Service, storage *temp.Manager) executionipc.Handler {
	return func(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		var result json.RawMessage
		var err error
		switch request.Operation {
		case executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile:
			if servers == nil {
				return nil, executionipc.ErrUnavailable
			}
			args, ok := nativeLSPQueryOperands(request.Operation, request.Args)
			if !ok {
				return nil, executionipc.ErrInvalidArguments
			}
			if err := authorizeLocalOperation(ctx, forward, identity, request.Operation); err != nil {
				return nil, err
			}
			text, err := servers.Query(ctx, request.Operation, args)
			if err != nil {
				return nil, executionipc.Diagnostic(err.Error()) // Query writes its errors for the user.
			}
			return json.Marshal(text)
		case executionipc.MCPCall, executionipc.MCPList:
			if protocol.ValidateExecutionArguments(string(request.Operation), request.Args) != nil {
				return nil, executionipc.ErrInvalidArguments
			}
			result, err = routeMCP(ctx, identity, request, forward, transfer, networks, mcp.HandleAuthorized)
		case executionipc.ResourceDownload:
			if len(request.Args) != 1 || !validLocalOperands(request.Operation, operands{subject: request.Args[0]}) {
				return nil, executionipc.ErrInvalidArguments
			}
			// Studio streams the file back over the authenticated managed Temp relay.
			return forward(ctx, identity, request)
		case executionipc.LSPList, executionipc.LSPInstall, executionipc.LSPUninstall:
			if servers == nil {
				return nil, executionipc.ErrUnavailable
			}
			if request.Operation == executionipc.LSPUninstall && !identity.EnvironmentOwner {
				return nil, executionipc.ErrForbidden
			}
			if err := authorizeLocalOperation(ctx, forward, identity, request.Operation); err != nil {
				return nil, err
			}
			if request.Operation == executionipc.LSPList {
				if len(request.Args) != 0 {
					return nil, executionipc.ErrInvalidArguments
				}
				items, err := servers.List(ctx)
				if err != nil {
					return nil, executionipc.Diagnostic(err.Error())
				}
				return json.Marshal(items)
			}
			if len(request.Args) != 1 || request.Args[0] == "" {
				return nil, executionipc.ErrInvalidArguments
			}
			var item lsp.ServerInfo
			var changed bool
			var err error
			if request.Operation == executionipc.LSPInstall {
				item, changed, err = servers.Install(ctx, request.Args[0])
			} else {
				item, changed, err = servers.Uninstall(ctx, request.Args[0])
			}
			if err != nil {
				if errors.Is(err, lsp.ErrInUse) {
					return nil, executionipc.Diagnostic(lsp.ErrInUse.Error())
				}
				if item.Reason != "" {
					return nil, executionipc.Diagnostic("LSP server unavailable: " + item.Reason)
				}
				return nil, executionipc.Diagnostic("LSP server management failed")
			}
			return json.Marshal(struct {
				Info    lsp.ServerInfo `json:"info"`
				Changed bool           `json:"changed"`
			}{item, changed})
		default:
			if _, studio := executionipc.StudioExecutionSyntax(string(request.Operation)); !studio {
				return nil, executionipc.ErrUnavailable
			}
			if protocol.ValidateExecutionArguments(string(request.Operation), request.Args) != nil {
				return nil, executionipc.ErrInvalidArguments
			}
			result, err = forward(ctx, identity, request)
		}
		if err != nil || request.Operation != executionipc.MCPCall {
			return result, err
		}
		return materializeToolResult(ctx, storage, identity.CWD, result, personalMCP(request.Args[0]), networks)
	}
}

type toolDeliveries []func(bool) error

func materializeToolResult(ctx context.Context, storage *temp.Manager, dir string, result json.RawMessage, personal bool, networks *networkRuntimeStore) (json.RawMessage, error) {
	var pending toolDeliveries
	delivered := false
	defer func() {
		for _, finish := range pending {
			if cleanupErr := finish(delivered); cleanupErr != nil {
				slog.Warn("Undelivered tool result cleanup failed", "error", cleanupErr)
			}
		}
	}()
	if personal {
		var err error
		result, err = pending.downloadPluginResult(ctx, networks, storage, dir, result)
		if err != nil {
			return json.RawMessage(`{"issue":"the tool finished, but its result could not be saved; the call was not retried"}`), nil
		}
	}
	out, err := toolcli.Materialize(result, func(data []byte, suffix string) (path string, err error) {
		if err := ctx.Err(); err != nil {
			return "", err
		}
		writer, err := storage.Reserve(dir, "tool-result"+suffix, int64(len(data)))
		if err != nil {
			return "", err
		}
		defer func() { err = errors.Join(err, writer.Close()) }()
		if _, err := writer.Write(data); err != nil {
			return "", err
		}
		receipt, finish, err := writer.PublishPending(int64(len(data)), sha256.Sum256(data))
		if err != nil {
			return "", err
		}
		pending = append(pending, finish)
		return filepath.Join(dir, receipt.RelativePath), nil
	})
	delivered = err == nil
	return out, err
}
