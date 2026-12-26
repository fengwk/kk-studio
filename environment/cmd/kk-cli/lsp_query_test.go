package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// The CLI resolves local paths using its own cwd and keeps Java result lines intact.
func TestLSPQueryCLI(t *testing.T) {
	cwd := t.TempDir()
	t.Chdir(cwd)
	const definition executionipc.Operation = "lsp.goto-definition"
	const symbols executionipc.Operation = "lsp.workspace-symbols"
	const decompile executionipc.Operation = "lsp.java-decompile"
	registry := new(executionipc.Registry)
	requests := make(chan executionipc.Request, 1)
	server, err := executionipc.Listen(registry, func(_ context.Context, _ executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		requests <- request
		return json.Marshal("result\nsecond line")
	})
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
	if out, err := invoke("goto-definition", "main.go", "1"); out != "" || !errors.Is(err, executionipc.ErrExecutionRequired) {
		t.Fatalf("without handle: output=%q error=%v, want execution required", out, err)
	}
	identity := executionipc.Identity{ExecutionID: "execution", TurnID: "turn", CWD: t.TempDir()}
	handle, err := registry.Issue(identity)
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
		{[]string{"goto-definition", "main.go", "1"}, definition, []string{filepath.Join(cwd, "main.go"), "1"}},
		{[]string{"workspace-symbols", "main.go", "-name", "0"}, symbols, []string{filepath.Join(cwd, "main.go"), "-name", "0"}},
		{[]string{"java-decompile", "Main.java", "Foo.class"}, decompile, []string{filepath.Join(cwd, "Main.java"), filepath.Join(cwd, "Foo.class")}},
		{[]string{"java-decompile", "Main.java", "file:///Foo.class"}, decompile, []string{filepath.Join(cwd, "Main.java"), "file:///Foo.class"}},
		{[]string{"java-decompile", "Main.java", jdtResult}, decompile, []string{filepath.Join(cwd, "Main.java"), jdtResult}},
	} {
		if out, err := invoke(tc.args...); out != "result\nsecond line\n" || err != nil {
			t.Fatalf("%v: output=%q error=%v", tc.args, out, err)
		}
		if got := <-requests; got.Operation != tc.op || !reflect.DeepEqual(tc.want, got.Args) {
			t.Fatalf("%v: request=%+v, want %s %v", tc.args, got, tc.op, tc.want)
		}
	}
	for _, args := range [][]string{
		{"goto-definition", "main.go"},
		{"goto-definition", "main.go", "0"},
		{"goto-definition", "main.go", "1", "0"},
		{"workspace-symbols", "main.go", "name", "501"},
		{"java-decompile", "Main.java", "Foo.class", "extra"},
	} {
		if out, err := invoke(args...); out != "" || err == nil || !strings.HasPrefix(err.Error(), "usage:") {
			t.Fatalf("%v: output=%q error=%v, want usage error", args, out, err)
		}
	}
	registry.Revoke(handle)
	if out, err := invoke("goto-definition", "main.go", "1"); out != "" || !errors.Is(err, executionipc.ErrExecutionRequired) {
		t.Fatalf("revoked handle: output=%q error=%v, want execution required", out, err)
	}
}
