package localagent

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	p "github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
)

const dependencyTestEnvironment = "00000000-0000-4000-8000-000000000001"

func publishDependency(t *testing.T, manager *temp.Manager, cwd string) temp.Receipt {
	t.Helper()
	content := []byte("history")
	writer, err := manager.Reserve(cwd, "history.md", int64(len(content)))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := writer.Write(content); err != nil {
		t.Fatal(err)
	}
	receipt, err := writer.Publish(int64(len(content)), sha256.Sum256(content))
	if err != nil {
		t.Fatal(err)
	}
	return receipt
}

func expireAndFillTempReceiptQuotaOnDisk(t *testing.T, dataDir string, original temp.Receipt) {
	t.Helper()
	path := filepath.Join(dataDir, "temp-manifest-v2", original.EntryID+".json")
	body, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var entry map[string]any
	if err := json.Unmarshal(body, &entry); err != nil {
		t.Fatal(err)
	}
	receipt := entry["Receipt"].(map[string]any)
	expires := time.Now().UTC().Add(-time.Hour)
	published := expires.Add(-original.ExpiresAt.Sub(original.PublishedAt))
	receipt["publishedAt"] = published.Format(time.RFC3339Nano)
	receipt["expiresAt"] = expires.Format(time.RFC3339Nano)
	// Open trusts manifest logical charges; this fixture drives quota pressure without large files.
	receipt["size"] = temp.Quota
	body, err = json.Marshal(entry)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, body, 0600); err != nil {
		t.Fatal(err)
	}
}

