package executionipc

import (
	"context"
	"testing"
)

// A call grant becomes unusable immediately when its context is canceled.
func TestIssueForCallRevokesOnCancellation(t *testing.T) {
	registry := new(Registry)
	ctx, cancel := context.WithCancel(context.Background())
	handle, revoke, err := IssueForCall(ctx, registry, Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}, EnvList)
	if err != nil {
		t.Fatal(err)
	}
	cancel()
	if registry.lookup(handle) != nil {
		t.Fatal("canceled invocation grant remained active")
	}
	revoke()
}
