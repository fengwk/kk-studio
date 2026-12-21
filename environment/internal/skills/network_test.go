package skills

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestRealGitHubShallowDiscover exercises the real public HTTPS transport against a
// small public repository. It is opt-in so offline test runs stay deterministic.
func TestRealGitHubShallowDiscover(t *testing.T) {
	if os.Getenv("KK_STUDIO_TEST_SKILLS_NETWORK") != "1" {
		t.Skip("set KK_STUDIO_TEST_SKILLS_NETWORK=1 to exercise a real public GitHub shallow fetch")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	cardRoot := newTestCardRoot(t)
	result, err := executeJSON(t, ctx, cardRoot, Request{
		Action:     "discover",
		Repository: "vercel-labs/agent-skills",
	})
	if err != nil {
		t.Fatalf("real GitHub shallow discover failed: %v", err)
	}
	if len(result.Items) == 0 {
		t.Fatal("real GitHub shallow discover returned no skills")
	}
	for _, item := range result.Items {
		if item.Status != StatusAvailable ||
			item.Repository != "https://github.com/vercel-labs/agent-skills.git" ||
			item.Ref == "" || !validCommit(item.Commit) ||
			item.Path == "" || strings.HasPrefix(item.Path, "/") {
			t.Fatalf("unexpected real discover item: %#v", item)
		}
	}
	if _, err := os.Stat(filepath.Join(cardRoot, "skills")); !os.IsNotExist(err) {
		t.Fatalf("discover created active skills directory: %v", err)
	}
	entries, err := os.ReadDir(filepath.Join(cardRoot, ".work", "skills"))
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 0 {
		t.Fatalf("discover left staging entries: %v", entries)
	}
	t.Logf("discovered %d skills at %s", len(result.Items), result.Items[0].Commit)
}
