package executionipc

import (
	"encoding/base64"
	"testing"
)

func TestIssueCreatesDistinct256BitHandles(t *testing.T) {
	registry := new(Registry)
	identity := Identity{ExecutionID: "execution", TurnID: "turn"}
	first, err := registry.Issue(identity, SpaceInspect)
	if err != nil {
		t.Fatal(err)
	}
	second, err := registry.Issue(identity, SpaceInspect)
	if err != nil {
		t.Fatal(err)
	}
	if first == second {
		t.Fatal("Issue returned the same handle twice")
	}
	for _, handle := range []string{first, second} {
		secret, err := base64.RawURLEncoding.Strict().DecodeString(handle)
		if err != nil {
			t.Fatalf("handle is not raw URL-safe base64: %v", err)
		}
		if len(secret) != 32 {
			t.Errorf("decoded handle has %d bytes, want 32", len(secret))
		}
	}
}
