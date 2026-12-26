package lsp

import (
	"os"
	"path/filepath"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// Rejects malformed IPC arguments before a language server can start.
func TestQueryRejectsInvalidArguments(t *testing.T) {
	root := t.TempDir()
	source := filepath.Join(root, "Source.java")
	if err := os.WriteFile(source, nil, 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	facade := NewFacade(supervisor, PoolOptions{})
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	if err := publishServers(t, facade, []config.LSPServerConfig{{ID: "java", Command: []string{executable}, Extensions: []string{".java"}}}); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := facade.Close(); err != nil {
			t.Error(err)
		}
	})
	cases := []struct {
		name string
		op   executionipc.Operation
		args []string
		want string
	}{
		{"unknown operation", "unknown", nil, "Unknown LSP operation"},
		{"missing line", executionipc.LSPGotoDefinition, []string{source}, "Expected <path> <line> [<character>]"},
		{"extra position", executionipc.LSPGotoDefinition, []string{source, "1", "1", "1"}, "Expected <path> <line> [<character>]"},
		{"blank path", executionipc.LSPGotoDefinition, []string{" ", "1"}, "path must be an absolute path"},
		{"relative path", executionipc.LSPGotoDefinition, []string{"Source.java", "1"}, "path must be an absolute path"},
		{"directory", executionipc.LSPWorkspaceSymbols, []string{root, "Source"}, "path must be a regular file"},
		{"missing path", executionipc.LSPWorkspaceSymbols, []string{filepath.Join(root, "Missing.java"), "Source"}, "path does not exist or is not accessible"},
		{"fractional line", executionipc.LSPGotoDefinition, []string{source, "1.5"}, "line must be a positive integer"},
		{"zero line", executionipc.LSPGotoDefinition, []string{source, "0"}, "line must be a positive integer"},
		{"negative character", executionipc.LSPGotoDefinition, []string{source, "1", "-1"}, "character must be a positive integer"},
		{"zero character", executionipc.LSPGotoDefinition, []string{source, "1", "0"}, "character must be a positive integer"},
		{"invalid character", executionipc.LSPGotoDefinition, []string{source, "1", "x"}, "character must be a positive integer"},
		{"missing query", executionipc.LSPWorkspaceSymbols, []string{source}, "Expected <path> <query> [<limit>]"},
		{"extra symbol argument", executionipc.LSPWorkspaceSymbols, []string{source, "Source", "1", "1"}, "Expected <path> <query> [<limit>]"},
		{"blank query", executionipc.LSPWorkspaceSymbols, []string{source, " "}, "query must not be blank"},
		{"negative limit", executionipc.LSPWorkspaceSymbols, []string{source, "Source", "-1"}, "limit must be an integer between 0 and 500"},
		{"high limit", executionipc.LSPWorkspaceSymbols, []string{source, "Source", "501"}, "limit must be an integer between 0 and 500"},
		{"fractional limit", executionipc.LSPWorkspaceSymbols, []string{source, "Source", "1.5"}, "limit must be an integer between 0 and 500"},
		{"missing target", executionipc.LSPJavaDecompile, []string{source}, "Expected <path> <target>"},
		{"extra target", executionipc.LSPJavaDecompile, []string{source, "jdt://contents/Source.class", "extra"}, "Expected <path> <target>"},
		{"blank target", executionipc.LSPJavaDecompile, []string{source, " "}, "target must not be blank"},
		{"relative target", executionipc.LSPJavaDecompile, []string{source, "Source.class"}, "target must be an absolute class path, a file:// URI, or a jdt:// URI"},
		{"invalid JDT URI", executionipc.LSPJavaDecompile, []string{source, "jdt://contents/%xx.class"}, "target must contain a valid jdt:// URI"},
		{"invalid file URI", executionipc.LSPJavaDecompile, []string{source, "file://remote/Source.class"}, "target must be a valid local file:// URI"},
		{"missing local target", executionipc.LSPJavaDecompile, []string{source, filepath.Join(root, "Missing.class")}, "target is not a readable class file"},
		{"target directory", executionipc.LSPJavaDecompile, []string{source, root}, "target is not a readable class file"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if output, err := facade.Query(t.Context(), tc.op, tc.args); output != "" || err == nil || err.Error() != tc.want {
				t.Fatalf("output=%q error=%v, want %q", output, err, tc.want)
			}
		})
	}
	if supervisor.starts != 0 {
		t.Fatalf("validation launched %d servers", supervisor.starts)
	}
}

// A blocked query consumes the fixed budget and sends protocol cancellation.
func TestQuery_DefaultTimeout(t *testing.T) {
	root := t.TempDir()
	source := filepath.Join(root, "main.go")
	if err := os.WriteFile(source, []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	synctest.Test(t, func(t *testing.T) {
		supervisor := &fakeSupervisor{blockMethod: "textDocument/definition"}
		facade := NewFacade(supervisor, PoolOptions{})
		if err := publishServers(t, facade, []config.LSPServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
			t.Fatal(err)
		}
		defer facade.Close()
		if _, err := facade.Query(t.Context(), executionipc.LSPWorkspaceSymbols, []string{source, "main"}); err != nil {
			t.Fatal(err)
		}
		start := time.Now()
		output, err := facade.Query(t.Context(), executionipc.LSPGotoDefinition, []string{source, "1"})
		if output != "" || err == nil || err.Error() != "Operation timed out" || time.Since(start) != 180*time.Second {
			t.Fatalf("output=%q error=%v elapsed=%v", output, err, time.Since(start))
		}
		select {
		case <-supervisor.process.cancelled:
		case <-time.After(time.Second):
			t.Fatal("language server did not receive cancellation")
		}
	})
}
