package lsp

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
)

// Verifies service-level client accounting and file refresh routing.
func TestService_ActiveClientCount(t *testing.T) {
	root := t.TempDir()
	executable := filepath.Join(root, "fake-lsp")
	if err := os.WriteFile(executable, []byte("fake"), 0700); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(root, "main.go")
	if err := os.WriteFile(file, []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	discovery, err := NewDiscovery([]config.LSPServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}, ResolverOptions{})
	if err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	service := NewService(discovery, supervisor, PoolOptions{IdleTimeout: time.Hour})
	support := service.Support(file)
	if !support.Supported || !support.Available || support.Language == nil || *support.Language != "go" {
		t.Fatalf("support = %#v", support)
	}
	if service.Pool.ActiveClientCount() != 0 {
		t.Fatal("new service has an active client")
	}
	result, err := service.GotoDefinition(context.Background(), file, 1, 1)
	if err != nil || result != filepath.FromSlash("/tmp/target.go")+":3:5" {
		t.Fatalf("definition = %q, %v", result, err)
	}
	if service.Pool.ActiveClientCount() != 1 || supervisor.starts != 1 {
		t.Fatalf("clients=%d starts=%d", service.Pool.ActiveClientCount(), supervisor.starts)
	}
	service.FileChanged(file)
	if err := service.Close(); err != nil {
		t.Fatal(err)
	}
	if service.Pool.ActiveClientCount() != 0 {
		t.Fatal("closed service still reports active clients")
	}
}
