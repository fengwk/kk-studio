package lsp

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Measure steady-state query cost with real files and a local JSON-RPC peer,
// without language-server indexing or start-up in the timed section.
func BenchmarkWorkspaceSymbolsOpenDocuments(b *testing.B) {
	text := strings.Repeat("// sample workspace document\n", 2048)
	for _, count := range []int{1, 16, 64} {
		b.Run(fmt.Sprintf("docs_%d", count), func(b *testing.B) {
			root := b.TempDir()
			ctx := context.Background()
			client, err := Launch(ctx, ServerConfig{ID: "go", Command: []string{"fake"}}, root, "/fake", &fakeSupervisor{symbolCount: 1}, nil)
			if err != nil {
				b.Fatal(err)
			}
			b.Cleanup(func() {
				if err := client.Stop(time.Second); err != nil {
					b.Error(err)
				}
			})
			if err := client.Initialize(ctx, time.Second); err != nil {
				b.Fatal(err)
			}
			for i := range count {
				path := filepath.Join(root, fmt.Sprintf("doc_%d.go", i))
				if err := os.WriteFile(path, []byte(text), 0600); err != nil {
					b.Fatal(err)
				}
				if err := client.Sync(path); err != nil {
					b.Fatal(err)
				}
			}
			b.ReportAllocs()
			for b.Loop() {
				if symbols, err := client.WorkspaceSymbols(ctx, "Sample", 1); err != nil || len(symbols) != 1 {
					b.Fatalf("workspace symbols = %v, %v", symbols, err)
				}
			}
		})
	}
}
