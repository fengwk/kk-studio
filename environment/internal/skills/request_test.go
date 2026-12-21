package skills

import (
	"strings"
	"testing"
	"time"
)

func TestActionBudgets(t *testing.T) {
	for action, want := range map[string]time.Duration{
		"list":     30 * time.Second,
		"discover": 30 * time.Second,
		"check":    30 * time.Second,
		"add":      120 * time.Second,
		"update":   120 * time.Second,
		"remove":   120 * time.Second,
	} {
		if got := (Request{Action: action}).timeout(); got != want {
			t.Errorf("%s: got %v, want %v", action, got, want)
		}
	}
}

func TestRequestSizeLimit(t *testing.T) {
	req := Request{Action: "discover", Repository: strings.Repeat("a", maxRequestBytes)}
	if _, err := req.Run(t.Context(), ""); Code(err) != "LIMIT_EXCEEDED" {
		t.Fatalf("oversized CLI request: %v", err)
	}
}
