package workspace

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// rebuildWithTicket arms and immediately consumes a ticket for existing white-box rebuild tests.
func rebuildWithTicket(ctx context.Context, sessionID, threadID string, m *Manager) (SnapshotResult, error) {
	ticket, err := m.ArmRebuild(sessionID, threadID)
	if err != nil {
		return SnapshotResult{}, err
	}
	return m.RebuildBaseline(ctx, sessionID, threadID, ticket)
}

func TestRebuildTicketRequiresConsumptionAndReplacesOldTicket(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	prepareThread(t, m, sessionA, threadA)
	if _, err := rebuildWithTicket(ctx, sessionA, threadB, m); err == nil {
		t.Fatal("rebuild on never-prepared threadB unexpectedly succeeded")
	}

	// Refuse bypass: no ticket, non-canonical ticket and never-armed random ticket.
	for _, bad := range []string{"", "not-a-uuid", uuid.New()} {
		if _, err := m.RebuildBaseline(ctx, sessionA, threadA, bad); !errors.Is(err, ErrRebuildTicket) {
			t.Fatalf("unarmed ticket %q error = %v, want ErrRebuildTicket", bad, err)
		}
	}

	// Damage threadA branch so rebuild is admissible once a ticket passes.
	gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "update-ref", "-d", branchRef(threadA))
	first, err := m.ArmRebuild(sessionA, threadA)
	if err != nil {
		t.Fatal(err)
	}
	second, err := m.ArmRebuild(sessionA, threadA)
	if err != nil {
		t.Fatal(err)
	}
	if first == second || !uuid.Canonical(second) {
		t.Fatalf("tickets must be fresh canonical UUIDs: %q vs %q", first, second)
	}
	// Late REBUILD with replaced ticket fails and must not consume the newer ticket.
	if _, err := m.RebuildBaseline(ctx, sessionA, threadA, first); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("replaced ticket rebuild error = %v, want ErrRebuildTicket", err)
	}
	rebuilt, err := m.RebuildBaseline(ctx, sessionA, threadA, second)
	if err != nil || rebuilt.Commit == "" {
		t.Fatalf("armed rebuild failed: %+v %v", rebuilt, err)
	}
	// Same ticket reuse is refused.
	if _, err := m.RebuildBaseline(ctx, sessionA, threadA, second); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("reused ticket error = %v, want ErrRebuildTicket", err)
	}

	// Ticket is consumed before safety rechecks: refused healthy rebuild still burns the ticket.
	armedHealthy, err := m.ArmRebuild(sessionA, threadA)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := m.RebuildBaseline(ctx, sessionA, threadA, armedHealthy); err == nil || errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("healthy rebuild must pass ticket gate and fail safety gate, got %v", err)
	}
	if _, err := m.RebuildBaseline(ctx, sessionA, threadA, armedHealthy); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("ticket from refused rebuild was not consumed: %v", err)
	}
}

func TestRebuildFenceRevokesOnlyTargetTicketsAndWaitsForSessionLock(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	initial := prepareThread(t, m, sessionA, threadA)
	if _, err := m.ForkThread(ctx, sessionA, threadB, initial.Commit); err != nil {
		t.Fatal(err)
	}
	ticketA, err := m.ArmRebuild(sessionA, threadA)
	if err != nil {
		t.Fatal(err)
	}
	ticketB, err := m.ArmRebuild(sessionA, threadB)
	if err != nil {
		t.Fatal(err)
	}
	if err := m.FenceRebuild(sessionA, threadA); err != nil {
		t.Fatal(err)
	}
	if err := m.FenceRebuild(sessionA, threadA); err != nil {
		t.Fatal("repeated FENCE must stay successful")
	}
	if _, err := m.RebuildBaseline(ctx, sessionA, threadA, ticketA); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("fenced ticket A rebuild error = %v, want ErrRebuildTicket", err)
	}
	// Sibling thread B ticket in the same session survives FENCE on A (consumes into safety gate).
	if _, err := m.RebuildBaseline(ctx, sessionA, threadB, ticketB); err == nil || errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("sibling ticket B was affected by FENCE on A: %v", err)
	}

	// While the session lock is held (as during an in-flight rebuild), FENCE cannot return until
	// the lock holder exits; after FENCE returns, the pre-fence ticket can never rebuild.
	fencedTicket, err := m.ArmRebuild(sessionA, threadA)
	if err != nil {
		t.Fatal(err)
	}
	unlock := m.lockSession(sessionA)
	fenceDone := make(chan error, 1)
	go func() { fenceDone <- m.FenceRebuild(sessionA, threadA) }()
	select {
	case err := <-fenceDone:
		unlock()
		t.Fatalf("FENCE returned before session lock was released: %v", err)
	case <-time.After(80 * time.Millisecond):
	}
	unlock()
	select {
	case err := <-fenceDone:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("FENCE did not complete after session lock release")
	}
	if _, err := m.RebuildBaseline(ctx, sessionA, threadA, fencedTicket); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("post-FENCE late rebuild error = %v, want ErrRebuildTicket", err)
	}
}

