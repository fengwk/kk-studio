package temp

import (
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestCopyReceiptClaimsAndReplaysScopedOutcome(t *testing.T) {
	manager, err := Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	if got := manager.CopyStatus(execution, turn, operation); got != CopyUnknown {
		t.Fatalf("unstarted status = %q", got)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || !started {
		t.Fatalf("first claim = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || started {
		t.Fatalf("duplicate in-flight claim = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(uuid.New(), turn, operation); status != CopyPending || !started {
		t.Fatalf("other execution claim = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution, uuid.New(), operation); status != CopyPending || !started {
		t.Fatalf("other turn claim = %q, %t", status, started)
	}

	manager.FinishCopy(execution, turn, operation, CopyPending)
	if got := manager.CopyStatus(execution, turn, operation); got != CopyPending {
		t.Fatalf("non-terminal finish changed pending receipt: %q", got)
	}
	manager.FinishCopy(execution, turn, operation, CopyComplete)
	manager.FinishCopy(execution, turn, operation, CopyFailed)
	if got := manager.CopyStatus(execution, turn, operation); got != CopyComplete {
		t.Fatalf("terminal result was not immutable: %q", got)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyComplete || started {
		t.Fatalf("duplicate terminal claim = %q, %t", status, started)
	}
	if got := manager.CopyStatus(uuid.New(), turn, operation); got != CopyUnknown {
		t.Fatalf("unrelated execution exposed receipt: %q", got)
	}
}

func TestCopyNotStartedTombstoneIsImmutableAndRetainedUntilDefaultDeadline(t *testing.T) {
	manager, err := Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2025, time.January, 2, 3, 4, 5, 0, time.UTC)
	manager.now = func() time.Time { return now }
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	if got := manager.ReconcileCopyAbsent(execution, turn, operation); got != CopyNotStarted {
		t.Fatalf("tombstone result = %q", got)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyNotStarted || started {
		t.Fatalf("duplicate claim = %q, %t", status, started)
	}
	manager.FinishCopy(execution, turn, operation, CopyComplete)
	if got := manager.CopyStatus(execution, turn, operation); got != CopyNotStarted {
		t.Fatalf("tombstone was overwritten: %q", got)
	}
	retainUntil := now.Add(CopyOperationTimeout + 5*time.Minute)
	now = retainUntil.Add(-time.Nanosecond)
	if got := manager.CopyStatus(execution, turn, operation); got != CopyNotStarted {
		t.Fatalf("tombstone expired early: %q", got)
	}
	now = retainUntil
	if got := manager.CopyStatus(execution, turn, operation); got != CopyUnknown {
		t.Fatalf("tombstone survived retention deadline: %q", got)
	}
}

func TestCopyReceiptExpiryNeverProvesNotStartedOrAllowsReplay(t *testing.T) {
	manager, err := Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2025, time.January, 2, 3, 4, 5, 0, time.UTC)
	manager.now = func() time.Time { return now }
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || !started {
		t.Fatalf("claim = %q, %t", status, started)
	}
	manager.FinishCopy(execution, turn, operation, CopyDestinationExists)
	now = now.Add(CopyOperationTimeout + 5*time.Minute)
	if got := manager.CopyStatus(execution, turn, operation); got != CopyUnknown {
		t.Fatalf("expired receipt status = %q", got)
	}
	if got := manager.ReconcileCopyAbsent(execution, turn, operation); got != CopyUnknown {
		t.Fatalf("expired admitted receipt inferred absence: %q", got)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyUnknown || started {
		t.Fatalf("expired operation was replayable: %q, %t", status, started)
	}
}

func TestCopyHistorySaturationPreservesUnknownAndAdmitsNewOperations(t *testing.T) {
	manager, err := Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2025, time.January, 2, 3, 4, 5, 0, time.UTC)
	manager.now = func() time.Time { return now }
	for i := 0; i < copyOutcomeLimit; i++ {
		if got := manager.ReconcileCopyAbsent(uuid.New(), uuid.New(), uuid.New()); got != CopyNotStarted {
			t.Fatalf("absence %d = %q", i, got)
		}
	}
	// Expire the bounded receipts so only historical evidence is saturated.
	now = now.Add(CopyOperationTimeout + 5*time.Minute)
	execution, turn, operation := uuid.New(), uuid.New(), uuid.New()
	if !manager.MarkCopyAdmitted(execution, turn, operation) {
		t.Fatal("new operation admission refused after history saturation")
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || !started {
		t.Fatalf("new operation claim after saturation = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || started {
		t.Fatalf("recent duplicate claim = %q, %t", status, started)
	}
	if got := manager.ReconcileCopyAbsent(uuid.New(), uuid.New(), uuid.New()); got != CopyUnknown {
		t.Fatalf("absence after history saturation = %q; want UNKNOWN", got)
	}
}

func TestCopyReceiptRejectsInvalidScopeAndBoundsPendingOperations(t *testing.T) {
	manager, err := Open(t.TempDir(), uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	if status, started := manager.BeginCopy("bad", uuid.New(), uuid.New()); status != CopyFailed || started {
		t.Fatalf("invalid scope claim = %q, %t", status, started)
	}
	manager.FinishCopy(uuid.New(), uuid.New(), uuid.New(), CopyComplete)

	for i := 0; i < copyOutcomeLimit; i++ {
		execution := uuid.New()
		if status, started := manager.BeginCopy(execution, uuid.New(), uuid.New()); status != CopyPending || !started {
			t.Fatalf("claim %d = %q, %t", i, status, started)
		}
	}
	if status, started := manager.BeginCopy(uuid.New(), uuid.New(), uuid.New()); status != CopyUnknown || started {
		t.Fatalf("over-capacity claim = %q, %t", status, started)
	}
}
