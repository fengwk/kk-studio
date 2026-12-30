package localagent

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

type startTestHost struct {
	probeStarted chan struct{}
	probeRelease chan struct{}
	startCalled  chan struct{}
	startRelease chan struct{}
	startCount   atomic.Int32
}

func (*startTestHost) ListModels(context.Context, string, string) (*p.LocalModelList, error) {
	return &p.LocalModelList{Kind: p.LocalModelList_OK, Models: []*p.LocalModel{{Id: "test-model"}}}, nil
}

func (h *startTestHost) Probe(ctx context.Context, runtime string) (ProbeResult, error) {
	if h.probeStarted != nil {
		select {
		case h.probeStarted <- struct{}{}:
		case <-ctx.Done():
			return ProbeResult{}, ctx.Err()
		}
		select {
		case <-h.probeRelease:
		case <-ctx.Done():
			return ProbeResult{}, ctx.Err()
		}
	}
	v := ProbeResult{Runtime: runtime, Supported: true}
	v.Capabilities.NativeAgent = true
	v.Capabilities.Compact = true
	return v, nil
}

func (h *startTestHost) StartTurn(ctx context.Context, _ Plan, _ func(Event)) (*Turn, error) {
	h.startCount.Add(1)
	if h.startCalled != nil {
		select {
		case h.startCalled <- struct{}{}:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if h.startRelease != nil {
		select {
		case <-h.startRelease:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	return nil, errors.New("pre-process failure")
}

func (h *startTestHost) Compact(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error) {
	return h.StartTurn(ctx, plan, observe)
}

func (*startTestHost) Abort(context.Context, int64) (ControlResult, error) {
	return ControlResult{}, ErrNotActive
}
func (*startTestHost) Answer(context.Context, int64, string, QuestionAnswer) (ControlResult, error) {
	return ControlResult{}, ErrNotActive
}
func (*startTestHost) Steer(context.Context, int64, string, string) (ControlResult, error) {
	return ControlResult{Kind: "accepted"}, nil
}

func startTestService(t *testing.T, host LocalRuntimeHost, limit int) *Service {
	t.Helper()
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(func() { cancel() })
	dir := t.TempDir()
	s, err := NewService(ctx, host, filepath.Join(dir, "journal"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return limit })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.StopAdmission(); s.Wait() })
	return s
}

type unlaunchableSupervisor struct {
	fakeSupervisor
	err error
}

func (s *unlaunchableSupervisor) Start(context.Context, native.ProcessSpec) (native.ManagedProcess, error) {
	return nil, s.err
}

// A bridge that cannot be launched ends the run with an ordinary terminal frame and a confirmed exit.
func TestBridgeLaunchFailureEndsTheRun(t *testing.T) {
	cwd := t.TempDir()
	host, err := New(&unlaunchableSupervisor{err: errors.New("node is not executable")}, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	service := startTestService(t, host, 1)
	route := Route{uuid.New(), uuid.New()}
	start := startRequest(nextTestID(), cwd, route, time.Now(), false)
	if got := service.Control(t.Context(), route, start, true); got.State != accepted {
		t.Fatalf("start: %v", got)
	}
	service.work.Wait()

	auth := start.GetStart().GetAuthorization()
	got := service.Control(t.Context(), route, &p.LocalTurnControl{RunId: proto.Int64(start.GetRunId()), RequestId: "attach", Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: auth}}}, false)
	terminal := `{"type":"ended","streamEpoch":"` + got.StreamEpoch + `","seq":1,"outcome":{"kind":"failed","code":"launch_failed","message":"could not launch the local bridge"}}`
	if got.State != exited || got.StreamEpoch == "" || got.LastCursor != 2 || got.Terminal.GetEventJson() != terminal || got.Exit == nil || !got.Exit.Confirmed {
		t.Fatalf("attach: %v, want terminal %s", got, terminal)
	}

	stream, err := service.Subscribe(&p.AgentTurnOpen{RunId: start.GetRunId(), ExecutionId: auth.ExecutionId, StreamEpoch: got.StreamEpoch})
	if err != nil {
		t.Fatal(err)
	}
	var events []*p.AgentTurnEvent
	for cursor := uint64(0); cursor < 2; cursor++ {
		data, err := stream.Next(t.Context(), cursor)
		if err != nil {
			t.Fatal(err)
		}
		event := new(p.AgentTurnEvent)
		if err := proto.Unmarshal(data, event); err != nil {
			t.Fatal(err)
		}
		events = append(events, event)
	}
	if events[0].Cursor != 1 || events[0].GetTerminal().GetEventJson() != terminal || events[1].Cursor != 2 || !proto.Equal(events[1].GetExit(), got.Exit) {
		t.Fatalf("events: %v", events)
	}
	if _, err := stream.Next(t.Context(), 2); !errors.Is(err, io.EOF) {
		t.Fatalf("stream must finish: %v", err)
	}
}

func startRequest(turn int64, cwd string, route Route, issued time.Time, nativeAgent bool) *p.LocalTurnControl {
	plan := &p.LocalTurnPlan{Runtime: "claude", Cwd: cwd, Input: "request"}
	if nativeAgent {
		plan.NativeAgent = "agent"
	}
	return &p.LocalTurnControl{RunId: proto.Int64(turn), RequestId: uuid.New(), Action: &p.LocalTurnControl_Start{Start: &p.LocalTurnStart{Plan: plan, Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID(), DaemonInstanceId: route.Instance, RouteGeneration: route.Generation, IssuedAtMillis: issued.UnixMilli()}}}}
}

