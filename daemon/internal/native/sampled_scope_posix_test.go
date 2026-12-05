//go:build linux || darwin

package native

import (
	"context"
	"errors"
	"reflect"
	"syscall"
	"testing"
	"time"
)

// Recorded identities survive session changes and reparenting. A replacement
// with the same PID does not anchor an unrelated process tree.
func TestSampledScopeFollowsDescendantIdentities(t *testing.T) {
	root := sessionMember{PID: 10, Session: 10, Identity: "root"}
	child := sessionMember{PID: 20, Parent: 10, Session: 20, Identity: "child"}
	leaf := sessionMember{PID: 30, Parent: 20, Session: 30, Identity: "leaf"}
	orphanInScope := sessionMember{PID: 40, Parent: 1, Session: 10, Identity: "original-session"}
	table := []sessionMember{leaf, child, root, orphanInScope, {PID: 90, Parent: 1, Session: 90, Identity: "unrelated"}}
	scope := sampledScope{sid: root.PID, snapshot: func() ([]sessionMember, error) { return table, nil }}
	check := func(want ...sessionMember) {
		t.Helper()
		got, err := scope.members(root.PID)
		if err != nil || !reflect.DeepEqual(got, want) {
			t.Fatalf("members = %+v, %v; want %+v", got, err, want)
		}
	}
	check(leaf, child, root, orphanInScope)
	child.Parent, child.Session = 1, 25
	newLeaf := sessionMember{PID: 50, Parent: child.PID, Session: 50, Identity: "new-leaf"}
	table = []sessionMember{newLeaf, child, root}
	check(newLeaf, child, root)
	child.Identity = "reused"
	newLeaf.Parent = 1
	table = []sessionMember{newLeaf, child, root, {PID: 60, Parent: child.PID, Session: 60, Identity: "unrelated-leaf"}}
	check(newLeaf, root)
}

// Convergence rechecks identity before signaling and waits even after the
// original session empties, while a recorded detached child is still alive.
func TestSampledScopeConvergesAllObservedMembers(t *testing.T) {
	root := sessionMember{PID: 10, Session: 10, Identity: "root"}
	bridge := sessionMember{PID: 20, Parent: 10, Session: 10, Identity: "bridge"}
	child := sessionMember{PID: 30, Parent: 20, Session: 30, Identity: "child"}
	leaf := sessionMember{PID: 40, Parent: 20, Session: 40, Identity: "leaf"}
	table := []sessionMember{root, bridge, child, leaf}
	scope := sampledScope{sid: root.PID, snapshot: func() ([]sessionMember, error) { return table, nil }}
	if _, err := scope.members(root.PID); err != nil {
		t.Fatal(err)
	}
	var signaled []int
	var waits int
	api := posixConvergenceAPI{
		now: time.Now,
		kill: func(pid int, sig syscall.Signal) error {
			if sig != syscall.SIGKILL {
				t.Fatalf("signal = %v", sig)
			}
			signaled = append(signaled, pid)
			if pid == bridge.PID {
				child.Parent = 1
				leaf.Parent, leaf.Identity = 1, "replacement"
				table = []sessionMember{root, child, leaf}
			}
			return nil
		},
		wait: func(context.Context, time.Duration) error {
			waits++
			if waits == 2 {
				table = []sessionMember{root, leaf}
			}
			return nil
		},
	}
	if err := scope.converge(t.Context(), 0, api); err != nil {
		t.Fatal(err)
	}
	if want := []int{bridge.PID, child.PID, child.PID}; waits != 2 || !reflect.DeepEqual(signaled, want) {
		t.Fatalf("signaled %v, waited %d times; want %v and 2 waits", signaled, waits, want)
	}
}

// Poll timing is injected so reparenting is observed before the command's
// completion signal, with no real process or wall-clock scheduling dependency.
func TestSampledScopeWaitTracksBeforeCommandExits(t *testing.T) {
	tick := make(chan time.Time, 1)
	commandDone := make(chan error, 1)
	root := sessionMember{PID: 10, Session: 10, Identity: "root"}
	bridge := sessionMember{PID: 20, Parent: 10, Session: 10, Identity: "bridge"}
	child := sessionMember{PID: 30, Parent: 20, Session: 30, Identity: "detached"}
	var polls int
	scope := sampledScope{sid: root.PID, snapshot: func() ([]sessionMember, error) {
		polls++
		switch polls {
		case 1:
			tick <- time.Time{}
			return []sessionMember{root, bridge}, nil
		case 2:
			commandDone <- nil
			return []sessionMember{root, bridge, child}, nil
		default:
			child.Parent = 1
			return []sessionMember{root, child}, nil
		}
	}}
	waitErr, cleanupErr := scope.wait(commandDone, nil, tick, func() error {
		members, err := scope.members(root.PID)
		if err != nil || !reflect.DeepEqual(members, []sessionMember{root, {PID: child.PID, Parent: 1, Session: child.Session, Identity: child.Identity}}) {
			t.Fatalf("cleanup members = %+v, %v", members, err)
		}
		return nil
	})
	if waitErr != nil || cleanupErr != nil || polls != 3 {
		t.Fatalf("wait = %v, cleanup = %v, snapshots = %d", waitErr, cleanupErr, polls)
	}
}

// The supervisor may not substitute original-session cleanup for missing or
// negative evidence from a helper that owns the sampled scope.
func TestSampledScopeTerminationRequiresHelperEvidence(t *testing.T) {
	for _, evidence := range []string{"true", "false", ""} {
		t.Run("cleanup="+evidence, func(t *testing.T) {
			p := posixTestProcess(t)
			if evidence != "" {
				if err := publishText(p.stateDir, cleanupFile, evidence); err != nil {
					t.Fatal(err)
				}
			}
			p.helperTracksDescendants = true
			p.convergeScope = func(context.Context, int, time.Duration) error {
				t.Fatal("must not kill the helper that owns the registry")
				return nil
			}
			close(p.done)
			err := p.Terminate(t.Context(), 0)
			if evidence == "true" && err != nil || evidence != "true" && !errors.Is(err, ErrScopeNotConverged) {
				t.Fatalf("Terminate = %v with evidence %q", err, evidence)
			}
		})
	}
}
