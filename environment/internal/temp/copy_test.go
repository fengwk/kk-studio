package temp

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestCopyReceiptClaimsAndReplaysScopedOutcome(t *testing.T) {
	manager, err := Open(t.TempDir(), testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	execution, turn, operation := int64(9007199254740993), int64(2), int64(3)
	if got := manager.CopyStatus(execution, turn, operation); got != CopyUnknown {
		t.Fatalf("unstarted status = %q", got)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || !started {
		t.Fatalf("first claim = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || started {
		t.Fatalf("duplicate in-flight claim = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution+1, turn, operation); status != CopyPending || !started {
		t.Fatalf("other execution claim = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution, 20, operation); status != CopyPending || !started {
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
	if got := manager.CopyStatus(execution+2, turn, operation); got != CopyUnknown {
		t.Fatalf("unrelated execution exposed receipt: %q", got)
	}
}

func TestCopyNotStartedTombstoneIsImmutableAndRetainedUntilDefaultDeadline(t *testing.T) {
	manager, err := Open(t.TempDir(), testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2025, time.January, 2, 3, 4, 5, 0, time.UTC)
	manager.now = func() time.Time { return now }
	execution, turn, operation := int64(9007199254740993), int64(2), int64(3)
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
	manager, err := Open(t.TempDir(), testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2025, time.January, 2, 3, 4, 5, 0, time.UTC)
	manager.now = func() time.Time { return now }
	execution, turn, operation := int64(9007199254740993), int64(2), int64(3)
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
	manager, err := Open(t.TempDir(), testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2025, time.January, 2, 3, 4, 5, 0, time.UTC)
	manager.now = func() time.Time { return now }
	for i := 0; i < copyOutcomeLimit; i++ {
		if got := manager.ReconcileCopyAbsent(int64(i)+1, 2, 3); got != CopyNotStarted {
			t.Fatalf("absence %d = %q", i, got)
		}
	}
	// Expire the bounded receipts so only historical evidence is saturated.
	now = now.Add(CopyOperationTimeout + 5*time.Minute)
	execution, turn, operation := int64(9007199254740993), int64(2), int64(3)
	if !manager.MarkCopyAdmitted(execution, turn, operation) {
		t.Fatal("new operation admission refused after history saturation")
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || !started {
		t.Fatalf("new operation claim after saturation = %q, %t", status, started)
	}
	if status, started := manager.BeginCopy(execution, turn, operation); status != CopyPending || started {
		t.Fatalf("recent duplicate claim = %q, %t", status, started)
	}
	if got := manager.ReconcileCopyAbsent(copyOutcomeLimit+1, 2, 3); got != CopyUnknown {
		t.Fatalf("absence after history saturation = %q; want UNKNOWN", got)
	}
}

func TestCopyReceiptRejectsInvalidScopeAndBoundsPendingOperations(t *testing.T) {
	manager, err := Open(t.TempDir(), testDeployment, testEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	if status, started := manager.BeginCopy(0, 2, 3); status != CopyFailed || started {
		t.Fatalf("invalid scope claim = %q, %t", status, started)
	}
	manager.FinishCopy(1, 2, 3, CopyComplete)

	for i := 0; i < copyOutcomeLimit; i++ {
		execution := int64(i) + 100
		if status, started := manager.BeginCopy(execution, 2, 3); status != CopyPending || !started {
			t.Fatalf("claim %d = %q, %t", i, status, started)
		}
	}
	if status, started := manager.BeginCopy(1, 2, 3); status != CopyUnknown || started {
		t.Fatalf("over-capacity claim = %q, %t", status, started)
	}
}

func TestPublishCopySucceedsWithStalePartAndConcurrentDestinations(t *testing.T) {
	t.Run("stale legacy and suffixed part files do not block publication", func(t *testing.T) {
		dir := t.TempDir()
		dst := filepath.Join(dir, "artifact.bin")
		// Simulate crash remnants from both fixed .part and a prior suffixed .part.<uuid>.
		if err := os.WriteFile(dst+".part", []byte("stale legacy part"), 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, ".artifact.bin.part."+uuid.New()), []byte("stale unique part"), 0600); err != nil {
			t.Fatal(err)
		}

		content := []byte("fresh verified payload")
		sum := sha256.Sum256(content)
		status := PublishCopy(dst, bytes.NewReader(content), int64(len(content)), hex.EncodeToString(sum[:]), func() bool { return true })
		if status != CopyComplete {
			t.Fatalf("PublishCopy with stale .part = %q; want COMPLETE", status)
		}
		got, err := os.ReadFile(dst)
		if err != nil || !bytes.Equal(got, content) {
			t.Fatalf("published bytes = %q, %v; want %q", got, err, content)
		}
		// Second publish to existing destination must still refuse overwrite.
		other := []byte("must not overwrite")
		otherSum := sha256.Sum256(other)
		if status := PublishCopy(dst, bytes.NewReader(other), int64(len(other)), hex.EncodeToString(otherSum[:]), func() bool { return true }); status != CopyDestinationExists {
			t.Fatalf("PublishCopy overwrite attempt = %q; want DESTINATION_EXISTS", status)
		}
		got, err = os.ReadFile(dst)
		if err != nil || !bytes.Equal(got, content) {
			t.Fatalf("destination was modified: %q, %v", got, err)
		}
	})

	t.Run("concurrent publishers race safely without part collision or overwrite", func(t *testing.T) {
		dir := t.TempDir()
		dst := filepath.Join(dir, "concurrent.bin")
		const workers = 8
		payloads := make([][]byte, workers)
		digests := make([]string, workers)
		for i := range workers {
			payloads[i] = []byte(strings.Repeat(string(rune('A'+i)), 4096))
			sum := sha256.Sum256(payloads[i])
			digests[i] = hex.EncodeToString(sum[:])
		}

		start := make(chan struct{})
		results := make([]string, workers)
		var wg sync.WaitGroup
		for i := range workers {
			wg.Add(1)
			go func(idx int) {
				defer wg.Done()
				<-start
				results[idx] = PublishCopy(dst, bytes.NewReader(payloads[idx]), int64(len(payloads[idx])), digests[idx], func() bool { return true })
			}(i)
		}
		close(start)
		wg.Wait()

		completed := 0
		exists := 0
		winner := -1
		for i, res := range results {
			switch res {
			case CopyComplete:
				completed++
				winner = i
			case CopyDestinationExists:
				exists++
			default:
				t.Fatalf("worker %d returned unexpected status %q (all=%v)", i, res, results)
			}
		}
		if completed != 1 || exists != workers-1 {
			t.Fatalf("concurrent publish counts: complete=%d exists=%d (all=%v)", completed, exists, results)
		}
		got, err := os.ReadFile(dst)
		if err != nil || !bytes.Equal(got, payloads[winner]) {
			t.Fatalf("destination bytes mismatch winner %d: err=%v len=%d", winner, err, len(got))
		}
		entries, err := os.ReadDir(dir)
		if err != nil || len(entries) != 1 || entries[0].Name() != "concurrent.bin" {
			t.Fatalf("unexpected leftover files after concurrent publish: %v, %v", entries, err)
		}
	})

	t.Run("preserves digest size and permit checks with clean temp removal", func(t *testing.T) {
		content := []byte("checked payload")
		sum := sha256.Sum256(content)
		goodDigest := hex.EncodeToString(sum[:])
		badSum := sha256.Sum256([]byte("wrong"))
		badDigest := hex.EncodeToString(badSum[:])

		for _, tc := range []struct {
			name   string
			size   int64
			digest string
			permit bool
			want   string
		}{
			{"digest mismatch", int64(len(content)), badDigest, true, CopyDigestMismatch},
			{"size mismatch", int64(len(content) + 1), goodDigest, true, CopySizeMismatch},
			{"permit denied", int64(len(content)), goodDigest, false, CopyFailed},
		} {
			t.Run(tc.name, func(t *testing.T) {
				dir := t.TempDir()
				dst := filepath.Join(dir, "checked.bin")
				got := PublishCopy(dst, bytes.NewReader(content), tc.size, tc.digest, func() bool { return tc.permit })
				if got != tc.want {
					t.Fatalf("PublishCopy = %q; want %q", got, tc.want)
				}
				entries, err := os.ReadDir(dir)
				if err != nil || len(entries) != 0 {
					t.Fatalf("expected empty dir after failed publish, got %v, %v", entries, err)
				}
			})
		}
	})

	t.Run("supports dotfiles and near-NAME_MAX filenames", func(t *testing.T) {
		content := []byte("edge filename payload")
		sum := sha256.Sum256(content)
		digest := hex.EncodeToString(sum[:])

		for _, name := range []string{".env", strings.Repeat("a", 240)} {
			dir := t.TempDir()
			dst := filepath.Join(dir, name)
			if got := PublishCopy(dst, bytes.NewReader(content), int64(len(content)), digest, func() bool { return true }); got != CopyComplete {
				t.Fatalf("PublishCopy(%q) = %q; want COMPLETE", name, got)
			}
			actual, err := os.ReadFile(dst)
			if err != nil || !bytes.Equal(actual, content) {
				t.Fatalf("ReadFile(%q) = %q, %v", name, actual, err)
			}
			entries, err := os.ReadDir(dir)
			if err != nil || len(entries) != 1 || entries[0].Name() != name {
				t.Fatalf("leftover files for %q: %v, %v", name, entries, err)
			}
		}
	})
}
