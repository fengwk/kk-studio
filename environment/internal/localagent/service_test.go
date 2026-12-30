package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

// Persisted acceptance survives a lost START reply and a daemon restart. A
// stopped question, terminal event and supervisor exit settle independently.
func TestJournalTurnLifecycle(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	bridge := newFakeBridge(t)
	stop := context.AfterFunc(ctx, func() { _ = bridge.fromHost.Close(); _ = bridge.toHost.Close() })
	defer stop()
	supervisor := &fakeSupervisor{process: bridge}
	cwd := t.TempDir()
	host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(cwd, "journal")
	service, err := NewService(ctx, host, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	route := Route{uuid.New(), uuid.New()}
	id, execution := nextTestID(), nextTestID()
	auth := &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution, EnvironmentOwner: true, DaemonInstanceId: route.Instance, RouteGeneration: route.Generation, IssuedAtMillis: time.Now().UnixMilli()}
	plan := &p.LocalTurnPlan{Runtime: "claude", Cwd: cwd, Input: "fixture", FreshSessionPrefix: "context"}
	start := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "start", Action: &p.LocalTurnControl_Start{Start: &p.LocalTurnStart{Plan: plan, Authorization: auth}}}
	attach := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "attach", Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: auth}}}
	call := func(q *p.LocalTurnControl) *p.LocalTurnResult { return service.Control(ctx, route, q, true) }
	if got := call(attach); got.State != notStarted {
		t.Fatalf("fresh absence: %v", got)
	}
	if got := call(start); got.State != accepted {
		t.Fatalf("start: %v", got)
	}
	reader := json.NewDecoder(bridge.fromHost)
	var cmd command
	if err := reader.Decode(&cmd); err != nil || cmd.Type != "start" {
		t.Fatalf("first command: %v, %v", cmd, err)
	}
	var sent Plan
	if err := json.Unmarshal(cmd.Plan, &sent); err != nil || (sent.Input != "fixture" || sent.FreshSessionPrefix != "context") {
		t.Fatalf("unexpected frozen input: %v", err)
	}
	epoch := cmd.StreamEpoch
	retry := proto.CloneOf(start)
	retry.RequestId = "lost-response"
	if got := call(retry); got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("duplicate: %v", got)
	}
	retry.GetStart().Plan.Model = "different"
	if got := call(retry); got.ErrorCode != "PLAN_CONFLICT" {
		t.Fatalf("conflict: %v", got)
	}
	retry.RunId = proto.Int64(nextTestID())
	if got := call(retry); got.State != notStarted || got.ErrorCode != "CAPACITY" {
		t.Fatalf("quota: %v", got)
	}
	writeFrame(t, bridge.toHost, Event{Type: "session", StreamEpoch: epoch, Seq: 1, NativeSessionID: "saved", Capabilities: Capabilities{Answer: true, Steer: true}})
	writeFrame(t, bridge.toHost, Event{Type: "question", StreamEpoch: epoch, Seq: 2, RequestID: "question-1"})
	open := &p.AgentTurnOpen{RunId: id, ExecutionId: execution, StreamEpoch: epoch}
	var stream *Subscription
	for stream == nil {
		stream, _ = service.Subscribe(open)
		if stream == nil {
			select {
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			case <-time.After(time.Millisecond):
			}
		}
	}
	for cursor := uint64(0); cursor < 2; cursor++ {
		if _, err := stream.Next(ctx, cursor); err != nil {
			t.Fatal(err)
		}
	}
	attach.GetAttach().StreamEpoch, attach.GetAttach().CommittedCursor = epoch, 2
	if got := call(attach); got.QuestionId != "question-1" || got.AckedCursor != 0 {
		t.Fatalf("ATTACH must not ACK: %v", got)
	}
	stale := proto.CloneOf(open)
	stale.StreamEpoch = "stale-epoch"
	if _, err := service.Subscribe(stale); !errors.Is(err, ErrJournalGap) {
		t.Fatalf("stale epoch: %v", err)
	}
	ack := &p.AgentTurnAck{RunId: id, StreamEpoch: epoch, CommittedCursor: 2}
	if err := stream.Ack(ack, 1); !errors.Is(err, ErrJournalGap) {
		t.Fatalf("unsent ACK: %v", err)
	}
	if err := stream.Ack(ack, 2); err != nil {
		t.Fatal(err)
	}
	steer := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "steer:2", Action: &p.LocalTurnControl_Steer{Steer: &p.LocalTurnSteer{ExecutionId: execution, Input: "one input"}}}
	query := proto.CloneOf(steer)
	query.ReceiptOnly = true
	if got := call(query); got.ErrorCode != "DELIVERY_UNKNOWN" {
		t.Fatalf("receipt-only miss must report uncertainty without dispatch: %v", got)
	}
	steerCtx, stopSteer := context.WithCancel(ctx)
	defer stopSteer()
	steerReply := make(chan *p.LocalTurnResult, 1)
	go func() { steerReply <- service.Control(steerCtx, route, steer, true) }()
	if err := reader.Decode(&cmd); err != nil || cmd.Type != "steer" || cmd.Input != "one input" {
		t.Fatalf("steer: %v, %v", cmd, err)
	}
	stopSteer() // The native input was written; disconnect cannot cancel this receipt.
	if got := call(steer); got.ErrorCode != "DELIVERY_PENDING" {
		t.Fatalf("steer still in flight: %v", got)
	}
	writeFrame(t, bridge.toHost, map[string]any{"type": "result", "id": cmd.ID, "outcome": ControlResult{Kind: "accepted"}})
	gotSteer := awaitFakeHostValue(t, steerReply, "STEER receipt")
	query = proto.CloneOf(steer)
	query.ReceiptOnly = true
	if got := call(query); gotSteer.ErrorCode != "" || got.ControlReceiptJson != gotSteer.ControlReceiptJson || got.ControlReceiptJson == "" {
		t.Fatalf("steer receipt did not reconcile: %v (original %v)", got, gotSteer)
	}
	// Copy the private on-disk image as it would be seen after loss of the process. The copy
	// keeps the owner-only directory and file permissions that the journal loader requires.
	restartDir := t.TempDir()
	body, err := os.ReadFile(service.file(id))
	if err != nil {
		t.Fatal(err)
	}
	if err := native.EnsurePrivateDirectory(restartDir); err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(filepath.Join(restartDir, strconv.FormatInt(id, 10)+".json"), body); err != nil {
		t.Fatal(err)
	}
	restarted, err := NewService(ctx, host, restartDir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	otherRoute := Route{uuid.New(), uuid.New()}
	if replay := restarted.Control(ctx, otherRoute, steer, false); replay.ControlReceiptJson != gotSteer.ControlReceiptJson {
		t.Fatalf("steer receipt after daemon restart: %v", replay)
	}
	if got := restarted.Control(ctx, otherRoute, start, true); got.State != logicalEnd || !strings.Contains(got.Terminal.GetEventJson(), "runtime_exited") || got.Exit != nil || got.AckedCursor != 2 || got.QuestionId != "" {
		t.Fatalf("restart: %v", got)
	}
	changed := proto.CloneOf(attach)
	changed.GetAttach().Authorization.EnvironmentOwner = false
	if got := restarted.Control(ctx, otherRoute, changed, false); got.ErrorCode != "IDENTITY_CONFLICT" {
		t.Fatalf("changed owner authorization after restart: %v", got)
	}
	absent := proto.CloneOf(attach)
	absent.RunId = proto.Int64(nextTestID())
	if got := restarted.Control(ctx, otherRoute, absent, true); got.State != unknown {
		t.Fatalf("different instance cannot prove absence: %v", got)
	}
	absent.GetAttach().Authorization.IssuedAtMillis = time.Now().Add(-2 * journalWindow).UnixMilli()
	if got := restarted.Control(ctx, otherRoute, absent, true); got.History != expired {
		t.Fatalf("expired: %v", got)
	}
	abort := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "stop", Action: &p.LocalTurnControl_Abort{Abort: &p.LocalTurnAbort{ExecutionId: execution}}}
	result := make(chan *p.LocalTurnResult, 1)
	go func() { result <- call(abort) }()
	if err := reader.Decode(&cmd); err != nil || cmd.Type != "abort" {
		t.Fatalf("interrupt: %v, %v", cmd, err)
	}
	writeFrame(t, bridge.toHost, map[string]any{"type": "result", "id": cmd.ID, "outcome": ControlResult{Kind: "accepted"}})
	if got := awaitFakeHostValue(t, result, "ABORT receipt"); got.ErrorCode != "" || got.Terminal != nil || got.Exit != nil {
		t.Fatalf("abort receipt: %v", got)
	}
	if got := call(abort); got.ControlReceiptJson == "" {
		t.Fatalf("abort must replay receipt: %v", got)
	}
	writeFrame(t, bridge.toHost, Event{Type: "ended", StreamEpoch: epoch, Seq: 3})
	readEvent := func(cursor uint64) *p.AgentTurnEvent {
		t.Helper()
		data, err := stream.Next(ctx, cursor)
		if err != nil {
			t.Fatal(err)
		}
		e := new(p.AgentTurnEvent)
		if err := proto.Unmarshal(data, e); err != nil {
			t.Fatal(err)
		}
		return e
	}
	if got := readEvent(2); got.GetTerminal() == nil || got.GetExit() != nil {
		t.Fatalf("terminal: %v", got)
	}
	if got := call(attach); got.State != logicalEnd || got.QuestionId != "" || got.Exit != nil {
		t.Fatalf("scope exited too early: %v", got)
	}
	_ = bridge.toHost.Close()
	close(bridge.exited)
	if got := readEvent(3); got.GetExit() == nil || !got.GetExit().Confirmed {
		t.Fatalf("exit proof: %v", got)
	}
	if _, err := stream.Next(ctx, 4); !errors.Is(err, io.EOF) {
		t.Fatalf("stream must finish: %v", err)
	}
	service.work.Wait()
	assertTurnReleased(t, host, id)
	if got := call(start); got.ErrorCode != "" || got.State != exited || got.Terminal == nil || !got.Exit.GetConfirmed() || got.StreamEpoch != epoch {
		t.Fatalf("start replay after exit: %v", got)
	}
	service.StopAdmission()
	service.Wait()
	if len(supervisor.specs) != 1 {
		t.Fatalf("unexpected starts: %d", len(supervisor.specs))
	}
}

