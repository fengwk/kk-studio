package lsp

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// Verifies oversized transport failures stop the current process and allow a clean rebuild.
func TestLSPTransport_OversizedResponseTerminatesAndRebuilds(t *testing.T) {
	root := t.TempDir()
	executable := filepath.Join(root, "fake-lsp")
	if err := os.WriteFile(executable, []byte("fake"), 0700); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(root, "main.go")
	if err := os.WriteFile(source, []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{oversizedMethod: "textDocument/definition", oversizedStarts: 1}
	facade := NewFacade(supervisor, PoolOptions{IdleTimeout: time.Hour})
	if err := publishServers(t, facade, []config.LSPServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
		t.Fatal(err)
	}
	if _, err := facade.Query(t.Context(), executionipc.LSPWorkspaceSymbols, []string{source, "main"}); err != nil {
		t.Fatal(err)
	}
	// Query resolves the source path before the pool selects a workspace root.
	resolved, err := filepath.EvalSymlinks(source)
	if err != nil {
		t.Fatal(err)
	}
	firstClient := facade.current.service.Pool.Client(resolved)
	if firstClient == nil {
		t.Fatal("query did not start a language server")
	}
	supervisor.mu.Lock()
	firstProcess := supervisor.process
	supervisor.mu.Unlock()

	if output, err := facade.Query(t.Context(), executionipc.LSPGotoDefinition, []string{source, "1"}); output != "" || err == nil || err.Error() != "LSP message of 67108865 bytes exceeds the 64 MiB limit" {
		t.Fatalf("oversized definition output=%q error=%v", output, err)
	}
	deadline := time.Now().Add(time.Second)
	for firstClient.IsAlive() && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if firstClient.IsAlive() || firstProcess.terminates.Load() != 1 {
		t.Fatalf("oversized response left client alive=%v, termination calls=%d", firstClient.IsAlive(), firstProcess.terminates.Load())
	}
	result, err := facade.Query(t.Context(), executionipc.LSPGotoDefinition, []string{source, "1"})
	if err != nil || result != filepath.FromSlash("/tmp/target.go")+":3:5" {
		t.Fatalf("rebuilt definition = %q, %v", result, err)
	}
	supervisor.mu.Lock()
	starts, currentProcess := supervisor.starts, supervisor.process
	supervisor.mu.Unlock()
	if starts != 2 || currentProcess == firstProcess {
		t.Fatalf("starts=%d, old process reused=%v", starts, currentProcess == firstProcess)
	}
	if err := facade.Close(); err != nil {
		t.Fatal(err)
	}
}