func awaitStartProbe(t *testing.T, host *startTestHost, result <-chan *p.LocalTurnResult) {
	t.Helper()
	select {
	case <-host.probeStarted:
	case got := <-result:
		t.Fatalf("START returned before reaching the controlled probe: %v", got)
	case <-time.After(fakeHostWait):
		t.Fatal("timed out waiting for the START probe")
	}
}

func awaitNoStartEvidence(t *testing.T, s *Service, route Route, q *p.LocalTurnControl, evidence p.LocalNoStartEvidence) *p.LocalTurnResult {
	t.Helper()
	deadline := time.After(3 * time.Second)
	for {
		got := s.Control(t.Context(), route, &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization()}}}, false)
		if got.NoStartEvidence == evidence {
			return got
		}
		select {
		case <-deadline:
			t.Fatalf("evidence %v not observed: %v", evidence, got)
		case <-time.After(time.Millisecond):
		}
	}
}

// A blocked capability probe must not retain the service lock needed to admit
// or settle another turn.
func TestStartProbeDoesNotBlockOtherTurns(t *testing.T) {
	cwd := t.TempDir()
	host := &startTestHost{probeStarted: make(chan struct{}, 1), probeRelease: make(chan struct{}), startCalled: make(chan struct{}, 2)}
	s := startTestService(t, host, 2)
	releaseProbe := sync.OnceFunc(func() { close(host.probeRelease) })
	defer releaseProbe()
	route := Route{uuid.New(), uuid.New()}
	probeStart := startRequest(nextTestID(), cwd, route, time.Now(), true)
	result := make(chan *p.LocalTurnResult, 1)
	go func() { result <- s.Control(t.Context(), route, probeStart, true) }()
	awaitStartProbe(t, host, result)

	plainStart := startRequest(nextTestID(), cwd, route, time.Now(), false)
	second := make(chan *p.LocalTurnResult, 1)
	go func() { second <- s.Control(t.Context(), route, plainStart, true) }()
	if got := awaitFakeHostValue(t, second, "second turn admission during the blocked probe"); got.State != accepted {
		t.Fatalf("second turn did not progress during probe: %v", got)
	}
	// The second turn's terminal observation must likewise be journaled during the probe.
	proof := awaitNoStartEvidence(t, s, route, plainStart, p.LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE)
	if proof.Terminal == nil {
		t.Fatalf("second turn lost its terminal notification: %v", proof)
	}
	releaseProbe()
	if got := awaitFakeHostValue(t, result, "probed turn admission"); got.State != accepted {
		t.Fatalf("probed turn: %v", got)
	}
}