func assertTurnReleased(t *testing.T, runtimeHost LocalRuntimeHost, id int64) {
	t.Helper()
	if _, ok := runtimeHost.(*host).turns[id]; ok {
		t.Fatal("host retained finished turn")
	}
}

type controlCallHost struct {
	startTestHost
	calls   int
	onAbort func()
}

func (h *controlCallHost) call() (ControlResult, error) {
	h.calls++
	return ControlResult{Kind: "accepted"}, nil
}
func (h *controlCallHost) Abort(context.Context, int64) (ControlResult, error) {
	if h.onAbort != nil {
		h.onAbort()
	}
	return h.call()
}
func (h *controlCallHost) Approve(context.Context, int64, string, string, string) (ControlResult, error) {
	return h.call()
}
func (h *controlCallHost) Steer(context.Context, int64, string, string) (ControlResult, error) {
	return h.call()
}
func (h *controlCallHost) Answer(context.Context, int64, string, QuestionAnswer) (ControlResult, error) {
	return h.call()
}

// The Server decides from these codes whether a message is queued again or an answer is refused,
// and matches the rejection to its execution, so a rejected request must report both and never
// reach the native runtime.
func TestControlRejectedBeforeDelivery(t *testing.T) {
	instance, run, execution := uuid.New(), nextTestID(), nextTestID()
	otherExecution := nextTestID()
	steer := func(execution int64) *p.LocalTurnControl {
		return &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", Action: &p.LocalTurnControl_Steer{Steer: &p.LocalTurnSteer{ExecutionId: execution, Input: "more"}}}
	}
	answer := func(question string) *p.LocalTurnControl {
		return &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", Action: &p.LocalTurnControl_Answer{Answer: &p.LocalTurnAnswer{ExecutionId: execution, QuestionId: question, AnswerJson: `{"kind":"declined"}`}}}
	}
	abort := &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", Action: &p.LocalTurnControl_Abort{Abort: &p.LocalTurnAbort{ExecutionId: execution}}}
	approve := func(execution int64, id string, decision p.LocalTurnApprove_Decision, reason string) *p.LocalTurnControl {
		return &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", Action: &p.LocalTurnControl_Approve{Approve: &p.LocalTurnApprove{ExecutionId: execution, ApprovalId: id, Decision: decision, Reason: reason}}}
	}
	allow := approve(execution, "approval-1", p.LocalTurnApprove_ALLOW, "")
	stopJob := &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", Action: &p.LocalTurnControl_StopJob{StopJob: &p.LocalTurnStopJob{ExecutionId: execution}}}
	blank := steer(execution)
	blank.GetSteer().Input = "\u00a0"
	malformed := answer("question")
	malformed.GetAnswer().AnswerJson = "{"
	unsupported := answer("question")
	unsupported.GetAnswer().AnswerJson = `{"kind":"future"}`
	receipt := steer(execution)
	receipt.ReceiptOnly = true
	receiptStopJob := &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", ReceiptOnly: true, Action: &p.LocalTurnControl_StopJob{StopJob: &p.LocalTurnStopJob{ExecutionId: execution, JobId: "job-1"}}}
	receiptAbort := &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request", ReceiptOnly: true, Action: &p.LocalTurnControl_Abort{Abort: &p.LocalTurnAbort{ExecutionId: execution}}}
	otherRun := steer(execution)
	otherRun.RunId = proto.Int64(nextTestID())
	stopped := func(s *Service, _ *journalRecord) { delete(s.live, run) }
	requests := func(count int) func(*Service, *journalRecord) {
		return func(_ *Service, r *journalRecord) {
			for range count {
				r.Requests[uuid.New()] = requestReceipt{}
			}
		}
	}
	ready := make(chan struct{})
	close(ready)
	for _, tc := range []struct {
		name    string
		control *p.LocalTurnControl
		change  func(*Service, *journalRecord)
		want    string
		calls   int
	}{
		{name: "unknown run", control: otherRun, want: "UNKNOWN_EXECUTION"},
		{name: "another execution", control: steer(otherExecution), want: "UNKNOWN_EXECUTION"},
		{name: "no action", control: &p.LocalTurnControl{RunId: proto.Int64(run), RequestId: "request"}, want: "INVALID_REQUEST"},
		{name: "blank input", control: blank, want: "INVALID_INPUT"},
		{name: "stop without a job", control: stopJob, want: "INVALID_INPUT"},
		{name: "malformed answer", control: malformed, want: "INVALID_ANSWER"},
		{name: "unsupported answer", control: unsupported, want: "INVALID_ANSWER"},
		{name: "run without a live process", control: steer(execution), change: stopped, want: "NOT_ACTIVE"},
		{name: "ended run", control: abort, change: func(_ *Service, r *journalRecord) { r.Terminal = &p.LocalTurnTerminal{} }, want: "NOT_ACTIVE"},
		{name: "input over another Daemon instance", control: steer(execution), change: func(_ *Service, r *journalRecord) { r.Authorization.DaemonInstanceId = uuid.New() }, want: "UNKNOWN_EXECUTION"},
		{name: "answer to another question", control: answer("earlier"), want: "STALE_QUESTION"},
		{name: "second answer", control: answer("question"), change: func(_ *Service, r *journalRecord) { r.Requests["first"] = requestReceipt{Question: "question"} }, want: "ANSWER_ALREADY_SUBMITTED"},
		{name: "receipt of an unseen request", control: receipt, want: "DELIVERY_UNKNOWN"},
		{name: "receipt-only stop job is rejected", control: receiptStopJob, want: "INVALID_REQUEST"},
		{name: "receipt-only abort is rejected", control: receiptAbort, want: "INVALID_REQUEST"},
		{name: "receipt after the process ended", control: receipt, change: stopped, want: "NOT_ACTIVE"},
		{name: "request budget", control: steer(execution), change: requests(requestBudget), want: "CAPACITY"},
		{name: "stop uses its reserved slot", control: abort, change: requests(requestBudget), calls: 1},
		{name: "decision for another execution", control: approve(otherExecution, "approval-1", p.LocalTurnApprove_ALLOW, ""), want: "UNKNOWN_EXECUTION"},
		{name: "decision without an approval", control: approve(execution, "", p.LocalTurnApprove_ALLOW, ""), want: "INVALID_INPUT"},
		{name: "unspecified decision", control: approve(execution, "approval-1", p.LocalTurnApprove_DECISION_UNSPECIFIED, ""), want: "INVALID_INPUT"},
		{name: "oversized denial reason", control: approve(execution, "approval-1", p.LocalTurnApprove_DENY, strings.Repeat("x", maxApprovalReason+1)), want: "INVALID_INPUT"},
		{name: "decision after the process ended", control: allow, change: stopped, want: "NOT_ACTIVE"},
		{name: "decisions do not spend the request budget", control: allow, change: requests(requestBudget + 1), calls: 1},
		{name: "stop budget", control: abort, change: requests(requestBudget + 1), want: "CAPACITY"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			host := new(controlCallHost)
			s := startTestService(t, host, 1)
			r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution, DaemonInstanceId: instance}, State: running, Epoch: "epoch", Question: "question", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
			s.mu.Lock()
			s.records[run], s.live[run] = r, &liveTurn{ready: ready, revoke: func() {}}
			if tc.change != nil {
				tc.change(s, r)
			}
			s.mu.Unlock()
			got := s.Control(t.Context(), Route{Instance: instance}, tc.control, true)
			wantExecution := execution
			switch tc.name {
			case "another execution", "decision for another execution":
				wantExecution = otherExecution
			case "no action", "receipt-only stop job is rejected", "receipt-only abort is rejected":
				wantExecution = 0
			}
			if got.ErrorCode != tc.want || got.GetRunId() != tc.control.GetRunId() || got.RequestId != "request" || got.GetExecutionId() != wantExecution || host.calls != tc.calls {
				t.Fatalf("code=%q execution=%d calls=%d, want %q %d %d", got.ErrorCode, got.GetExecutionId(), host.calls, tc.want, wantExecution, tc.calls)
			}
			if tc.control == unsupported {
				retry := answer("question")
				retry.RequestId = "corrected"
				if reply := s.Control(t.Context(), Route{Instance: instance}, retry, true); reply.ErrorCode != "" || reply.ControlReceiptJson == "" || host.calls != 1 {
					t.Fatalf("corrected answer: %v calls=%d", reply, host.calls)
				}
			}
		})
	}
}

