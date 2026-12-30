package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

func executionTools(forward executionipc.Handler, transfer pluginCallForward, networks *networkRuntimeStore, mcp *hostmcp.Manager, servers *lsp.Service, args ...any) executionipc.Handler {
	var local *lsp.Service
	var storage *temp.Manager
	for _, arg := range args {
		switch value := arg.(type) {
		case *lsp.Service:
			local = value
		case *temp.Manager:
			storage = value
		}
	}
	return func(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		var result json.RawMessage
		var err error
		switch request.Operation {
		case executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile:
			args, ok := nativeLSPQueryOperands(request.Operation, request.Args)
			if !ok {
				return nil, executionipc.ErrInvalidArguments
			}
			text, err := servers.Query(ctx, request.Operation, args)
			if err != nil {
				return nil, executionipc.Diagnostic(err.Error()) // Query writes its errors for the user.
			}
			return json.Marshal(text)
		case executionipc.MCPCall, executionipc.MCPList:
			result, err = mcp.Handle(ctx, request)
		case executionipc.PluginCall:
			if protocol.ValidateExecutionArguments(string(request.Operation), request.Args) != nil {
				return nil, executionipc.ErrInvalidArguments
			}
			result, err = pluginCallWithTransfers(ctx, identity, request, forward, transfer, networks)
		case executionipc.PluginList:
			if protocol.ValidateExecutionArguments(string(request.Operation), request.Args) != nil {
				return nil, executionipc.ErrInvalidArguments
			}
			result, err = forward(ctx, identity, request)
		case executionipc.ResourceDownload:
			if len(request.Args) != 1 || !validLocalOperands(request.Operation, operands{subject: request.Args[0]}) {
				return nil, executionipc.ErrInvalidArguments
			}
			// Studio streams the file back over the authenticated managed Temp relay.
			return forward(ctx, identity, request)
		case executionipc.LSPList, executionipc.LSPInstall, executionipc.LSPUninstall:
			if local == nil {
				return nil, executionipc.ErrUnavailable
			}
			if request.Operation == executionipc.LSPUninstall && !identity.EnvironmentOwner {
				return nil, executionipc.ErrForbidden
			}
			if request.Operation == executionipc.LSPList {
				if len(request.Args) != 0 {
					return nil, executionipc.ErrInvalidArguments
				}
				items, err := local.List(ctx)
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
				item, changed, err = local.Install(ctx, request.Args[0])
			} else {
				item, changed, err = local.Uninstall(ctx, request.Args[0])
			}
			if err != nil {
				return nil, executionipc.Diagnostic(err.Error())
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
		if err != nil || (request.Operation != executionipc.MCPCall && request.Operation != executionipc.PluginCall) {
			return result, err
		}
		if request.Operation == executionipc.PluginCall {
			result, err = downloadPluginResult(ctx, networks, storage, identity.CWD, result)
			if err != nil {
				return json.RawMessage(`{"issue":"the tool finished, but its result could not be saved; the call was not retried"}`), nil
			}
		}
		return toolcli.Materialize(result, func(data []byte, suffix string) (string, error) {
			if err := ctx.Err(); err != nil {
				return "", err
			}
			return writeToolTemp(storage, identity.CWD, data, suffix)
		})
	}
}

func writeToolTemp(storage *temp.Manager, dir string, data []byte, suffix string) (path string, err error) {
	writer, err := storage.Reserve(dir, "tool-result"+suffix, int64(len(data)))
	if err != nil {
		return "", err
	}
	defer func() { err = errors.Join(err, writer.Close()) }()
	if _, err := writer.Write(data); err != nil {
		return "", err
	}
	receipt, err := writer.Publish(int64(len(data)), sha256.Sum256(data))
	if err != nil {
		return "", err
	}
	return filepath.Join(dir, receipt.RelativePath), nil
}
