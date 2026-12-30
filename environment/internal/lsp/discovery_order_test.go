package lsp

import (
	"testing"

)

// Verifies configured declaration order selects the first extension match.
func TestDiscovery_ConfigOrderWins(t *testing.T) {
	discovery, err := NewDiscovery([]ServerConfig{{ID: "first", Extensions: []string{".x"}}, {ID: "second", Extensions: []string{".x"}}}, ResolverOptions{})
	if err != nil {
		t.Fatal(err)
	}
	server, ok := discovery.Server("/tmp/source.X")
	if !ok || server.ID != "first" {
		t.Fatalf("server = %#v, %v; declaration order must win", server, ok)
	}
}