func TestListModelsWithoutControlID(t *testing.T) {
	host := &startTestHost{}
	service := startTestService(t, host, 1)
	request := &p.LocalTurnControl{RequestId: "models-request", Action: &p.LocalTurnControl_ListModels{ListModels: &p.LocalModelQuery{Runtime: "claude", Cwd: t.TempDir()}}}
	result := service.Control(t.Context(), Route{Instance: uuid.New(), Generation: uuid.New()}, request, false)
	if result.RunId != nil || result.RequestId != request.RequestId || result.GetModels().GetKind() != p.LocalModelList_OK || len(result.GetModels().GetModels()) != 1 || result.GetModels().GetModels()[0].GetId() != "test-model" {
		t.Fatalf("unexpected model list result: %v", result)
	}
}

// A same-route seal written while START is probing wins the final journal
// admission check, so the delayed START cannot create a process.
func TestSealWinsRaceWithBlockedStartProbe(t *testing.T) {
	host := &startTestHost{probeStarted: make(chan struct{}, 1), probeRelease: make(chan struct{}), startCalled: make(chan struct{}, 1)}
	s := startTestService(t, host, 1)
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), t.TempDir(), route, time.Now(), true)
	result := make(chan *p.LocalTurnResult, 1)
	go func() { result <- s.Control(t.Context(), route, q, true) }()
	awaitStartProbe(t, host, result)

	attach := &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization(), SealIfUnstarted: true}}}
	if got := s.Control(t.Context(), route, attach, true); got.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_SEALED || got.State != notStarted {
		t.Fatalf("seal result: %v", got)
	}
	close(host.probeRelease)
	if got := awaitFakeHostValue(t, result, "sealed START reply"); got.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_SEALED || got.State != notStarted {
		t.Fatalf("delayed START escaped seal: %v", got)
	}
	if got := host.startCount.Load(); got != 0 {
		t.Fatalf("sealed START launched host %d times", got)
	}
}

// The final admission callback is rechecked only after the slow probe completes.
func TestAdmissionGateRecheckedAfterProbe(t *testing.T) {
	host := &startTestHost{probeStarted: make(chan struct{}, 1), probeRelease: make(chan struct{}), startCalled: make(chan struct{}, 1)}
	s := startTestService(t, host, 1)
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), t.TempDir(), route, time.Now(), true)
	gateReached := make(chan struct{})
	result := make(chan *p.LocalTurnResult, 1)
	gate := func(admit func(bool) *p.LocalTurnResult) *p.LocalTurnResult {
		close(gateReached)
		return admit(false)
	}
	go func() { result <- s.ControlWithAdmission(t.Context(), route, q, true, gate) }()
	awaitStartProbe(t, host, result)
	select {
	case <-gateReached:
		t.Fatal("final admission gate ran while probe remained blocked")
	default:
	}
	close(host.probeRelease)
	got := awaitFakeHostValue(t, result, "START reply after rechecking admission")
	if got.ErrorCode != "ADMISSION_PAUSED" || got.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION || host.startCount.Load() != 0 {
		t.Fatalf("pause was not enforced at final admission: %v", got)
	}
}

// Pre-process host failures are durable no-start evidence and release the only
// concurrent execution slot without inventing a process exit receipt.
func TestPreProcessFailureReleasesConcurrentSlot(t *testing.T) {
	cwd := t.TempDir()
	host := &startTestHost{startCalled: make(chan struct{}, 2)}
	s := startTestService(t, host, 1)
	route := Route{uuid.New(), uuid.New()}
	first := startRequest(nextTestID(), cwd, route, time.Now(), false)
	if got := s.Control(t.Context(), route, first, true); got.State != accepted {
		t.Fatalf("first admission: %v", got)
	}
	awaitFakeHostValue(t, host.startCalled, "host to start the first turn")
	proof := awaitNoStartEvidence(t, s, route, first, p.LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE)
	if proof.Exit != nil || proof.Terminal == nil || proof.State != notStarted {
		t.Fatalf("pre-process receipt fabricated an exit or lost its error: %v", proof)
	}
	second := startRequest(nextTestID(), cwd, route, time.Now(), false)
	if got := s.Control(t.Context(), route, second, true); got.State != accepted {
		t.Fatalf("pre-process failure retained concurrency slot: %v", got)
	}
	awaitFakeHostValue(t, host.startCalled, "host to start the second turn")
}