func TestAbortReceiptAfterTerminalClearsQuestion(t *testing.T) {
	h := new(controlCallHost)
	s := startTestService(t, h, 1)
	route := Route{uuid.New(), uuid.New()}
	id, execution := nextTestID(), nextTestID()
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution, DaemonInstanceId: route.Instance}, State: running, Epoch: "epoch", Requests: map[string]requestReceipt{}, Expires: time.Now().Add(time.Hour)}
	ready := make(chan struct{})
	close(ready)
	s.mu.Lock()
	s.records[id], s.live[id] = r, &liveTurn{ready: ready, revoke: func() {}}
	s.mu.Unlock()
	s.observe(id, r, Event{Type: "question", StreamEpoch: r.Epoch, Seq: 1, RequestID: "question"})
	if r.Question != "question" {
		t.Fatal("question not pending")
	}
	// The host delivers the terminal frame after dispatch but before acknowledging ABORT.
	h.onAbort = func() {
		s.observe(id, r, Event{Type: "ended", StreamEpoch: r.Epoch, Seq: 2, Outcome: json.RawMessage(`{"kind":"completed"}`)})
	}
	q := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "stop", Action: &p.LocalTurnControl_Abort{Abort: &p.LocalTurnAbort{ExecutionId: execution}}}
	got := s.Control(t.Context(), route, q, true)
	if h.calls != 1 || got.ErrorCode != "" || got.ControlReceiptJson == "" || got.State != logicalEnd || got.Terminal == nil || got.QuestionId != "" {
		t.Fatalf("abort calls=%d receipt=%v", h.calls, got)
	}
}

