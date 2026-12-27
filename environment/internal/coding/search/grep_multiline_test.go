package search

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

func TestMultilineGrepCancelWithinMatch(t *testing.T) {
	file := filepath.Join(t.TempDir(), "many.txt")
	if err := os.WriteFile(file, bytes.Repeat([]byte("x\n"), 20000), 0600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	calls := 0
	_, err := GrepStreamWithReadLease(ctx, file, "(?s).+", false, false, "", 1, unmanagedReadLease, func(string) error {
		calls++
		cancel()
		return nil
	})
	if !errors.Is(err, context.Canceled) || calls != 1 {
		t.Fatalf("calls=%d err=%v", calls, err)
	}
}

func TestMultilineGrepDenseLineAndSeparators(t *testing.T) {
	data := []byte(strings.Repeat("界", 50000) + "\r\n甲\r乙\n丙")
	var got []string
	count, timeout, err := grepMultilineStream(t.Context(), data, "f", regexp.MustCompile("(?s)."), 50005, func(s string) error {
		got = append(got, s)
		return nil
	})
	if err != nil || timeout || count != 50005 || len(got) != 3 || got[0] != "f:1:"+strings.Repeat("界", excerptWindowRunes)+" ... (line truncated to 500 chars)" || got[1] != "f:2:甲" || got[2] != "f:3:乙" {
		t.Fatalf("count=%d timeout=%v err=%v lines=%q", count, timeout, err, got)
	}
}

func TestMultilineGrepMatchAtLongLineEnd(t *testing.T) {
	data := []byte(strings.Repeat("界", 600) + "\r\nnext")
	var got []string
	count, timeout, err := grepMultilineStream(t.Context(), data, "f", regexp.MustCompile(`\nnext`), 1, func(s string) error {
		got = append(got, s)
		return nil
	})
	if err != nil || timeout || count != 1 || len(got) != 2 || got[0] != "f:1:... "+strings.Repeat("界", excerptWindowRunes) || got[1] != "f:2:next" {
		t.Fatalf("count=%d timeout=%v err=%v lines=%q", count, timeout, err, got)
	}
}

func BenchmarkMultilineGrepDense(b *testing.B) {
	data := bytes.Repeat([]byte("x"), 1<<20)
	re := regexp.MustCompile("(?s).")
	for _, limit := range []int{100, 10000, 50000} {
		b.Run(fmt.Sprint(limit), func(b *testing.B) {
			b.ReportAllocs()
			for b.Loop() {
				calls := 0
				count, timeout, err := grepMultilineStream(b.Context(), data, "f", re, limit, func(string) error {
					calls++
					return nil
				})
				if count != limit || timeout || err != nil || calls != 1 {
					b.Fatal(count, timeout, err, calls)
				}
			}
		})
	}
	b.Run("FindAllIndex50000", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			re.FindAllIndex(data, 50000)
		}
	})
}

func BenchmarkMultilineGrepCancelWithinMatch(b *testing.B) {
	data := bytes.Repeat([]byte("x\n"), 20000)
	re := regexp.MustCompile("(?s).+")
	b.ReportAllocs()
	for b.Loop() {
		ctx, cancel := context.WithCancel(b.Context())
		calls := 0
		count, timeout, err := grepMultilineStream(ctx, data, "f", re, 1, func(string) error {
			calls++
			cancel()
			return nil
		})
		cancel()
		if count != 1 || timeout || !errors.Is(err, context.Canceled) || calls != 1 {
			b.Fatal(count, timeout, err, calls)
		}
	}
}
