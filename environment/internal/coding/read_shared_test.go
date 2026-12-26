package coding

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

// Source and KK-specific deviations are recorded in the shared fixture.
func TestSharedReadWindows(t *testing.T) {
	data, err := os.ReadFile("testdata/read-windows.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		Cases []struct {
			Name, Unit, Error, ExpectedGo              string
			Count, Limit, Column, NextLine, NextColumn int
			Body                                       []string
		}
	}
	if err := json.Unmarshal(data, &fixture); err != nil {
		t.Fatal(err)
	}
	for _, c := range fixture.Cases {
		t.Run(c.Name, func(t *testing.T) {
			input := strings.Repeat(c.Unit, c.Count)
			// The fixture's zero limit denotes an omitted JSON argument.
			limit := c.Limit
			if limit == 0 {
				limit = DefaultReadLimit
			}
			window, err := ReadTextWindowReader(strings.NewReader(input), WindowOptions{Path: "p", Offset: 1, Limit: limit, ColumnOffset: c.Column})
			if c.Error != "" {
				if err == nil || err.Error() != c.Error {
					t.Fatalf("error=%v, want %s", err, c.Error)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if formatTextWindow("p", window) != c.ExpectedGo {
				t.Fatal("complete output mismatch")
			}
			if window.Body != numberedLines(c.Body, 1) || window.Truncated != (c.NextLine > 0) {
				t.Fatal("body or truncation mismatch")
			}
			if c.NextLine > 0 && (window.NextLine != c.NextLine || window.NextColumn != c.NextColumn) {
				t.Fatalf("continuation=%d:%d", window.NextLine, window.NextColumn)
			}
			if c.NextColumn > 1 {
				rest, err := ReadTextWindowReader(strings.NewReader(input), WindowOptions{Path: "p", Offset: c.NextLine, Limit: 2000, ColumnOffset: c.NextColumn})
				if err != nil {
					t.Fatal(err)
				}
				first := strings.SplitN(window.Body, "|", 2)[1]
				second := strings.SplitN(rest.Body, "|", 2)[1]
				if first+second != input {
					t.Fatal("continuation did not reconstruct input")
				}
			}
		})
	}
}