// A runtime frame waits for the subscriber's committed cursor before trimming;
// releasing the ACK lets the producer continue without holding the journal lock.
func TestRuntimeFrameWaitsForSubscriptionAckBeforeTrim(t *testing.T) {
	ctx := t.Context()
	dir := t.TempDir()
	s, err := NewService(ctx, nil, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id, execution, epoch := nextTestID(), nextTestID(), "stream-epoch"
	r := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution}, State: running, Epoch: epoch, Expires: s.now().Add(journalWindow), Requests: make(map[string]requestReceipt)}
	s.mu.Lock()
	s.records[id] = r
	s.append(id, r, &p.AgentTurnEvent{Body: &p.AgentTurnEvent_RuntimeEventJson{RuntimeEventJson: strings.Repeat("x", bodyBudget-2048)}})
	s.mu.Unlock()
	sub, err := s.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: execution, StreamEpoch: epoch})
	if err != nil {
		t.Fatal(err)
	}
	finished := make(chan struct{})
	go func() {
		s.observe(id, r, Event{Type: "text", StreamEpoch: epoch, Seq: 2, Raw: json.RawMessage(`{"type":"text","text":"` + strings.Repeat("y", 4096) + `"}`)})
		close(finished)
	}()
	// Writes to a different record wake all subscribers, but are not ACK progress.
	otherID := nextTestID()
	other := &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID()}, State: running, Epoch: "other", Expires: s.now().Add(journalWindow), Requests: make(map[string]requestReceipt)}
	s.mu.Lock()
	s.records[otherID] = other
	s.mu.Unlock()
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	ackDelay := time.NewTimer(150 * time.Millisecond)
	defer ackDelay.Stop()
