package executionipc

import (
	"encoding/base64"
	"path/filepath"
	"testing"
)

func testCWD(t *testing.T) string {
	t.Helper()
	cwd, err := filepath.Abs(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	return cwd
}

func TestIssueRequiresAbsoluteNULFreeCWDAndSnapshotsIt(t *testing.T) {
	for _, cwd := range []string{"", "workspace", "/workspace\x00/tmp"} {
		t.Run(cwd, func(t *testing.T) {
			if _, err := new(Registry).Issue(Identity{ExecutionID: "execution", TurnID: "turn", CWD: cwd}, EnvList); err == nil {
				t.Fatalf("Issue accepted invalid cwd %q", cwd)
			}
		})
	}

	registry := new(Registry)
	identity := Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}
	wantCWD := identity.CWD
	handle, err := registry.Issue(identity, EnvList)
	if err != nil {
		t.Fatal(err)
	}
	identity.CWD = "/changed"
	if got := registry.lookup(handle).identity.CWD; got != wantCWD {
		t.Fatalf("grant cwd = %q, want frozen cwd", got)
	}
}

func TestIssueCreatesDistinct256BitHandles(t *testing.T) {
	registry := new(Registry)
	identity := Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}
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