func TestRebuildTicketsDieOnManagerRestartAndAreBounded(t *testing.T) {
	m, root := testManager(t)
	ctx := context.Background()
	prepareThread(t, m, sessionA, threadA)
	ticket, err := m.ArmRebuild(sessionA, threadA)
	if err != nil {
		t.Fatal(err)
	}
	restarted, err := NewManager(root)
	if err != nil {
		t.Fatal(err)
	}
	if err := restarted.FenceRebuild(sessionA, threadA); err != nil {
		t.Fatalf("FENCE on fresh Manager must tolerate nil ticket map: %v", err)
	}
	if _, err := restarted.RebuildBaseline(ctx, sessionA, threadA, ticket); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("ticket from previous Manager instance accepted after restart: %v", err)
	}

	fresh, _ := testManager(t)
	for _, invalid := range [][2]string{{"bad", threadA}, {sessionA, "UPPER"}} {
		if _, err := fresh.ArmRebuild(invalid[0], invalid[1]); !errors.Is(err, ErrInvalidArgument) {
			t.Fatalf("invalid ARM target %+v error = %v, want ErrInvalidArgument", invalid, err)
		}
		if err := fresh.FenceRebuild(invalid[0], invalid[1]); !errors.Is(err, ErrInvalidArgument) {
			t.Fatalf("invalid FENCE target %+v error = %v, want ErrInvalidArgument", invalid, err)
		}
	}
	if len(fresh.rebuildTickets) != 0 {
		t.Fatalf("invalid ARM targets allocated tickets: %d", len(fresh.rebuildTickets))
	}

	// Canonical but non-existent targets are bounded by the global pending-ticket cap.
	targets := make([]string, maxRebuildTickets)
	for i := 0; i < maxRebuildTickets; i++ {
		threadID := fmt.Sprintf("00000000-0000-4000-8000-%012d", i)
		targets[i] = threadID
		if _, err := fresh.ArmRebuild(sessionA, threadID); err != nil {
			t.Fatalf("ARM %d failed: %v", i, err)
		}
	}
	if _, err := fresh.ArmRebuild(sessionA, uuid.New()); !errors.Is(err, ErrInvalidArgument) {
		t.Fatalf("overflow ARM error = %v, want ErrInvalidArgument", err)
	}
	// Replacing an already-armed target still works without exceeding capacity.
	if _, err := fresh.ArmRebuild(sessionA, targets[0]); err != nil {
		t.Fatalf("re-ARM existing target at capacity failed: %v", err)
	}
	if len(fresh.rebuildTickets) != maxRebuildTickets {
		t.Fatalf("ticket map size = %d, want %d", len(fresh.rebuildTickets), maxRebuildTickets)
	}
	key := rebuildTicketKey(sessionA, targets[0])
	expired := fresh.rebuildTickets[key]
	expired.expires = time.Now().Add(-time.Minute)
	fresh.rebuildTickets[key] = expired
	if _, err := fresh.RebuildBaseline(ctx, sessionA, targets[0], expired.id); !errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("expired ticket accepted: %v", err)
	}
	if _, err := fresh.ArmRebuild(sessionA, uuid.New()); err != nil {
		t.Fatalf("expired ticket blocked a new target: %v", err)
	}
}

func TestRebuildTicketsAcrossConcurrentSessions(t *testing.T) {
	m, _ := testManager(t)
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			session := uuid.New()
			for j := 0; j < 50; j++ {
				ticket, err := m.ArmRebuild(session, threadA)
				if err != nil {
					t.Error(err)
					return
				}
				if err := m.FenceRebuild(session, threadA); err != nil {
					t.Error(err)
					return
				}
				if _, err := m.RebuildBaseline(context.Background(), session, threadA, ticket); !errors.Is(err, ErrRebuildTicket) {
					t.Errorf("fenced ticket: %v", err)
					return
				}
			}
		}()
	}
	wg.Wait()
	if len(m.rebuildTickets) != 0 {
		t.Fatal("fenced tickets still present")
	}
}

func TestRebuildArmRebuildFenceRace(t *testing.T) {
	m, _ := testManager(t)
	ctx := context.Background()
	prepareThread(t, m, sessionA, threadA)
	gitRaw(t, "", "--git-dir="+m.repoDir(sessionA), "update-ref", "-d", branchRef(threadA))

	siblingTicket, err := m.ArmRebuild(sessionA, threadB)
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for worker := 0; worker < 8; worker++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := 0; i < 40; i++ {
				switch id % 4 {
				case 0, 1:
					ticket, err := m.ArmRebuild(sessionA, threadA)
					if err != nil {
						t.Errorf("ARM failed: %v", err)
						return
					}
					// Concurrent replacement, FENCE or a peer rebuild may win; every outcome must
					// stay race-free and ticket-gated.
					_, _ = m.RebuildBaseline(ctx, sessionA, threadA, ticket)
				case 2:
					if err := m.FenceRebuild(sessionA, threadA); err != nil {
						t.Errorf("FENCE failed: %v", err)
						return
					}
				case 3:
					if _, err := m.RebuildBaseline(ctx, sessionA, threadA, uuid.New()); !errors.Is(err, ErrRebuildTicket) {
						t.Errorf("random ticket rebuild error = %v, want ErrRebuildTicket", err)
						return
					}
				}
			}
		}(worker)
	}
	wg.Wait()
	if err := m.FenceRebuild(sessionA, threadA); err != nil {
		t.Fatal(err)
	}
	// Sibling ticket B was never fenced and still passes the ticket gate (consumed on attempt).
	if _, err := m.RebuildBaseline(ctx, sessionA, threadB, siblingTicket); errors.Is(err, ErrRebuildTicket) {
		t.Fatalf("concurrent thread A traffic revoked sibling thread B ticket: %v", err)
	}
}
