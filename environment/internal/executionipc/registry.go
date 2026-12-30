// Package executionipc authorizes execution-scoped kk-cli calls on the local host.
package executionipc

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"path/filepath"
	"strings"
	"sync"
)

type Operation string

const (
	SpaceShow           Operation = "space.show"
	SpaceList           Operation = "space.list"
	ThreadHistory       Operation = "thread.history"
	ResourceDownload    Operation = "resource.download"
	LSPList             Operation = "lsp.list"
	LSPInstall          Operation = "lsp.install"
	LSPUninstall        Operation = "lsp.uninstall"
	WorkspaceInspect    Operation = "workspace.inspect"
	WorkspaceCheckpoint Operation = "workspace.checkpoint"
	WorkspaceDiff       Operation = "workspace.diff"
	ThreadStatus        Operation = "thread.status"
	SessionExport       Operation = "session.export"
	SessionCreate       Operation = "session.create"
	ThreadBranch        Operation = "thread.branch"
	ThreadSend          Operation = "thread.send"
	ThreadStop          Operation = "thread.stop"
	ThreadWait          Operation = "thread.wait"
	EnvCopy             Operation = "env.cp"
	EnvExec             Operation = "env.exec"
	MCPList             Operation = "mcp.list"
	MCPCall             Operation = "mcp.call"
	PluginList          Operation = "plugin.list"
	PluginCall          Operation = "plugin.call"
	LSPGotoDefinition   Operation = "lsp.goto-definition"
	LSPWorkspaceSymbols Operation = "lsp.workspace-symbols"
	LSPJavaDecompile    Operation = "lsp.java-decompile"
)

// callable reports whether the call endpoint serves the operation. env.exec streams from its own endpoint.
func (op Operation) callable() bool {
	switch op {
	case EnvCopy, MCPList, MCPCall, PluginList, PluginCall, ResourceDownload,
		LSPList, LSPInstall, LSPUninstall, LSPGotoDefinition, LSPWorkspaceSymbols, LSPJavaDecompile:
		return true
	default:
		_, ok := StudioExecutionSyntax(string(op))
		return ok
	}
}

type Identity struct {
	ExecutionID      int64
	ControlID        int64
	EnvironmentOwner bool
	CWD              string
}

// grant is valid until its context ends.
type grant struct {
	identity Identity
	ctx      context.Context
}

// Registry keeps grants only in memory. Its zero value is ready to use.
type Registry struct {
	mu     sync.RWMutex
	grants map[string]*grant
}

// Issue creates a bearer for one invocation or turn. It is valid until ctx ends or the caller
// revokes it at logical completion; both also cancel the calls already admitted under it.
func (r *Registry) Issue(ctx context.Context, identity Identity) (handle string, revoke func(), err error) {
	if identity.ExecutionID <= 0 || identity.ControlID <= 0 {
		return "", nil, errors.New("executionId and controlId are required")
	}
	if !filepath.IsAbs(identity.CWD) || strings.IndexByte(identity.CWD, 0) >= 0 {
		return "", nil, errors.New("cwd must be an absolute path without NUL")
	}
	var secret [32]byte
	_, _ = rand.Read(secret[:]) // crypto/rand aborts if entropy is unavailable.
	handle = base64.RawURLEncoding.EncodeToString(secret[:])
	ctx, cancel := context.WithCancel(ctx)
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.grants == nil {
		r.grants = make(map[string]*grant)
	}
	r.grants[handle] = &grant{identity: identity, ctx: ctx}
	return handle, func() {
		cancel()
		r.mu.Lock()
		defer r.mu.Unlock()
		delete(r.grants, handle)
	}, nil
}

func (r *Registry) lookup(handle string) *grant {
	r.mu.RLock()
	defer r.mu.RUnlock()
	if grant := r.grants[handle]; grant != nil && grant.ctx.Err() == nil {
		return grant
	}
	return nil
}

func validHandle(value string) bool {
	if len(value) != base64.RawURLEncoding.EncodedLen(32) {
		return false
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(value)
	return err == nil && len(decoded) == 32
}
