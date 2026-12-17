package lsp

import (
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
)

// Verifies configured declaration order selects the first extension match.
func TestDiscovery_ConfigOrderWins(t *testing.T) {
	discovery, err := NewDiscovery([]config.LSPServerConfig{{ID: "first", Extensions: []string{".x"}}, {ID: "second", Extensions: []string{".x"}}}, ResolverOptions{})
	if err != nil {
		t.Fatal(err)
	}
	server, ok := discovery.Server("/tmp/source.X")
	if !ok || server.ID != "first" {
		t.Fatalf("server = %#v, %v; declaration order must win", server, ok)
	}
}