// A small positive Studio clock offset still permits reconciliation and launch.
func TestStartWithinLaunchClockSkew(t *testing.T) {
	host := &startTestHost{}
	s := startTestService(t, host, 1)
	now := time.Now().Truncate(time.Millisecond)
	s.mu.Lock()
	s.now = func() time.Time { return now }
	s.mu.Unlock()
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), t.TempDir(), route, now.Add(5*time.Second), false)
	a := &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization()}}}
	if got := s.Control(t.Context(), route, a, false); got.GetState() != notStarted || got.GetErrorCode() != "" || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
		t.Errorf("ATTACH within clock skew: %v", got)
	}
	if got := s.Control(t.Context(), route, q, true); got.GetState() != accepted || got.GetErrorCode() != "" {
		t.Errorf("START within clock skew: %v", got)
	}
	s.StopAdmission()
	s.Wait()
	if got := host.startCount.Load(); got != 1 {
		t.Errorf("host called %d times, want 1", got)
	}
}

// Without a record, a far-future authorization is not evidence of absence.
// START must explicitly reject it and leave proof for a later ATTACH.
func TestStartBeyondLaunchClockSkew(t *testing.T) {
	host := &startTestHost{}
	s := startTestService(t, host, 1)
	now := time.Now().Truncate(time.Millisecond)
	s.mu.Lock()
	s.now = func() time.Time { return now }
	s.mu.Unlock()
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), t.TempDir(), route, now.Add(11*time.Second), false)
	proof := p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION
	if got := s.Control(t.Context(), route, q, true); got.GetErrorCode() != "AUTHORIZATION_EXPIRED" || got.GetState() != notStarted || got.GetNoStartEvidence() != proof {
		t.Errorf("START beyond clock skew: %v", got)
	}
	a := &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization()}}}
	if got := s.Control(t.Context(), route, a, false); got.GetState() != notStarted || got.GetNoStartEvidence() != proof {
		t.Errorf("ATTACH after definitive rejection: %v", got)
	}
	s.StopAdmission()
	s.Wait()
	if got := host.startCount.Load(); got != 0 {
		t.Errorf("rejected START called the host %d times", got)
	}
}

// Sealing a fresh, slightly future authorization requires a durable tombstone;
// sealing outside the skew budget cannot infer absence or write a record.
func TestSealLaunchClockSkew(t *testing.T) {
	s := startTestService(t, nil, 1)
	now := time.Now().Truncate(time.Millisecond)
	s.mu.Lock()
	s.now = func() time.Time { return now }
	s.mu.Unlock()
	route := Route{uuid.New(), uuid.New()}
	cwd := t.TempDir()
	attach := func(offset time.Duration) (*p.LocalTurnResult, string) {
		q := startRequest(nextTestID(), cwd, route, now.Add(offset), false)
		a := &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization(), SealIfUnstarted: true}}}
		return s.Control(t.Context(), route, a, false), s.file(q.GetRunId())
	}
	got, file := attach(5 * time.Second)
	proof := p.LocalNoStartEvidence_LOCAL_NO_START_SEALED
	if got.GetState() != notStarted || got.GetErrorCode() != "" || got.GetNoStartEvidence() != proof {
		t.Errorf("seal within clock skew: %v", got)
	}
	if body, err := os.ReadFile(file); err != nil {
		t.Errorf("read seal tombstone: %v", err)
	} else if r, err := decodeRecord(body); err != nil || r.State != notStarted || r.NoStartEvidence != proof {
		t.Errorf("invalid seal tombstone: %v, %v", r, err)
	}
	got, file = attach(11 * time.Second)
	if got.GetState() != unknown || got.GetErrorCode() != "" || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
		t.Errorf("seal beyond clock skew: %v", got)
	}
	if _, err := os.Stat(file); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("seal beyond clock skew wrote a tombstone: %v", err)
	}
}

