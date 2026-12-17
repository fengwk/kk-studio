package main

import (
	"context"
	"encoding/json"
	"io"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

func (r productionRuntime) attachExecutionTools(core *runtime.Runtime, networks *networkRuntimeStore, mcpServers *hostmcp.Manager, storage *temp.Manager, environmentID string) {
	mcpServers.SetAuthority(func() hostmcp.AuthorityStatus {
		status := core.AuthorityStatus()
		return hostmcp.AuthorityStatus{Ready: status.Ready, DisconnectedAt: status.DisconnectedAt, Epoch: status.Epoch, Changed: status.Changed}
	})
	if r.executionForwarder == nil {
		return
	}
	tools := executionTools(core.ForwardExecution, core.ForwardPluginTransfer, networks, mcpServers, storage)
	tools = withCapability(tools, core.CapabilityEnabled, "mcp", executionipc.MCPCall, executionipc.MCPList)
	tools = withDaemonCopy(tools, core, environmentID)
	tools = withCapability(tools, core.CapabilityEnabled, "file", executionipc.EnvCopy)
	exec := withExecCapability(daemonExec(core), core.CapabilityEnabled)
	r.executionForwarder.attach(tools, exec)
}

func withCapability(next executionipc.Handler, enabled func(string) bool, capability string, operations ...executionipc.Operation) executionipc.Handler {
	return func(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		for _, operation := range operations {
			if request.Operation == operation && !enabled(capability) {
				return nil, executionipc.ErrUnavailable
			}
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