waitingForAck:
	for {
		select {
		case <-finished:
			t.Fatal("unrelated journal notifications trimmed an unacknowledged event before ACK")
		case <-ticker.C:
			s.mu.Lock()
			saved := s.save(otherID, other)
			s.mu.Unlock()
			if !saved {
				t.Fatal("unrelated record save failed")
			}
		case <-ackDelay.C:
			break waitingForAck
		}
	}

	s.mu.Lock()
	floor, last := r.Floor, r.Last
	s.mu.Unlock()
	if floor != 0 || last != 1 {
		t.Fatalf("producer changed journal before ACK: floor=%d last=%d", floor, last)
	}
	if _, err := sub.Next(ctx, 0); err != nil {
		t.Fatal(err)
	}
	if err := sub.Ack(&p.AgentTurnAck{RunId: id, StreamEpoch: epoch, CommittedCursor: 1}, 1); err != nil {
		t.Fatal(err)
	}
	select {
	case <-finished:
	case <-time.After(time.Second):
		t.Fatal("ACK did not release the waiting runtime frame")
	}
	s.mu.Lock()
	floor, last = r.Floor, r.Last
	s.mu.Unlock()
	if floor != 1 || last != 2 {
		t.Fatalf("ACK did not preserve the expected cursor sequence: floor=%d last=%d", floor, last)
	}
	if _, err := sub.Next(ctx, 1); err != nil {
		t.Fatalf("next committed event unavailable: %v", err)
	}

	// Shutdown interrupts backpressure without waiting for the grace period.
	id = nextTestID()
	r = &journalRecord{Authorization: &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: execution}, State: running, Epoch: epoch, Expires: s.now().Add(journalWindow), Requests: make(map[string]requestReceipt)}
	s.mu.Lock()
	s.records[id] = r
	s.append(id, r, &p.AgentTurnEvent{Body: &p.AgentTurnEvent_RuntimeEventJson{RuntimeEventJson: strings.Repeat("x", bodyBudget-2048)}})
	s.mu.Unlock()
	stopped := make(chan struct{})
	go func() {
		s.observe(id, r, Event{Type: "text", StreamEpoch: epoch, Seq: 2, Raw: json.RawMessage(`{"type":"text","text":"` + strings.Repeat("y", 4096) + `"}`)})
		close(stopped)
	}()
	select {
	case <-stopped:
		t.Fatal("runtime frame did not enter backpressure wait")
	case <-time.After(50 * time.Millisecond):
	}
	s.StopAdmission()
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("shutdown did not interrupt backpressure wait")
	}
}