// Full capacity cannot prove absence within the launch window. After that window,
// a healthy original route can seal by age without retaining another record.
func TestSealExpiredOfferWithFullJournalRejectsLateStartAfterClockRollback(t *testing.T) {
	host := &startTestHost{probeStarted: make(chan struct{}, 1), probeRelease: make(chan struct{})}
	s := startTestService(t, host, 1)
	releaseProbe := sync.OnceFunc(func() { close(host.probeRelease) })
	defer releaseProbe()
	issued := time.Now().Truncate(time.Millisecond)
	current := issued
	s.mu.Lock()
	s.now = func() time.Time { return current }
	for i := 0; i < maxRecords; i++ {
		id := nextTestID()
		expires := issued.Add(journalWindow)
		if i == 0 {
			expires = issued.Add(2 * launchWindow)
		}
		r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: id}, State: exited,
			Exit: &p.LocalTurnExit{Confirmed: true}, Requests: make(map[string]requestReceipt), Expires: expires}
		if !s.save(id, r) {
			s.mu.Unlock()
			t.Fatal("could not fill journal")
		}
		s.records[id] = r
	}
	s.mu.Unlock()
	setClock := func(at time.Time) {
		s.mu.Lock()
		current = at
		s.mu.Unlock()
	}
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), t.TempDir(), route, issued, true)
	a := &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization(), SealIfUnstarted: true}}}
	if got := s.Control(t.Context(), route, a, false); got.GetErrorCode() != "CAPACITY" || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
		t.Fatalf("in-window full journal did not require a tombstone: %v", got)
	}
	inFlight := make(chan *p.LocalTurnResult, 1)
	go func() { inFlight <- s.Control(t.Context(), route, q, true) }()
	awaitStartProbe(t, host, inFlight)
	setClock(issued.Add(launchWindow))
	for _, foreign := range []Route{{uuid.New(), route.Generation}, {route.Instance, uuid.New()}} {
		if got := s.Control(t.Context(), foreign, a, false); got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
			t.Fatalf("foreign route inferred absence: %v", got)
		}
	}
	if got := s.Control(t.Context(), route, a, false); got.GetState() != notStarted || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_SEALED || got.GetErrorCode() != "" {
		t.Fatalf("expired launch within retention did not seal at capacity: %v", got)
	}
	if _, err := os.Stat(s.file(q.GetRunId())); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("age-based seal persisted an extra record: %v", err)
	}

	// Let an unrelated record expire, then roll back into the launch window.
	// Both the delayed probe and a later START would otherwise have space to run.
	setClock(issued.Add(2 * launchWindow))
	s.Control(t.Context(), route, a, false)
	setClock(issued.Add(time.Second))
	releaseProbe()
	if got := awaitFakeHostValue(t, inFlight, "START reply after the age-based seal"); got.GetErrorCode() != "AUTHORIZATION_EXPIRED" || got.GetState() != notStarted {
		t.Fatalf("in-flight START escaped its age-based seal: %v", got)
	}
	if got := s.Control(t.Context(), route, q, true); got.GetState() != notStarted || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION || host.startCount.Load() != 0 {
		t.Fatalf("late START escaped its age-based seal: %v", got)
	}
}

func TestSealDoesNotInferAbsenceAfterRetentionOrWithFailedJournal(t *testing.T) {
	cwd := t.TempDir()
	s := startTestService(t, nil, 1)
	route := Route{uuid.New(), uuid.New()}
	now := time.Now().Truncate(time.Millisecond)
	s.mu.Lock()
	s.now = func() time.Time { return now }
	s.mu.Unlock()
	attach := func(issued time.Time) *p.LocalTurnResult {
		q := startRequest(nextTestID(), cwd, route, issued, false)
		a := &p.LocalTurnControl{RunId: proto.Int64(q.GetRunId()), RequestId: uuid.New(), Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: q.GetStart().GetAuthorization(), SealIfUnstarted: true}}}
		return s.Control(t.Context(), route, a, false)
	}
	if got := attach(now.Add(-journalWindow)); got.GetHistory() != expired || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
		t.Fatalf("seal after journal retention: %v", got)
	}
	s.mu.Lock()
	s.failed = errors.New("fixture journal failure")
	s.mu.Unlock()
	if got := attach(now.Add(-launchWindow)); got.GetErrorCode() != "JOURNAL_UNAVAILABLE" || got.GetNoStartEvidence() != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
		t.Fatalf("seal with failed journal: %v", got)
	}
}

