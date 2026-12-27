package coding

import (
	"fmt"
	"strings"
	"testing"
)

func TestNumberedDiffNoNewlineMarker(t *testing.T) {
	for _, test := range []struct {
		name, old, new, want string
	}{
		{
			name: "both missing newline",
			old:  "foo",
			new:  "bar",
			want: "- 1|foo\n\\ No newline at end of file\n+ 1|bar\n\\ No newline at end of file",
		},
		{
			name: "remove newline",
			old:  "foo\n",
			new:  "foo",
			want: "- 1|foo\n+ 1|foo\n\\ No newline at end of file",
		},
		{
			name: "add newline",
			old:  "foo",
			new:  "foo\n",
			want: "- 1|foo\n\\ No newline at end of file\n+ 1|foo",
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			got, err := numberedDiffWithBudget(test.old, test.new, maxReviewBytes)
			if err != nil {
				t.Fatal(err)
			}
			if got != test.want {
				t.Fatalf("diff=%q want=%q", got, test.want)
			}
		})
	}
}

// Changes at both ends retain their numbered replacement lines and middle omission.
func TestDiffEdgeContext(t *testing.T) {
	oldLines := make([]string, 30)
	newLines := make([]string, 30)
	for i := range oldLines {
		oldLines[i] = fmt.Sprintf("line %02d", i+1)
		newLines[i] = oldLines[i]
	}
	newLines[0] = "first changed"
	newLines[29] = "last changed"
	got, err := numberedDiffWithBudget(strings.Join(oldLines, "\n")+"\n", strings.Join(newLines, "\n")+"\n", maxReviewBytes)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(got, "- 1|line 01\n+ 1|first changed") || !strings.Contains(got, "-30|line 30\n+30|last changed") || !strings.Contains(got, "...") {
		t.Fatalf("diff=%q", got)
	}
}

func TestNumberedDiffMultihunkContextBoundary(t *testing.T) {
	makeInput := func(gap int) (string, string) {
		old := []string{"old one"}
		new := []string{"new one"}
		for i := 0; i < gap; i++ {
			line := "middle"
			old = append(old, line)
			new = append(new, line)
		}
		old = append(old, "old two")
		new = append(new, "new two")
		return strings.Join(old, "\n") + "\n", strings.Join(new, "\n") + "\n"
	}
	for _, tc := range []struct {
		gap         int
		wantOmitted bool
	}{{8, false}, {9, true}} {
		old, next := makeInput(tc.gap)
		got, err := numberedDiffWithBudget(old, next, maxReviewBytes)
		if err != nil {
			t.Fatal(err)
		}
		if strings.Contains(got, "...") != tc.wantOmitted {
			t.Fatalf("gap=%d diff=%q", tc.gap, got)
		}
	}
}
