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
	SpaceInspect        Operation = "space.inspect"
	SessionHistory      Operation = "session.history"
	SessionExport       Operation = "session.export"
	EnvList             Operation = "env.list"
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

func (op Operation) valid() bool {
	switch op {
	case SpaceInspect, SessionHistory, SessionExport, EnvList, EnvCopy, EnvExec, MCPList, MCPCall, PluginList, PluginCall:
		return true
	default:
		return op.IsLSPQuery()
	}
}

func (op Operation) IsLSPQuery() bool {
	return op == LSPGotoDefinition || op == LSPWorkspaceSymbols || op == LSPJavaDecompile
}

type Identity struct {
	ExecutionID string
	TurnID      string
	CWD         string
}

type grant struct {
	identity Identity
	ctx      context.Context
	cancel   context.CancelFunc
}

// Registry keeps grants only in memory. Its zero value is ready to use.
type Registry struct {
	mu     sync.RWMutex
	grants map[string]*grant
}

// Issue creates a separate bearer for this invocation or turn.
func (r *Registry) Issue(identity Identity) (string, error) {
	return r.issue(context.Background(), identity)
}

func (r *Registry) issue(parent context.Context, identity Identity) (string, error) {
	if identity.ExecutionID == "" || identity.TurnID == "" {
		return "", errors.New("executionId and turnId are required")
	}
	if identity.CWD == "" || !filepath.IsAbs(identity.CWD) || strings.IndexByte(identity.CWD, 0) >= 0 {
		return "", errors.New("cwd must be an absolute path without NUL")
	}
	ctx, cancel := context.WithCancel(parent)
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.grants == nil {
		r.grants = make(map[string]*grant)
	}
	for {
		var secret [32]byte
		_, _ = rand.Read(secret[:]) // crypto/rand aborts if entropy is unavailable.
		handle := base64.RawURLEncoding.EncodeToString(secret[:])
		if r.grants[handle] == nil {
			r.grants[handle] = &grant{identity: identity, ctx: ctx, cancel: cancel}
			return handle, nil
		}
	}
}

// Revoke invalidates a bearer at logical completion, loss of authority, or abandoned waiting.
// It also cancels handler contexts for calls already admitted under the grant.
func (r *Registry) Revoke(handle string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if g := r.grants[handle]; g != nil {
		delete(r.grants, handle)
		g.cancel()
	}
}

func (r *Registry) lookup(handle string) *grant {
	r.mu.RLock()
	defer r.mu.RUnlock()
	grant := r.grants[handle]
	if grant != nil && grant.ctx.Err() != nil {
		return nil
	}
	return grant
}

func validHandle(value string) bool {
	if len(value) != base64.RawURLEncoding.EncodedLen(32) {
		return false
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(value)
	return err == nil && len(decoded) == 32
}
