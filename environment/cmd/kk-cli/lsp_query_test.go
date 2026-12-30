package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
)

func TestLocalLSPManagementRequiresOwnerGrantForUninstall(t *testing.T) {
	servers, err := lsp.NewLocalService(lsp.LocalOptions{DataDir: t.TempDir()}, nil, lsp.PoolOptions{})
	if err != nil {
		t.Fatal(err)
	}
	defer servers.Close()
	registry := new(executionipc.Registry)
	forward := func(_ context.Context, id executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if id.ExecutionID != 18 || id.ControlID != 19 || req.Operation != "cli.capabilities" || len(req.Args) != 0 {
			t.Error("unexpected authorization request")
		}
		return json.RawMessage(`{"operations":["lsp.list","lsp.install","lsp.uninstall"]}`), nil
	}
	server, err := executionipc.Listen(registry, executionTools(forward, nil, nil, nil, servers, nil), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	issue := func(owner bool) string {
		handle, revoke, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: 18, ControlID: 19, CWD: t.TempDir(), EnvironmentOwner: owner})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(revoke)
		return handle
	}
	member, owner := issue(false), issue(true)
	call := func(handle string, op executionipc.Operation, args ...string) (json.RawMessage, error) {
		return executionipc.Call(t.Context(), server.Addr(), handle, executionipc.Request{Operation: op, Args: args})
	}
	data, err := call(member, executionipc.LSPList)
	var items []lsp.ServerInfo
	if err != nil || json.Unmarshal(data, &items) != nil || !slices.ContainsFunc(items, func(info lsp.ServerInfo) bool { return info.ID == "gopls" }) {
		t.Fatalf("inventory: %s %v", data, err)
	}
	if _, err := call(member, executionipc.LSPInstall, "gopls"); err == nil || !strings.Contains(err.Error(), "NO_INSTALL_PLAN") {
		t.Fatalf("unverified installation: %v", err)
	}
	for _, args := range [][]string{{"gopls"}, {"gopls", "--owner", "true"}} {
		if _, err := call(member, executionipc.LSPUninstall, args...); !errors.Is(err, executionipc.ErrForbidden) {
			t.Fatalf("member uninstall: %v", err)
		}
	}
	data, err = call(owner, executionipc.LSPUninstall, "gopls")
	var removed struct {
		Info    lsp.ServerInfo
		Changed *bool
	}
	if err != nil || json.Unmarshal(data, &removed) != nil || removed.Info.ID != "gopls" || removed.Changed == nil || *removed.Changed {
		t.Fatalf("owner uninstall: %s %v", data, err)
	}
}

func TestLocalLSPRequiresCurrentOperation(t *testing.T) {
	dir := t.TempDir()
	servers, err := lsp.NewLocalService(lsp.LocalOptions{DataDir: dir}, nil, lsp.PoolOptions{})
	if err != nil {
		t.Fatal(err)
	}
	defer servers.Close()
	grants := json.RawMessage(`{"operations":["lsp.list"]}`)
	handler := executionTools(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		return grants, nil
	}, nil, nil, nil, servers, nil)
	identity := executionipc.Identity{ExecutionID: 18, ControlID: 19, CWD: dir, EnvironmentOwner: true}
	list := executionipc.Request{Operation: executionipc.LSPList}
	if _, err := handler(t.Context(), identity, list); err != nil {
		t.Fatal(err)
	}
	for _, op := range []executionipc.Operation{executionipc.LSPInstall, executionipc.LSPUninstall} {
		if _, err := handler(t.Context(), identity, executionipc.Request{Operation: op, Args: []string{"gopls"}}); !errors.Is(err, executionipc.ErrForbidden) {
			t.Errorf("%s with READ: %v", op, err)
		}
	}
	grants = json.RawMessage(`{"operations":["lsp.install","lsp.uninstall"]}`)
	file := filepath.Join(dir, "Main.java")
	for _, req := range []executionipc.Request{
		list,
		{Operation: executionipc.LSPGotoDefinition, Args: []string{file, "--line", "1"}},
		{Operation: executionipc.LSPWorkspaceSymbols, Args: []string{file, "--limit", "20", "--query", "Main"}},
		{Operation: executionipc.LSPJavaDecompile, Args: []string{file, "--target", filepath.Join(dir, "Main.class")}},
	} {
		if _, err := handler(t.Context(), identity, req); !errors.Is(err, executionipc.ErrForbidden) {
			t.Errorf("%s without READ: %v", req.Operation, err)
		}
	}
}

