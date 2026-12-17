package card

import (
	"os/exec"
	"strings"
	"testing"
)

// An ACL can override the owner-only mode on Darwin and make a nominally private token readable.
func TestOpenRejectsDarwinExtendedACL(t *testing.T) {
	store := newTestStore(t)
	dir := createTestCard(t, store, testEnvironmentID, "Worker")
	if out, err := exec.Command("/bin/chmod", "+a", "everyone allow list,search", dir).CombinedOutput(); err != nil {
		t.Fatalf("create fixture ACL: %v: %s", err, out)
	}
	if running, err := store.Open(testEnvironmentID); err == nil || !strings.Contains(err.Error(), "no extended ACL") {
		if running != nil {
			_ = running.Close()
		}
		t.Fatalf("expected ACL rejection, got %v", err)
	}
}