// Cropping an oversized event leaves a visible hole, not an implicit ACK.
func TestJournalTrimKeepsReconciliation(t *testing.T) {
	ctx := t.Context()
	dir := t.TempDir()
	host, err := New(&fakeSupervisor{}, filepath.Join(dir, "node"), filepath.Join(dir, "bridge.mjs"), dir, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	s, err := NewService(ctx, host, dir, "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { s.StopAdmission(); s.Wait() }()
	id := nextTestID()
	route := Route{uuid.New(), uuid.New()}
	auth := &p.LocalLaunchAuthorization{ControlId: nextTestID(), ExecutionId: nextTestID(), DaemonInstanceId: route.Instance, RouteGeneration: route.Generation, IssuedAtMillis: time.Now().UnixMilli()}
	r := &journalRecord{Authorization: auth, State: running, Epoch: "epoch", Expires: s.now().Add(journalWindow), Requests: make(map[string]requestReceipt)}
	s.mu.Lock()
	s.records[id] = r
	s.append(id, r, &p.AgentTurnEvent{Body: &p.AgentTurnEvent_RuntimeEventJson{RuntimeEventJson: strings.Repeat("x", bodyBudget)}})
	s.mu.Unlock()
	s.observe(id, r, Event{Type: "ended", StreamEpoch: r.Epoch})
	attach := &p.LocalTurnControl{RunId: proto.Int64(id), RequestId: "attach", Action: &p.LocalTurnControl_Attach{Attach: &p.LocalTurnAttach{Authorization: auth, StreamEpoch: r.Epoch}}}
	out := s.Control(ctx, route, attach, false)
	if out.History != trimmed || out.AckedCursor != 0 || out.LastCursor != 2 || out.State != logicalEnd || out.Terminal == nil || out.Exit != nil {
		t.Fatalf("trimmed output: %v", out)
	}
	if _, err := s.Subscribe(&p.AgentTurnOpen{RunId: id, ExecutionId: auth.ExecutionId, StreamEpoch: r.Epoch}); !errors.Is(err, ErrJournalGap) {
		t.Fatalf("a consumer must not skip a missing event: %v", err)
	}
}

var testID atomic.Int64

func nextTestID() int64 { return (1 << 53) + testID.Add(1) }
