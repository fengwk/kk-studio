package main

import (
	"context"
	"encoding/json"
	"io"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

func (r productionRuntime) attachExecutionTools(core *runtime.Runtime, networks *networkRuntimeStore, mcpServers *hostmcp.Manager, lspService *lsp.Service, storage *temp.Manager, skills *skillstore.Store, environmentID int64) {
	mcpServers.SetAuthority(func() hostmcp.AuthorityStatus {
		status := core.AuthorityStatus()
		return hostmcp.AuthorityStatus{Ready: status.Ready, DisconnectedAt: status.DisconnectedAt, Epoch: status.Epoch, Changed: status.Changed}
	})
	if r.executionForwarder == nil {
		return
	}
	tools := executionTools(core.ForwardExecution, core.ForwardPluginTransfer, networks, mcpServers, lspService, storage)
	tools = withSkillList(tools, core.ForwardExecution, skills)
	tools = withDaemonCopy(tools, core, environmentID)
	tools = requireCapabilities(tools, core.CapabilityEnabled)
	exec := withExecCapability(daemonExec(core), core.CapabilityEnabled)
	r.executionForwarder.attach(tools, exec)
}

// requireCapabilities gates the operations this Daemon serves itself. Studio checks the forwarded ones.
func requireCapabilities(next executionipc.Handler, enabled func(string) bool) executionipc.Handler {
	return func(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		var capability string
		switch request.Operation {
		case executionipc.MCPList, executionipc.MCPCall:
			if len(request.Args) != 0 && !personalMCP(request.Args[0]) {
				capability = "mcp"
			}
		case executionipc.LSPList, executionipc.LSPInstall, executionipc.LSPUninstall, executionipc.LSPGotoDefinition, executionipc.LSPWorkspaceSymbols, executionipc.LSPJavaDecompile:
			capability = "lsp"
		case executionipc.EnvCopy, executionipc.ResourceDownload:
			capability = "file"
		}
		if capability != "" && !enabled(capability) {
			return nil, executionipc.ErrUnavailable
		}
		return next(ctx, identity, request)
	}
}

func withExecCapability(next executionipc.ExecHandler, enabled func(string) bool) executionipc.ExecHandler {
	return func(ctx context.Context, identity executionipc.Identity, request executionipc.ExecRequest, stdout, stderr io.Writer) (executionipc.ExecResult, error) {
		if !enabled("exec") {
			return executionipc.ExecResult{}, executionipc.ErrUnavailable
		}
		return next(ctx, identity, request, stdout, stderr)
	}
}