// A run lost in a Daemon crash remains unknown until abandoned, but it no
// longer occupies one of the concurrent live-session slots after restart.
func TestCrashedRunReleasesConcurrencySlot(t *testing.T) {
	dir := t.TempDir()
	journalDir := filepath.Join(dir, "journal")
	s, err := NewService(t.Context(), nil, journalDir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	id := nextTestID()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(journalWindow)}
	s.mu.Lock()
	s.records[id] = r
	if !s.save(id, r) {
		s.mu.Unlock()
		t.Fatal(s.failed)
	}
	s.mu.Unlock()
	s.StopAdmission()
	s.Wait()
	restarted, err := NewService(t.Context(), &startTestHost{}, journalDir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { restarted.StopAdmission(); restarted.Wait() })
	route := Route{uuid.New(), uuid.New()}
	got := restarted.Control(t.Context(), route, startRequest(nextTestID(), t.TempDir(), route, time.Now(), false), true)
	if got.ErrorCode != "" || got.State != accepted {
		t.Fatalf("a run lost in the crash still blocks new turns: %v", got)
	}
}

// A run whose process exit cannot be confirmed keeps that fact in the journal without
// occupying a concurrent session slot.
func TestUnconfirmedExitReleasesConcurrencySlot(t *testing.T) {
	cwd := t.TempDir()
	host, err := New(&unlaunchableSupervisor{err: native.ErrScopeNotConverged}, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	s := startTestService(t, host, 1)
	route := Route{uuid.New(), uuid.New()}
	first := startRequest(nextTestID(), cwd, route, time.Now(), false)
	if got := s.Control(t.Context(), route, first, true); got.State != accepted {
		t.Fatalf("start: %v", got)
	}
	s.work.Wait()
	attach := &p.LocalTurnControl{RunId: proto.Int64(first.GetRunId()), RequestId: "attach", Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: first.GetStart().GetAuthorization()}}}
	if got := s.Control(t.Context(), route, attach, false); got.State != logicalEnd || got.Exit == nil || got.Exit.Confirmed {
		t.Fatalf("unconfirmed exit: %v", got)
	}
	if got := s.Control(t.Context(), route, startRequest(nextTestID(), cwd, route, time.Now(), false), true); got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("an unconfirmed exit still blocks new turns: %v", got)
	}
}

// Only a matching original route can turn a deterministic rejection/expiry
// into evidence; a moved route cannot infer absence.
func TestStartRejectionProofIsRouteScoped(t *testing.T) {
	cwd := t.TempDir()
	s := startTestService(t, &startTestHost{}, 1)
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), cwd, route, time.Now().Add(-launchWindow-time.Second), false)
	if got := s.Control(t.Context(), route, q, true); got.ErrorCode != "AUTHORIZATION_EXPIRED" || got.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION {
		t.Fatalf("original route expiry proof: %v", got)
	}
	other := Route{uuid.New(), uuid.New()}
	moved := startRequest(nextTestID(), cwd, route, time.Now().Add(-launchWindow-time.Second), false)
	moved.RunId = proto.Int64(nextTestID())
	if got := s.Control(t.Context(), other, moved, true); got.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED {
		t.Fatalf("different route produced no-start evidence: %v", got)
	}
}

func (*startTestHost) StopJob(context.Context, int64, string) (ControlResult, error) {
	return ControlResult{}, ErrUnsupported
}
func (*startTestHost) Approve(context.Context, int64, string, string, string) (ControlResult, error) {
	return ControlResult{}, errors.New("unexpected approve")
}