// A real Local START persists the exact Temp dependencies and holds them before host admission.
func TestStartPersistsTempReferencesBeforeHostStarts(t *testing.T) {
	dataDir, cwd := t.TempDir(), t.TempDir()
	manager, err := temp.Open(dataDir, dependencyTestEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	published := publishDependency(t, manager, cwd)
	host := &startTestHost{startCalled: make(chan struct{}, 1), startRelease: make(chan struct{})}
	ctx, cancel := context.WithCancel(t.Context())
	s, err := NewService(ctx, host, filepath.Join(t.TempDir(), "journal"), "127.0.0.1:1", new(executionipc.Registry), manager, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	route := Route{Instance: uuid.New(), Generation: uuid.New()}
	q := startRequest(uuid.New(), route, time.Now(), false)
	q.GetStart().Plan.Cwd = cwd
	q.GetStart().Plan.TempEntries = []*p.LocalTempReference{{EntryId: published.EntryID, Filename: "history.md"}}
	if got := s.Control(ctx, route, q, true); got.State != accepted {
		t.Fatalf("START: %v", got)
	}
	<-host.startCalled
	s.mu.Lock()
	record := s.records[q.TurnId]
	if !record.TempHoldsRecorded || len(record.HeldTempEntries) != 1 || record.HeldTempEntries[0].EntryId != published.EntryID {
		s.mu.Unlock()
		t.Fatalf("START dependency was not persisted before host admission: %+v", record)
	}
	s.mu.Unlock()
	close(host.startRelease)
	proof := awaitNoStartEvidence(t, s, route, q, p.LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE)
	if proof.Exit != nil {
		t.Fatalf("pre-process failure fabricated process exit: %v", proof)
	}
	s.StopAdmission()
	s.Wait()
	cancel()
}

// START and pending STEER holds are restored before Temp cleanup and released only after confirmed scope exit.
func TestRecoverAndReleaseTempHoldsForStartAndSteer(t *testing.T) {
	dataDir, cwd, journalDir := t.TempDir(), t.TempDir(), filepath.Join(t.TempDir(), "journal")
	manager, err := temp.Open(dataDir, dependencyTestEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	startReceipt := publishDependency(t, manager, cwd)
	steerReceipt := publishDependency(t, manager, cwd)
	refs := []*p.LocalTempReference{{EntryId: startReceipt.EntryID, Filename: "history.md"}, {EntryId: steerReceipt.EntryID, Filename: "history.md"}}

	ctx, cancel := context.WithCancel(t.Context())
	service, err := NewService(ctx, nil, journalDir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	turnID := uuid.New()
	record := &record{Authorization: &p.LocalLaunchAuthorization{ExecutionId: uuid.New(), DaemonInstanceId: uuid.New(), RouteGeneration: uuid.New(), IssuedAtMillis: time.Now().UnixMilli()}, Cwd: cwd, HeldTempEntries: cloneTempReferences(refs), TempHoldsRecorded: true, Requests: map[string]receipt{"steer-1": {Error: "DELIVERY_UNKNOWN", TempEntries: []*p.LocalTempReference{cloneTempReferences(refs)[1]}}}, Expires: time.Now().Add(time.Hour)}
	service.mu.Lock()
	service.records[turnID] = record
	if !service.save(turnID, record) {
		service.mu.Unlock()
		t.Fatal("could not persist fixture journal record")
	}
	service.mu.Unlock()
	service.StopAdmission()
	service.Wait()
	cancel()

	expireAndFillTempReceiptQuotaOnDisk(t, dataDir, startReceipt)
	expireAndFillTempReceiptQuotaOnDisk(t, dataDir, steerReceipt)
	recoveredManager, err := temp.Open(dataDir, dependencyTestEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	ctx2, cancel2 := context.WithCancel(t.Context())
	recovered, err := NewService(ctx2, nil, journalDir, "127.0.0.1:1", new(executionipc.Registry), recoveredManager, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { recovered.StopAdmission(); recovered.Wait(); cancel2() }()
	if err := recoveredManager.Sweep(); err != nil {
		t.Fatal(err)
	}
	for _, ref := range refs {
		if _, ok := recoveredManager.Lookup(ref.EntryId); !ok {
			t.Fatalf("recovered execution hold failed to protect %s", ref.EntryId)
		}
	}
	pressureWriter, pressureErr := recoveredManager.Reserve(cwd, "pressure", 1)
	if pressureErr == nil {
		if err := pressureWriter.Close(); err != nil {
			t.Fatal(err)
		}
		t.Fatal("quota pressure succeeded while all expired entries were execution-held")
	}
	if !errors.Is(pressureErr, temp.ErrQuota) {
		t.Fatalf("quota pressure with recovered execution holds = %v, want ErrQuota", pressureErr)
	}
	for _, ref := range refs {
		if _, ok := recoveredManager.Lookup(ref.EntryId); !ok {
			t.Fatalf("quota pressure evicted execution-held entry %s", ref.EntryId)
		}
	}

	recovered.finish(turnID, recovered.records[turnID], &ScopeExit{Confirmed: true})
	if len(recovered.tempHolds[turnID]) != 0 {
		t.Fatalf("execution hold bookkeeping remained after confirmed exit: %#v", recovered.tempHolds[turnID])
	}
	writer, err := recoveredManager.Reserve(cwd, "after-exit", 1)
	if err != nil {
		t.Fatalf("quota reservation after confirmed exit: %v", err)
	}
	defer writer.Close()
	for _, ref := range refs {
		if receipt, ok := recoveredManager.Lookup(ref.EntryId); ok {
			t.Fatalf("quota pressure after confirmed exit retained Temp entry %s (expired at %s)", ref.EntryId, receipt.ExpiresAt)
		}
	}
}

// Temp dependencies are resolved against the frozen cwd and the managed manifest, never caller-provided paths.
func TestResolveTempReferenceUsesManifestWorkspace(t *testing.T) {
	dataDir, cwd := t.TempDir(), t.TempDir()
	manager, err := temp.Open(dataDir, dependencyTestEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	r := publishDependency(t, manager, cwd)
	s := &Service{temp: manager}
	ref := &p.LocalTempReference{EntryId: r.EntryID, Filename: "history.md"}
	path, release, ok := s.resolveTempReference(cwd, ref, true)
	if !ok || path != filepath.Join(cwd, r.RelativePath) {
		t.Fatalf("managed path resolution: %q, %v", path, ok)
	}
	release()
	if _, _, ok := s.resolveTempReference(t.TempDir(), ref, true); ok {
		t.Fatal("Temp reference resolved outside the manifest workspace")
	}
}

// A delivered steer persists its Temp dependency and retains the execution hold until scope exit.
func TestSteerPersistsTempReferenceUntilExit(t *testing.T) {
	dataDir, cwd := t.TempDir(), t.TempDir()
	manager, err := temp.Open(dataDir, dependencyTestEnvironment)
	if err != nil {
		t.Fatal(err)
	}
	published := publishDependency(t, manager, cwd)
	host := &startTestHost{}
	ctx, cancel := context.WithCancel(t.Context())
	s, err := NewService(ctx, host, filepath.Join(t.TempDir(), "journal"), "127.0.0.1:1", new(executionipc.Registry), manager, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait(); cancel() }()
	route := Route{Instance: uuid.New(), Generation: uuid.New()}
	turnID, executionID := uuid.New(), uuid.New()
	r := &record{Authorization: &p.LocalLaunchAuthorization{ExecutionId: executionID, DaemonInstanceId: route.Instance, RouteGeneration: route.Generation, IssuedAtMillis: time.Now().UnixMilli()}, Cwd: cwd, State: running, Requests: make(map[string]receipt), Expires: time.Now().Add(time.Hour)}
	live := &liveTurn{ready: make(chan struct{}), revoke: func() {}}
	close(live.ready)
	s.mu.Lock()
	s.records[turnID], s.live[turnID] = r, live
	s.mu.Unlock()
	q := &p.LocalTurnControl{TurnId: turnID, RequestId: "steer-request", Action: &p.LocalTurnControl_Steer{Steer: &p.LocalTurnSteer{ExecutionId: executionID, Input: "continue", TempEntries: []*p.LocalTempReference{{EntryId: published.EntryID, Filename: "history.md"}}}}}
	if got := s.Control(t.Context(), route, q, true); got.ErrorCode != "" {
		t.Fatalf("STEER with Temp dependency: %v", got)
	}
	if got := r.Requests[q.RequestId]; len(got.TempEntries) != 1 || got.TempEntries[0].EntryId != published.EntryID {
		t.Fatalf("STEER Temp reference was not persisted: %+v", got)
	}
	if len(s.tempHolds[turnID]["steer:"+q.RequestId]) != 1 {
		t.Fatalf("delivered STEER did not retain its hold: %#v", s.tempHolds[turnID])
	}
	s.finish(turnID, r, &ScopeExit{Confirmed: true})
	if len(s.tempHolds[turnID]) != 0 {
		t.Fatalf("confirmed scope exit retained steer hold: %#v", s.tempHolds[turnID])
	}
}

func TestTempUnavailableReferenceDoesNotInventFreshFallback(t *testing.T) {
	cwd := t.TempDir()
	s := &Service{}
	plan := &p.LocalTurnPlan{Runtime: "claude", Cwd: cwd, Input: "prompt", FreshSessionContext: "fallback", HandoffFile: filepath.Join(cwd, ".kk-studio", "temp", dependencyTestEnvironment, uuid.New(), "history.md")}
	launch, holds, heldRefs := s.resolvePlanInputs(plan)
	if launch.FreshSessionInput != "" || len(holds) != 0 || len(heldRefs) != 0 {
		t.Fatalf("unavailable handoff created fallback or hold: plan=%v holds=%v refs=%v", launch, holds, heldRefs)
	}
}
