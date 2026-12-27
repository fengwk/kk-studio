package search

import (
	"bytes"
	"context"
	binaryencoding "encoding/binary"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/text/encoding/simplifiedchinese"
)

func TestFindLimitDoesNotRetainUnboundedPaths(t *testing.T) {
	root := t.TempDir()
	for i := 0; i < 4096; i++ {
		if err := os.WriteFile(filepath.Join(root, fmt.Sprintf("%06d.txt", i)), []byte("x\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	outcome, err := FindContext(context.Background(), root, "*.txt", 1)
	if err != nil {
		t.Fatal(err)
	}
	if len(outcome.Results) != 1 || outcome.Results[0] != "000000.txt" || !outcome.LimitReached || outcome.StopReason != "LIMIT" {
		t.Fatalf("outcome=%#v", outcome)
	}
	if cap(outcome.Results) > 16 {
		t.Fatalf("find retained backing array of cap=%d for limit=1 (memory amplification)", cap(outcome.Results))
	}
}

func TestGrepDenseMatchesStopAtLimitWithoutFullFileAlloc(t *testing.T) {
	root := t.TempDir()
	file := filepath.Join(root, "dense.txt")

	cases := []struct {
		name      string
		pattern   string
		literal   bool
		data      []byte
		wantLen   int
		maxAllocB uint64
	}{
		{
			name:      "dense-literal-lines",
			pattern:   "x",
			literal:   true,
			data:      bytes.Repeat([]byte("x\n"), 131072),
			wantLen:   1,
			maxAllocB: 512 << 10,
		},
		{
			name:      "regex-dot-long-line",
			pattern:   ".",
			literal:   false,
			data:      bytes.Repeat([]byte("x"), 262144),
			wantLen:   1,
			maxAllocB: 1 << 20,
		},
		{
			name:      "multiline-dotall-dense",
			pattern:   "(?s).",
			literal:   false,
			data:      bytes.Repeat([]byte("x"), 262144),
			wantLen:   1,
			maxAllocB: 1 << 20,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if err := os.WriteFile(file, tc.data, 0o600); err != nil {
				t.Fatal(err)
			}
			// Warm up pooled buffers before measuring.
			if _, err := GrepContextWithReadLease(context.Background(), file, tc.pattern, tc.literal, false, "", 1, unmanagedReadLease); err != nil {
				t.Fatal(err)
			}
			runtime.GC()
			var before, after runtime.MemStats
			runtime.ReadMemStats(&before)
			outcome, err := GrepContextWithReadLease(context.Background(), file, tc.pattern, tc.literal, false, "", 1, unmanagedReadLease)
			runtime.ReadMemStats(&after)
			if err != nil {
				t.Fatal(err)
			}
			if len(outcome.Results) != tc.wantLen || !outcome.LimitReached {
				t.Fatalf("outcome len=%d limitReached=%v wantLen=%d", len(outcome.Results), outcome.LimitReached, tc.wantLen)
			}
			allocBytes := after.TotalAlloc - before.TotalAlloc
			if allocBytes > tc.maxAllocB {
				t.Fatalf("%s allocated %d bytes for limit=1 (budget %d bytes)", tc.name, allocBytes, tc.maxAllocB)
			}
		})
	}
}

func TestGrepSingleLineVsMultilineLimitCounting(t *testing.T) {
	root := t.TempDir()
	file := filepath.Join(root, "lines.txt")
	if err := os.WriteFile(file, bytes.Repeat([]byte("x\n"), 4096), 0o600); err != nil {
		t.Fatal(err)
	}

	// Single-line limit counts matching lines (1 line for limit=1).
	single, err := GrepContextWithReadLease(context.Background(), file, "x", true, false, "", 1, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	if len(single.Results) != 1 || single.ResultCount != 1 || !single.LimitReached {
		t.Fatalf("single-line outcome=%#v", single)
	}

	// Multiline limit counts matches: one (?s).+ match covers all 4096 lines.
	multi, err := GrepContextWithReadLease(context.Background(), file, "(?s).+", false, false, "", 1, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	if len(multi.Results) != 4096 || multi.ResultCount != 4096 || !multi.LimitReached || multi.StopReason != "LIMIT" {
		t.Fatalf("multiline len=%d count=%d limit=%v stop=%q", len(multi.Results), multi.ResultCount, multi.LimitReached, multi.StopReason)
	}
}

func TestGrepLongLineExcerptAvoidsFullRuneSliceAllocation(t *testing.T) {
	root := t.TempDir()
	file := filepath.Join(root, "longline.txt")
	half := bytes.Repeat([]byte("a"), 2<<20)
	var buf bytes.Buffer
	buf.Write(half)
	buf.WriteString("NEEDLE")
	buf.Write(half)
	buf.WriteByte('\n')
	if err := os.WriteFile(file, buf.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}

	// Warm up before measuring.
	if _, err := GrepContextWithReadLease(context.Background(), file, "NEEDLE", true, false, "", 1, unmanagedReadLease); err != nil {
		t.Fatal(err)
	}
	runtime.GC()
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	outcome, err := GrepContextWithReadLease(context.Background(), file, "NEEDLE", true, false, "", 1, unmanagedReadLease)
	runtime.ReadMemStats(&after)
	if err != nil {
		t.Fatal(err)
	}
	if len(outcome.Results) != 1 || !strings.Contains(outcome.Results[0], "NEEDLE") || !strings.Contains(outcome.Results[0], "... ") || !strings.HasSuffix(outcome.Results[0], " ... (line truncated to 500 chars)") {
		t.Fatalf("unexpected excerpt: %q", outcome.Results)
	}
	allocBytes := after.TotalAlloc - before.TotalAlloc
	if allocBytes > 2<<20 {
		t.Fatalf("long line grep allocated %d bytes (expected streaming/byte-bounded excerpt < 2 MiB)", allocBytes)
	}
}

func TestGrepLongLineChunkBoundaryAndNearEndExcerpts(t *testing.T) {
	root := t.TempDir()
	cases := []struct {
		name       string
		line       string
		pattern    string
		ignoreCase bool
		wantPrefix string
		wantSuffix string
	}{
		{
			name:       "cross-64KiB-chunk-boundary",
			line:       strings.Repeat("a", streamLineChunkBytes-3) + "NEEDLE" + strings.Repeat("b", 1000),
			pattern:    "needle",
			ignoreCase: true,
			wantPrefix: "... " + strings.Repeat("a", 220) + "NEEDLE" + strings.Repeat("b", 214),
			wantSuffix: " ... (line truncated to 500 chars)",
		},
		{
			name:       "near-end-of-long-line",
			line:       strings.Repeat("x", streamLineChunkBytes+5000) + "TAIL",
			pattern:    "TAIL",
			ignoreCase: false,
			wantPrefix: "... " + strings.Repeat("x", 436) + "TAIL",
			wantSuffix: "TAIL",
		},
		{
			name:       "utf8-multibyte-cross-chunk",
			line:       strings.Repeat("界", streamLineChunkBytes/3+10) + "针头" + strings.Repeat("界", 500),
			pattern:    "针头",
			ignoreCase: false,
			wantPrefix: "... " + strings.Repeat("界", 220) + "针头" + strings.Repeat("界", 218),
			wantSuffix: " ... (line truncated to 500 chars)",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			path := filepath.Join(root, tc.name+".txt")
			if err := os.WriteFile(path, []byte(tc.line+"\n"), 0o600); err != nil {
				t.Fatal(err)
			}
			outcome, err := GrepContextWithReadLease(context.Background(), path, tc.pattern, true, tc.ignoreCase, "", 1, unmanagedReadLease)
			if err != nil {
				t.Fatal(err)
			}
			if len(outcome.Results) != 1 {
				t.Fatalf("results=%v", outcome.Results)
			}
			// The path itself contains a colon on Windows.
			_, excerpt, ok := strings.Cut(outcome.Results[0], filepath.Base(path)+":1:")
			if !ok {
				t.Fatalf("unexpected record format: %q", outcome.Results[0])
			}
			if !strings.HasPrefix(excerpt, tc.wantPrefix) || !strings.HasSuffix(excerpt, tc.wantSuffix) {
				t.Fatalf("excerpt=%q want prefix=%q suffix=%q", excerpt, tc.wantPrefix, tc.wantSuffix)
			}
		})
	}
}

func TestGrepRegexOversizedSingleLineReportedInTooLarge(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "minified.js")
	// Single line exceeding maxRegexLineBytes (4 MiB) must be classified in TooLarge rather than OOM or silent skip.
	if err := os.WriteFile(path, bytes.Repeat([]byte("a"), maxRegexLineBytes+1024), 0o600); err != nil {
		t.Fatal(err)
	}
	outcome, err := GrepContextWithReadLease(context.Background(), root, "needle[0-9]+", false, false, "", 10, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	if outcome.TooLargeCount != 1 || !reflect.DeepEqual(outcome.TooLarge, []string{"minified.js"}) {
		t.Fatalf("outcome=%#v want TooLarge=[minified.js] count=1", outcome)
	}
}

func TestGrepSpecialEncodingsStreaming(t *testing.T) {
	root := t.TempDir()

	// Declared GBK XML file.
	gbkText, err := simplifiedchinese.GBK.NewEncoder().Bytes([]byte("<?xml version=\"1.0\" encoding=\"GBK\"?>\n<tag>中文目标</tag>\n"))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "a_gbk.xml"), gbkText, 0o600); err != nil {
		t.Fatal(err)
	}

	// UTF-16LE BOM file with CRLF.
	var utf16Buf bytes.Buffer
	utf16Buf.Write([]byte{0xff, 0xfe})
	for _, r := range "line1\r\n目标行\r\n" {
		var b [2]byte
		binaryencoding.LittleEndian.PutUint16(b[:], uint16(r))
		utf16Buf.Write(b[:])
	}
	if err := os.WriteFile(filepath.Join(root, "b_utf16.txt"), utf16Buf.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}

	// Binary file containing target after NUL.
	if err := os.WriteFile(filepath.Join(root, "c_bin.dat"), []byte{0x00, 'x', 'y'}, 0o600); err != nil {
		t.Fatal(err)
	}

	outcome, err := GrepContextWithReadLease(context.Background(), root, "目标", true, false, "", 10, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	want := []string{"a_gbk.xml:2:<tag>中文目标</tag>", "b_utf16.txt:2:目标行"}
	if !reflect.DeepEqual(outcome.Results, want) || outcome.BinaryCount != 1 {
		t.Fatalf("outcome=%#v want results=%v binary=1", outcome, want)
	}
}

func TestGrepBoundsRejectedAndTooLargePathSamples(t *testing.T) {
	root := t.TempDir()
	for i := 0; i < 20; i++ {
		name := fmt.Sprintf("bad-%02d.html", i)
		if err := os.WriteFile(filepath.Join(root, name), []byte(`<meta charset="utf-16le">target`), 0o600); err != nil {
			t.Fatal(err)
		}
		big, err := os.Create(filepath.Join(root, fmt.Sprintf("big-%02d.txt", i)))
		if err != nil {
			t.Fatal(err)
		}
		if err := big.Truncate(maxMultilineFileBytes + 1); err != nil {
			big.Close()
			t.Fatal(err)
		}
		big.Close()
	}
	outcome, err := GrepContextWithReadLease(context.Background(), root, "target\nnext", true, false, "", 10, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	if outcome.RejectedCount != 20 || len(outcome.Rejected) != maxHintPaths {
		t.Fatalf("RejectedCount=%d len(Rejected)=%d", outcome.RejectedCount, len(outcome.Rejected))
	}
	if outcome.TooLargeCount != 20 || len(outcome.TooLarge) != maxHintPaths {
		t.Fatalf("TooLargeCount=%d len(TooLarge)=%d", outcome.TooLargeCount, len(outcome.TooLarge))
	}
}

func TestFindBoundsOversizedGitIgnoreAndGitMetadataReads(t *testing.T) {
	t.Run("oversized-gitignore", func(t *testing.T) {
		root := t.TempDir()
		if err := os.WriteFile(filepath.Join(root, "keep.txt"), []byte("ok\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(root, ".gitignore"), bytes.Repeat([]byte("# comment\n"), 220_000), 0o600); err != nil {
			t.Fatal(err)
		}
		outcome, err := FindContext(context.Background(), root, "*.txt", 10)
		if err != nil {
			t.Fatal(err)
		}
		if !outcome.Incomplete || outcome.StopReason != "BUDGET_EXCEEDED" || outcome.BudgetReason == "" {
			t.Fatalf("oversized .gitignore outcome=%#v want BUDGET_EXCEEDED", outcome)
		}
	})

	t.Run("oversized-git-pointer-file-ignored-as-invalid", func(t *testing.T) {
		root := t.TempDir()
		if err := os.WriteFile(filepath.Join(root, ".git"), bytes.Repeat([]byte("x"), int(maxGitPointerFileBytes)+1024), 0o600); err != nil {
			t.Fatal(err)
		}
		if got := findGitDir(root); got != "" {
			t.Fatalf("oversized .git file returned %q, want empty", got)
		}
	})

	t.Run("oversized-info-exclude", func(t *testing.T) {
		root := t.TempDir()
		for _, sub := range []string{"objects", "refs", "info"} {
			if err := os.MkdirAll(filepath.Join(root, ".git", sub), 0o700); err != nil {
				t.Fatal(err)
			}
		}
		if err := os.WriteFile(filepath.Join(root, ".git", "HEAD"), []byte("ref: refs/heads/main\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(root, ".git", "info", "exclude"), bytes.Repeat([]byte("*.tmp\n"), 220_000), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(root, "keep.txt"), []byte("ok\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		outcome, err := FindContext(context.Background(), root, "*.txt", 10)
		if err != nil {
			t.Fatal(err)
		}
		if !outcome.Incomplete || outcome.StopReason != "BUDGET_EXCEEDED" {
			t.Fatalf("oversized info/exclude outcome=%#v want BUDGET_EXCEEDED", outcome)
		}
	})
}

func TestSearchDiscoveryBudgetExhaustionReportsExplicitReason(t *testing.T) {
	root := t.TempDir()
	for i := 0; i < 60; i++ {
		if err := os.WriteFile(filepath.Join(root, fmt.Sprintf("f%03d.txt", i)), []byte("needle\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}

	oldMaxDir := maxDiscoveryDirEntries
	oldMaxTotal := maxDiscoveryTotalEntries
	oldMaxPending := maxDiscoveryPendingBytes
	t.Cleanup(func() {
		maxDiscoveryDirEntries = oldMaxDir
		maxDiscoveryTotalEntries = oldMaxTotal
		maxDiscoveryPendingBytes = oldMaxPending
	})

	maxDiscoveryDirEntries = 25
	outcome, err := FindContext(context.Background(), root, "*.txt", 100)
	if err != nil {
		t.Fatal(err)
	}
	if !outcome.Incomplete || outcome.StopReason != "BUDGET_EXCEEDED" || !strings.Contains(outcome.BudgetReason, "directory entry count") {
		t.Fatalf("dir-entry budget outcome=%#v", outcome)
	}

	maxDiscoveryDirEntries = oldMaxDir
	maxDiscoveryPendingBytes = 100
	outcome, err = GrepContextWithReadLease(context.Background(), root, "needle", true, false, "*.txt", 100, unmanagedReadLease)
	if err != nil {
		t.Fatal(err)
	}
	if !outcome.Incomplete || outcome.StopReason != "BUDGET_EXCEEDED" || !strings.Contains(outcome.BudgetReason, "discovery memory budget") {
		t.Fatalf("pending-bytes budget outcome=%#v", outcome)
	}
}

func TestSearchConcurrentCallsRaceAndCancelSafety(t *testing.T) {
	root := t.TempDir()
	for d := 0; d < 8; d++ {
		sub := filepath.Join(root, fmt.Sprintf("dir-%02d", d))
		if err := os.Mkdir(sub, 0o700); err != nil {
			t.Fatal(err)
		}
		for f := 0; f < 16; f++ {
			if err := os.WriteFile(filepath.Join(sub, fmt.Sprintf("file-%02d.txt", f)), []byte("alpha\nneedle\nomega\n"), 0o600); err != nil {
				t.Fatal(err)
			}
		}
	}

	var wg sync.WaitGroup
	errs := make(chan error, 24)
	for i := 0; i < 8; i++ {
		wg.Add(3)
		go func() {
			defer wg.Done()
			out, err := FindContext(context.Background(), root, "*.txt", 10)
			if err != nil || len(out.Results) != 10 || !out.LimitReached || out.Results[0] != "dir-00/file-00.txt" {
				errs <- fmt.Errorf("find unexpected: out=%#v err=%v", out, err)
			}
		}()
		go func() {
			defer wg.Done()
			out, err := GrepContextWithReadLease(context.Background(), root, "needle", true, false, "*.txt", 10, unmanagedReadLease)
			if err != nil || len(out.Results) != 10 || !out.LimitReached || out.Results[0] != "dir-00/file-00.txt:2:needle" {
				errs <- fmt.Errorf("grep unexpected: out=%#v err=%v", out, err)
			}
		}()
		go func(idx int) {
			defer wg.Done()
			if idx%2 == 0 {
				ctx, cancel := context.WithCancel(context.Background())
				cancel()
				if _, err := GrepContextWithReadLease(ctx, root, "needle", true, false, "", 10, unmanagedReadLease); !errors.Is(err, context.Canceled) {
					errs <- fmt.Errorf("canceled grep err=%v", err)
				}
			} else {
				ctx, cancel := context.WithDeadline(context.Background(), time.Unix(1, 0))
				defer cancel()
				out, err := FindContext(ctx, root, "*.txt", 10)
				if err != nil || !out.Incomplete || out.StopReason != "TIMED_OUT" {
					errs <- fmt.Errorf("timed out find out=%#v err=%v", out, err)
				}
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}
}

func BenchmarkGrepDenseLimitOne(b *testing.B) {
	root := b.TempDir()
	file := filepath.Join(root, "dense.txt")
	if err := os.WriteFile(file, bytes.Repeat([]byte("x\n"), 65536), 0o600); err != nil {
		b.Fatal(err)
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		out, err := GrepContextWithReadLease(context.Background(), file, "x", true, false, "", 1, unmanagedReadLease)
		if err != nil || len(out.Results) != 1 {
			b.Fatalf("out=%#v err=%v", out, err)
		}
	}
}

func BenchmarkGrepLongLineExcerpt(b *testing.B) {
	line := append(bytes.Repeat([]byte("a"), 1<<20), []byte("NEEDLE")...)
	line = append(line, bytes.Repeat([]byte("b"), 1<<20)...)
	pos := 1 << 20
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		got := centeredExcerptBytes(line, pos)
		if len(got) == 0 {
			b.Fatal("empty excerpt")
		}
	}
}

func BenchmarkFindLimitOne(b *testing.B) {
	root := b.TempDir()
	for i := 0; i < 1024; i++ {
		if err := os.WriteFile(filepath.Join(root, fmt.Sprintf("%04d.txt", i)), []byte("x\n"), 0o600); err != nil {
			b.Fatal(err)
		}
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		out, err := FindContext(context.Background(), root, "*.txt", 1)
		if err != nil || len(out.Results) != 1 {
			b.Fatalf("out=%#v err=%v", out, err)
		}
	}
}
