package search

import (
	"context"
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
)

// naiveMultiline independently derives covered lines by byte-position lookup on
// CRLF-normalized text and renders excerpts from first uncovered match positions.
func naiveMultiline(data []byte, path string, re *regexp.Regexp, maxMatches int) (int, []string) {
	var normalized []byte
	for i := 0; i < len(data); i++ {
		if data[i] == '\r' && i+1 < len(data) && data[i+1] == '\n' {
			continue
		}
		normalized = append(normalized, data[i])
	}
	type lineSpan struct {
		start, end, number, nextStart int
	}
	var spans []lineSpan
	for start, number := 0, 1; start < len(normalized); number++ {
		end := start
		for end < len(normalized) && normalized[end] != '\n' && normalized[end] != '\r' {
			end++
		}
		nextStart := end
		if end < len(normalized) {
			nextStart++
			if normalized[end] == '\r' && nextStart < len(normalized) && normalized[nextStart] == '\n' {
				nextStart++
			}
		}
		spans = append(spans, lineSpan{start: start, end: end, number: number, nextStart: nextStart})
		start = nextStart
	}
	limit := -1
	if maxMatches > 0 {
		limit = maxMatches
	}
	locations := re.FindAllIndex(normalized, limit)
	seen := make(map[int]bool)
	var out []string
	for _, loc := range locations {
		for p := loc[0]; p < loc[1]; p++ {
			for idx, sp := range spans {
				if p >= sp.start && p < sp.nextStart {
					if !seen[idx] {
						seen[idx] = true
						line := normalized[sp.start:sp.end]
						offset := min(max(0, p-sp.start), len(line))
						out = append(out, fmt.Sprintf("%s:%d:%s", path, sp.number, centeredExcerptBytes(line, offset)))
					}
					break
				}
			}
		}
	}
	return len(locations), out
}

func TestMultilineGrepAgainstNaiveRandomized(t *testing.T) {
	patterns := []string{
		`(?s).+`, `(?s).*?`, `(?m)^`, `(?m)$`, `a*`, `a\nb`, `a\rb`, `(?s)a[\s\S]*?b`,
		`[\s\S]+`, `(?s).\n`, `\n`, `\r`, `[\r\n]+`, `x`, `^|$`, `(?s)^.+$`, `a?`, `\b`,
		`界+`, `(?s)\r?\n`, `(?m)^.*\n`,
	}
	atoms := []string{"a", "b", "x", "\n", "\r", "\r\n", "界", "é", "🙂"}
	limitChoices := []int{0, 1, 2, 3, 10, 50}

	// Search output uses the resolved path; macOS and Windows temp directories are aliases.
	dir, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	publicFile := filepath.Join(dir, "sample.txt")
	publicDisplay := filepath.ToSlash(publicFile)

	runCase := func(t *testing.T, data []byte, pat string, limit int, checkPublic bool) {
		t.Helper()
		re := regexp.MustCompile("(?m)(?:" + pat + ")")
		var got []string
		count, timeout, err := grepMultilineStream(context.Background(), append([]byte(nil), data...), "f", re, limit, func(s string) error {
			got = append(got, s)
			return nil
		})
		if timeout || err != nil {
			t.Fatalf("unexpected timeout=%v err=%v", timeout, err)
		}
		wantCount, want := naiveMultiline(data, "f", re, limit)
		if count != wantCount || !slices.Equal(got, want) {
			t.Fatalf("data=%q pat=%s limit=%d: got count=%d %q, want count=%d %q", data, pat, limit, count, got, wantCount, want)
		}

		if !checkPublic {
			return
		}
		if err := os.WriteFile(publicFile, data, 0o600); err != nil {
			t.Fatal(err)
		}
		out, err := collectGrep(context.Background(), publicFile, pat, false, false, "", limit, unmanagedReadLease)
		if err != nil {
			t.Fatalf("public grep: %v", err)
		}
		_, wantPublic := naiveMultiline(data, publicDisplay, regexp.MustCompile("(?m)(?:"+pat+")"), limit)
		limitReached := limit > 0 && wantCount >= limit
		wantStop := ""
		if limitReached {
			wantStop = "LIMIT"
		}
		if !slices.Equal(out.Results, wantPublic) || out.ResultCount != len(wantPublic) || out.LimitReached != limitReached || out.StopReason != wantStop {
			t.Fatalf("public data=%q pat=%s limit=%d: got count=%d results=%q limit=%v stop=%q, want %d %q %v %q", data, pat, limit, out.ResultCount, out.Results, out.LimitReached, out.StopReason, len(wantPublic), wantPublic, limitReached, wantStop)
		}
	}

	for _, tc := range []struct {
		data, pat string
		limit     int
	}{
		{"a\r\r\nb", `(?s).+`, 0},
		{"éé\r\na界xbaéxbb\n\r\r\n界éé", `\n`, 0},
		{"\r\n\r\n", `(?s).+`, 0},
		{"a\r\nb\na\nb", `a\nb`, 1},
		{"a\r\nb\na\nb", `(?s)a.b`, 3},
		{strings.Repeat("界", 600) + "\r\nnext\n", `(?s)界+\nnext`, 0},
	} {
		runCase(t, []byte(tc.data), tc.pat, tc.limit, true)
	}

	// Empty matches are scanner-only cases, not cross-line dispatch checks.
	runCase(t, []byte("abc"), `a*`, 0, false)
	runCase(t, nil, `a*`, 0, false)

	rng := rand.New(rand.NewSource(20261227))
	for iter := 0; iter < 20000; iter++ {
		n := rng.Intn(60)
		var data []byte
		for i := 0; i < n; i++ {
			data = append(data, atoms[rng.Intn(len(atoms))]...)
		}
		if iter%20 == 0 {
			data = append([]byte(strings.Repeat("界", 450)), data...)
			data = append(data, '\n', '\r', '\r', '\n')
		}
		pat := patterns[rng.Intn(len(patterns))]
		lim := limitChoices[rng.Intn(len(limitChoices))]
		runCase(t, data, pat, lim, iter%10 == 0 && crossLinePattern(pat, false, false))
	}
}
