package search

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
)

// BenchmarkIgnoreDepth samples live heap while every ancestor still has a
// sibling to check. This is not a peak or a per-search memory limit.
func BenchmarkIgnoreDepth(b *testing.B) {
	for _, mode := range []string{"root", "overrides"} {
		b.Run(mode, func(b *testing.B) {
			root := b.TempDir()
			write := func(name, data string) {
				b.Helper()
				path := filepath.Join(root, name)
				if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
					b.Fatal(err)
				}
				if err := os.WriteFile(path, []byte(data), 0644); err != nil {
					b.Fatal(err)
				}
			}
			write(".git/HEAD", "ref: refs/heads/main\n")
			write(".git/objects/keep", "")
			write(".git/refs/keep", "")
			var want []string
			for i := 0; i < 24; i++ {
				dir := strings.Repeat("a/", i)
				write(dir+"z.txt", "")
				if mode == "root" && i > 0 {
					continue
				}
				var rules strings.Builder
				for j := 0; j < 128; j++ {
					fmt.Fprintf(&rules, "cache-%02d-%03d.log\n", i, j)
				}
				if i%2 == 0 {
					rules.WriteString("z.txt\n")
				} else {
					rules.WriteString("!z.txt\n")
					want = append(want, dir+"z.txt")
				}
				write(dir+".gitignore", rules.String())
			}
			probe := strings.Repeat("a/", 23) + "probe.txt"
			write(probe, "")
			want = append(want, probe)
			slices.Reverse(want)
			live := func() int64 {
				runtime.GC()
				var stats runtime.MemStats
				runtime.ReadMemStats(&stats)
				return int64(stats.HeapAlloc)
			}
			var total int64
			for b.Loop() {
				var got []string
				before := live()
				result, err := walkOrdered(b.Context(), root, "**/*.txt", defaultDirReader, func(rel string) (bool, error) {
					if rel == probe {
						total += live() - before
					}
					got = append(got, rel)
					return false, nil
				})
				if err != nil || result.budgetReason != "" || !slices.Equal(got, want) {
					b.Fatalf("got %v, want %v; budget=%q err=%v", got, want, result.budgetReason, err)
				}
			}
			b.ReportMetric(float64(total)/float64(b.N), "live-B/op")
		})
	}
}