// The CLI resolves paths against its own directory; everything else, including a printed
// Java location, reaches the Daemon unchanged and its diagnostic reaches the user.
func TestLSPQueryCLI(t *testing.T) {
	cwd := t.TempDir()
	t.Chdir(cwd)
	registry := new(executionipc.Registry)
	requests := make(chan executionipc.Request, 1)
	server, err := executionipc.Listen(registry, func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if slices.Contains(request.Args, "2") && request.Operation == executionipc.LSPGotoDefinition {
			return nil, executionipc.Diagnostic("line must be a positive integer")
		}
		requests <- request
		return json.Marshal("result\nsecond line")
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, "")
	invoke := func(args ...string) (string, error) {
		var out bytes.Buffer
		err := run(t.Context(), append([]string{"lsp"}, args...), &out, nil)
		return out.String(), err
	}
	if out, err := invoke("goto-definition", "main.go", "--line", "1"); out != "" || !errors.Is(err, executionipc.ErrExecutionRequired) {
		t.Fatalf("without handle: output=%q error=%v, want execution required", out, err)
	}
	identity := executionipc.Identity{ExecutionID: 18, ControlID: 19, CWD: t.TempDir()}
	handle, revoke, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv(executionipc.HandleEnv, handle)
	const jdtResult = "declaration: jdt://contents/pkg/Foo.class:1:2"
	for _, tc := range []struct {
		args []string
		op   executionipc.Operation
		want []string
	}{
		{[]string{"goto-definition", "main.go", "--line", "1"}, executionipc.LSPGotoDefinition, []string{filepath.Join(cwd, "main.go"), "--line", "1"}},
		{[]string{"workspace-symbols", "main.go", "--query", "-name"}, executionipc.LSPWorkspaceSymbols, []string{filepath.Join(cwd, "main.go"), "--limit", "20", "--query", "-name"}},
		{[]string{"java-decompile", "Main.java", "--target", "Foo.class"}, executionipc.LSPJavaDecompile, []string{filepath.Join(cwd, "Main.java"), "--target", filepath.Join(cwd, "Foo.class")}},
		{[]string{"java-decompile", "Main.java", "--target", jdtResult}, executionipc.LSPJavaDecompile, []string{filepath.Join(cwd, "Main.java"), "--target", jdtResult}},
	} {
		if out, err := invoke(tc.args...); out != "result\nsecond line\n" || err != nil {
			t.Fatalf("%v: output=%q error=%v", tc.args, out, err)
		}
		if got := <-requests; got.Operation != tc.op || !slices.Equal(tc.want, got.Args) {
			t.Fatalf("%v: request=%+v, want %s %v", tc.args, got, tc.op, tc.want)
		}
	}
	if out, err := invoke("goto-definition", "main.go", "--line", "0"); out != "" || err == nil || !strings.HasPrefix(err.Error(), "usage:") {
		t.Fatalf("rejected line: output=%q error=%v, want local syntax rejection", out, err)
	}
	if out, err := invoke("goto-definition", "main.go", "--line", "2"); out != "" || err == nil || err.Error() != "line must be a positive integer" {
		t.Fatalf("daemon diagnostic: output=%q error=%v", out, err)
	}
	revoke()
	if out, err := invoke("goto-definition", "main.go", "--line", "1"); out != "" || !errors.Is(err, executionipc.ErrExecutionRequired) {
		t.Fatalf("revoked handle: output=%q error=%v, want execution required", out, err)
	}
}
