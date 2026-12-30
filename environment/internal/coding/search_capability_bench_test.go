package coding

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

// Hold total input bytes constant while varying the number of paths. The
// no-match workload scans all files without mixing in spill publication costs.
func BenchmarkGrepCapabilityWorkspace(b *testing.B) {
	const totalLines = 1024000
	line := append(bytes.Repeat([]byte("x"), 50), '\n')
	for _, count := range []int{100, 10240} {
		b.Run(fmt.Sprintf("files_%d", count), func(b *testing.B) {
			root := b.TempDir()
			manager, err := temp.Open(b.TempDir(), "00000000-0000-4000-8000-000000000000", 101)
			if err != nil {
				b.Fatal(err)
			}
			provider := Provider{Temp: manager}
			content := bytes.Repeat(line, totalLines/count)
			for i := range count {
				path := filepath.Join(root, fmt.Sprintf("file_%05d.txt", i))
				if err := os.WriteFile(path, content, 0600); err != nil {
					b.Fatal(err)
				}
			}
			call := runtime.CapabilityCall{InvocationID: "grep-workspace", Arguments: mustJSON(map[string]any{
				"path": root, "pattern": "needle", "literal": true,
			})}
			b.SetBytes(int64(len(content)) * int64(count))
			b.ReportAllocs()
			for b.Loop() {
				result, err := provider.grepCapability(context.Background(), call, runtime.CapabilityContext{})
				if err != nil || result.Error || len(result.Contents) != 1 || result.Contents[0].Text != "No matches found" {
					b.Fatalf("grep result = %+v, %v", result, err)
				}
			}
		})
	}
}
