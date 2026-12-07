package localagent

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	p "github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	unknown    = p.LocalTurnState_LOCAL_TURN_UNKNOWN
	notStarted = p.LocalTurnState_LOCAL_TURN_NOT_STARTED
	accepted   = p.LocalTurnState_LOCAL_TURN_ACCEPTED
	running    = p.LocalTurnState_LOCAL_TURN_RUNNING
	logicalEnd = p.LocalTurnState_LOCAL_TURN_LOGICAL_END
	exited     = p.LocalTurnState_LOCAL_TURN_EXITED
	complete   = p.LocalTurnHistory_LOCAL_HISTORY_COMPLETE
	trimmed    = p.LocalTurnHistory_LOCAL_HISTORY_TRIMMED
	expired    = p.LocalTurnHistory_LOCAL_HISTORY_EXPIRED
	wrongEpoch = p.LocalTurnHistory_LOCAL_HISTORY_EPOCH_MISMATCH
)

// Route is taken from the authenticated control connection, never from a
// free-standing worker lease. Authorization is immutable across retries.
type Route struct{ Instance, Generation string }

type Service struct {
	host     LocalRuntimeHost
	registry *executionipc.Registry
	ipc, dir string
	limit    func() int
	mu       sync.Mutex
	records  map[string]*record
	live     map[string]*liveTurn
	changed  chan struct{}
	failed   error
	closing  bool
	clock    time.Time
	stopped  chan struct{}
	swept    chan struct{}
	work     sync.WaitGroup
}

type liveTurn struct {
	ready  chan struct{}
	revoke func()
}

func NewService(ctx context.Context, host LocalRuntimeHost, dir, ipc string, registry *executionipc.Registry, limit func() int) (*Service, error) {
	if registry == nil || ipc == "" || limit == nil {
		return nil, errors.New("local turn service is not configured")
	}
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		return nil, err
	}
	s := &Service{host: host, registry: registry, ipc: ipc, dir: dir, limit: limit, records: make(map[string]*record), live: make(map[string]*liveTurn), changed: make(chan struct{}), clock: time.Now(), stopped: make(chan struct{}), swept: make(chan struct{})}
	if err := s.load(); err != nil {
		return nil, err
	}
	go func() {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		defer close(s.swept)
		for {
			select {
			case <-ctx.Done():
				return
			case <-s.stopped:
				return
			case <-ticker.C:
				s.mu.Lock()
				if s.failed == nil && !s.closing {
					s.prune(s.now())
				}
				s.mu.Unlock()
			}
		}
	}()
	return s, nil
}

// StopAdmission fences new work before the owner shuts down the supervisor.
func (s *Service) StopAdmission() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closing {
		s.closing = true
		close(s.stopped)
		s.notify()
	}
}

// Wait must be called after shutting down the process supervisor.
func (s *Service) Wait() { <-s.swept; s.work.Wait() }

// Keep a wall-clock epoch anchored to monotonic time. A clock rollback cannot
// make an already-expired authorization fresh again in the same instance.
func (s *Service) now() time.Time { return s.clock.Add(time.Since(s.clock)) }

func canonicalID(id string) bool { return uuid.Canonical(id) }

func (s *Service) Control(ctx context.Context, route Route, q *p.LocalTurnControl, allowLaunch bool) *p.LocalTurnResult {
	out := &p.LocalTurnResult{TurnId: q.GetTurnId(), RequestId: q.GetRequestId()}
	s.mu.Lock()
	if s.closing || ctx.Err() != nil {
		s.mu.Unlock()
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	s.work.Add(1)
	s.mu.Unlock()
	defer s.work.Done()
	if probe := q.GetProbe(); probe != nil {
		return s.probe(ctx, probe, out)
	}
	if !canonicalID(q.TurnId) || q.RequestId == "" || len(q.RequestId) > 256 {
		out.ErrorCode = "INVALID_REQUEST"
		return out
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.prune(s.now())
	if s.failed != nil {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	switch action := q.Action.(type) {
	case *p.LocalTurnControl_Start:
		return s.start(ctx, route, out, action.Start, false, allowLaunch)
	case *p.LocalTurnControl_Compact:
		return s.start(ctx, route, out, action.Compact, true, allowLaunch)
	case *p.LocalTurnControl_Attach:
		a := action.Attach
		r := s.reconcile(route, out, a.GetAuthorization())
		if r != nil {
			switch {
			case a.GetStreamEpoch() != r.Epoch && (a.GetStreamEpoch() != "" || a.GetCommittedCursor() != 0):
				out.History = wrongEpoch
			case a.CommittedCursor < r.Floor:
				out.History = trimmed
			case a.CommittedCursor > r.Last:
				out.ErrorCode = "INVALID_CURSOR"
			default:
				if r.Epoch != "" {
					out.History = complete
				}
			}
		}
		return out
	default:
		return s.interact(ctx, route, q, out)
	}
}

func (s *Service) reconcile(route Route, out *p.LocalTurnResult, auth *p.LocalLaunchAuthorization) *record {
	if !canonicalID(auth.GetExecutionId()) || !canonicalID(auth.GetDaemonInstanceId()) || !canonicalID(auth.GetRouteGeneration()) || auth.GetIssuedAtMillis() <= 0 {
		out.ErrorCode = "INVALID_AUTHORIZATION"
		return nil
	}
	out.ExecutionId = auth.ExecutionId
	if r := s.records[out.TurnId]; r != nil {
		if !proto.Equal(auth, r.Authorization) {
			out.ErrorCode = "IDENTITY_CONFLICT"
			return nil
		}
		s.snapshot(out, r)
		return r
	}
	age := s.now().Sub(time.UnixMilli(auth.IssuedAtMillis))
	switch {
	case age >= journalWindow:
		out.History = expired
	case age >= 0 && age < launchWindow && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation:
		out.State = notStarted
	}
	return nil
}

func (s *Service) snapshot(out *p.LocalTurnResult, r *record) {
	out.ExecutionId = r.Authorization.ExecutionId
	out.State = r.State
	if out.State == running && s.live[out.TurnId] == nil {
		out.State = unknown
	}
	out.History = complete
	if r.Floor > r.Ack {
		out.History = trimmed
	}
	out.StreamEpoch, out.AckedCursor, out.LastCursor = r.Epoch, r.Ack, r.Last
	if s.live[out.TurnId] != nil && r.Terminal == nil {
		out.QuestionId = r.Question
	}
	// These are immutable after assignment, including across ACK/pruning.
	out.Terminal, out.Exit = r.Terminal, r.Exit
}

func digest(pmsg proto.Message) [32]byte {
	raw, _ := proto.MarshalOptions{Deterministic: true}.Marshal(pmsg)
	return sha256.Sum256(raw)
}

func (s *Service) start(ctx context.Context, route Route, out *p.LocalTurnResult, start *p.LocalTurnStart, compact, allowLaunch bool) *p.LocalTurnResult {
	plan, auth := start.GetPlan(), start.GetAuthorization()
	frozen := digest(start)
	if compact {
		frozen = sha256.Sum256(append(frozen[:], 1))
	}
	if r := s.reconcile(route, out, auth); r != nil {
		if r.Digest != frozen {
			out.ErrorCode = "PLAN_CONFLICT"
		}
		return out
	}
	if out.State != notStarted {
		return out
	}
	if s.closing || ctx.Err() != nil || !allowLaunch {
		out.ErrorCode = "ADMISSION_PAUSED"
		return out
	}
	if s.host == nil {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	if plan == nil || !runtimeName(plan.Runtime) || !filepath.IsAbs(plan.Cwd) || proto.Size(plan) > 256<<10 || (compact && (plan.NativeSessionId == "" || plan.Input != "" || plan.InjectedContext != "")) || (!compact && plan.Input == "") || (plan.FreshSessionContext != "" && (compact || plan.NativeSessionId == "")) || (plan.NativeAgent != "" && plan.Runtime != "claude") || (plan.Runtime == "pi" && len(plan.LaunchArgs) != 0) {
		out.ErrorCode = "INVALID_PLAN"
		return out
	}
	active := 0
	for _, r := range s.records {
		if r.Exit == nil || !r.Exit.Confirmed {
			active++
		}
	}
	if active >= s.limit() || len(s.records) >= journalRecords {
		out.ErrorCode = "CAPACITY"
		return out
	}
	ops := make([]executionipc.Operation, len(plan.AllowedOperations))
	for i, op := range plan.AllowedOperations {
		ops[i] = executionipc.Operation(op)
	}
	if compact || plan.NativeAgent != "" {
		capability, err := s.host.Probe(ctx, plan.Runtime)
		if err != nil || !capability.Supported || (compact && !capability.Capabilities.Compact) || (plan.NativeAgent != "" && !capability.Capabilities.NativeAgent) {
			out.ErrorCode = "UNSUPPORTED_CAPABILITY"
			return out
		}
	}
	if ctx.Err() != nil || s.now().Sub(time.UnixMilli(auth.IssuedAtMillis)) >= launchWindow {
		out.ErrorCode = "AUTHORIZATION_EXPIRED"
		return out
	}
	handle, revoke, err := executionipc.IssueForCall(context.Background(), s.registry, executionipc.Identity{ExecutionID: auth.ExecutionId, TurnID: out.TurnId, CWD: plan.GetCwd()}, ops...)
	if err != nil {
		out.ErrorCode = "INVALID_OPERATIONS"
		return out
	}
	r := &record{Authorization: proto.CloneOf(auth), Digest: frozen, Plan: proto.CloneOf(plan), State: accepted, Requests: make(map[string]receipt), Expires: s.now().Add(journalWindow)}
	id := out.TurnId
	if !s.save(id, r) {
		revoke()
		out.State = unknown
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	live := &liveTurn{ready: make(chan struct{}), revoke: revoke}
	s.records[id], s.live[id] = r, live
	s.snapshot(out, r)
	// The operation belongs to this daemon, not the requesting connection.
	s.work.Go(func() { s.launch(id, r, compact, handle, live) })
	return out
}

func (s *Service) launch(id string, r *record, compact bool, handle string, live *liveTurn) {
	revoke := live.revoke
	p := r.Plan
	input := p.Input
	if p.InjectedContext != "" {
		input = p.InjectedContext + "\n\n" + input
	}
	plan := Plan{TurnID: id, Runtime: p.Runtime, Cwd: p.Cwd, Input: input, NativeSessionID: p.NativeSessionId, Model: p.Model, Effort: p.Effort, NativeAgent: p.NativeAgent, LaunchArgs: p.LaunchArgs, IPCAddr: s.ipc, ExecutionHandle: handle}
	if p.FreshSessionContext != "" {
		plan.FreshSessionInput = p.FreshSessionContext + "\n\n" + p.Input
	}
	observe := func(e Event) {
		if terminalEvent(e.Type) {
			revoke()
		}
		s.observe(id, r, e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), startupBudget)
	invoke := s.host.StartTurn
	if compact {
		invoke = s.host.Compact
	}
	turn, err := invoke(ctx, plan, observe)
	cancel()
	close(live.ready)
	if err != nil {
		revoke()
		s.observe(id, r, Event{Type: "error", Code: "admission_failed"})
		// StartTurn errors occur before admission to the host. There is no process
		// exit receipt to fabricate, and the accepted prompt is not replayed.
		s.finish(id, r, nil)
		return
	}
	<-turn.LogicalDone()
	revoke()
	<-turn.ExitDone()
	state := turn.Snapshot()
	s.observe(id, r, *state.Terminal) // Covers launch and supervision errors without a bridge frame.
	s.finish(id, r, state.Scope)
	if h, ok := s.host.(*host); ok {
		h.mu.Lock()
		delete(h.turns, id)
		h.mu.Unlock()
	}
}

func terminalEvent(kind string) bool {
	switch kind {
	case "turn_ended", "compact_ended", "input_handled", "error":
		return true
	}
	return false
}

func (s *Service) observe(id string, r *record, e Event) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if r.Terminal != nil || s.failed != nil {
		return
	}
	if r.Epoch == "" {
		r.Epoch = e.StreamEpoch
	}
	body, err := json.Marshal(e)
	if err != nil {
		s.failed = err
		s.notify()
		return
	}
	event := &p.AgentTurnEvent{}
	if terminalEvent(e.Type) {
		r.State, r.Question, r.Plan = logicalEnd, "", nil
		// Keep the terminal outcome independently of replayable stream bodies.
		fact := Event{Type: e.Type, Code: e.Code, StreamEpoch: e.StreamEpoch, Seq: e.Seq}
		if len(e.Outcome) <= 4096 {
			fact.Outcome = e.Outcome
		}
		summary, _ := json.Marshal(fact)
		r.Terminal = &p.LocalTurnTerminal{EventJson: string(summary)}
		event.Body = &p.AgentTurnEvent_Terminal{Terminal: &p.LocalTurnTerminal{EventJson: string(body)}}
	} else {
		if e.Type == "session" {
			r.State = running
		}
		if e.Type == "question" {
			r.Question = e.RequestID
		}
		event.Body = &p.AgentTurnEvent_RuntimeEventJson{RuntimeEventJson: string(body)}
	}
	s.append(id, r, event)
}

func (s *Service) finish(id string, r *record, scope *ScopeExit) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.live, id)
	r.Question, r.Plan = "", nil
	r.Expires = s.now().Add(journalWindow)
	if scope != nil {
		r.Exit = &p.LocalTurnExit{Confirmed: scope.Confirmed, Signal: scope.Status.Signal}
		if scope.Status.Code != nil {
			r.Exit.Code = proto.Int32(int32(*scope.Status.Code))
		}
		if scope.Confirmed {
			r.State = exited
		}
		s.append(id, r, &p.AgentTurnEvent{Body: &p.AgentTurnEvent_Exit{Exit: r.Exit}})
	} else {
		s.save(id, r)
	}
}

func (s *Service) append(id string, r *record, e *p.AgentTurnEvent) {
	if r.Epoch == "" {
		s.save(id, r)
		return
	}
	r.Last++
	e.TurnId, e.StreamEpoch, e.Cursor = id, r.Epoch, r.Last
	data, err := proto.Marshal(e)
	if err != nil {
		s.failed = err
		s.notify()
		return
	}
	r.Events = append(r.Events, data)
	r.BodyBytes += len(data)
	for r.BodyBytes > bodyBudget {
		r.trim(r.Floor + 1)
	}
	s.save(id, r)
}

func runtimeName(name string) bool {
	switch name {
	case "claude", "codex", "opencode", "pi", "antigravity":
		return true
	}
	return false
}

func (s *Service) probe(ctx context.Context, probe *p.LocalRuntimeProbe, out *p.LocalTurnResult) *p.LocalTurnResult {
	if s.host == nil {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	names := probe.Runtimes
	if len(names) == 0 {
		names = []string{"claude", "codex", "opencode", "pi", "antigravity"}
	}
	seen := make(map[string]bool)
	if len(names) > 5 {
		out.ErrorCode = "INVALID_RUNTIME"
		return out
	}
	for _, name := range names {
		if !runtimeName(name) || seen[name] {
			out.ErrorCode = "INVALID_RUNTIME"
			return out
		}
		seen[name] = true
		v, err := s.host.Probe(ctx, name)
		if err != nil {
			out.ErrorCode = "PROBE_FAILED"
			return out
		}
		out.Capabilities = append(out.Capabilities, &p.LocalRuntimeCapability{Runtime: v.Runtime, Version: v.Version, Installed: v.Installed, Supported: v.Supported, NativeAgent: v.Capabilities.NativeAgent, Answer: v.Capabilities.Answer, Compact: v.Capabilities.Compact, Steer: v.Capabilities.Steer})
	}
	return out
}

func (s *Service) interact(ctx context.Context, route Route, q *p.LocalTurnControl, out *p.LocalTurnResult) *p.LocalTurnResult {
	var execution, pending, question string
	var invoke func(context.Context) (ControlResult, error)
	r := s.records[q.TurnId]
	switch action := q.Action.(type) {
	case *p.LocalTurnControl_Abort:
		execution = action.Abort.GetExecutionId()
		invoke = func(ctx context.Context) (ControlResult, error) { return s.host.Abort(ctx, q.TurnId) }
	case *p.LocalTurnControl_Answer:
		a := action.Answer
		execution, pending, question = a.GetExecutionId(), a.GetAnswerJson(), a.GetQuestionId()
		var answer QuestionAnswer
		if len(pending) > 16<<10 || json.Unmarshal([]byte(pending), &answer) != nil || answer.Kind == "" {
			out.ErrorCode = "INVALID_ANSWER"
			return out
		}
		invoke = func(ctx context.Context) (ControlResult, error) {
			return s.host.Answer(ctx, q.TurnId, a.QuestionId, answer)
		}
	case *p.LocalTurnControl_Steer:
		a := action.Steer
		execution, pending = a.GetExecutionId(), a.GetInput()
		if strings.TrimSpace(pending) == "" || len(pending) > 16<<10 {
			out.ErrorCode = "INVALID_INPUT"
			return out
		}
		invoke = func(ctx context.Context) (ControlResult, error) { return s.host.Steer(ctx, q.TurnId, a.Input) }
	case *p.LocalTurnControl_NativeCommand:
		execution = action.NativeCommand.GetExecutionId()
	default:
		out.ErrorCode = "INVALID_REQUEST"
		return out
	}
	if r == nil || execution != r.Authorization.ExecutionId {
		out.ErrorCode = "UNKNOWN_EXECUTION"
		return out
	}
	s.snapshot(out, r)
	if invoke == nil {
		out.ErrorCode = "UNSUPPORTED_CAPABILITY"
		return out
	}
	hash := digest(q)
	if old, ok := r.Requests[q.RequestId]; ok {
		if old.Digest != hash {
			out.ErrorCode = "REQUEST_CONFLICT"
		} else if old.inFlight {
			// The original transport may be gone while its native command is in flight.
			out.ErrorCode = "DELIVERY_PENDING"
		} else {
			out.ErrorCode, out.ControlReceiptJson = old.Error, old.Result
		}
		return out
	}
	live := s.live[q.TurnId]
	if live == nil || r.Terminal != nil {
		out.ErrorCode = "NOT_ACTIVE"
		return out
	}
	if q.GetSteer() != nil && route.Instance != r.Authorization.DaemonInstanceId {
		// Reconciliation may read an old receipt above; this route cannot deliver new input.
		out.ErrorCode = "UNKNOWN_EXECUTION"
		return out
	}
	if q.GetAnswer() != nil {
		if question == "" || question != r.Question {
			out.ErrorCode = "STALE_QUESTION"
			return out
		}
		for _, old := range r.Requests {
			if old.Question == question {
				out.ErrorCode = "ANSWER_ALREADY_SUBMITTED"
				return out
			}
		}
	}
	requestLimit := requestBudget
	if q.GetAbort() != nil {
		requestLimit++
	} // Reserve a slot for stop.
	if len(r.Requests) >= requestLimit {
		out.ErrorCode = "CAPACITY"
		return out
	}
	// A pending record is never retried, including after a crash or timeout.
	r.Requests[q.RequestId] = receipt{Digest: hash, Pending: pending, Question: question, Error: "DELIVERY_UNKNOWN", inFlight: q.GetSteer() != nil}
	if !s.save(q.TurnId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	if q.GetAbort() != nil {
		live.revoke()
	}
	s.mu.Unlock()
	if q.GetSteer() != nil {
		// Once admitted, disconnecting the RPC must not prevent recording its native result.
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(context.WithoutCancel(ctx), startupBudget)
		defer cancel()
	}
	var result ControlResult
	var err error
	select {
	case <-ctx.Done():
		err = ctx.Err()
	case <-live.ready:
		result, err = invoke(ctx)
	}
	s.mu.Lock()
	update := receipt{Digest: hash, Question: question, Error: "DELIVERY_UNKNOWN"}
	if errors.Is(err, ErrUnsupported) {
		update.Error = "UNSUPPORTED_CAPABILITY"
		update.Question = ""
	} else if q.GetSteer() != nil && errors.Is(err, ErrNotActive) {
		update.Error = "NOT_ACTIVE"
	}
	if err == nil {
		b, _ := json.Marshal(result)
		if len(b) <= 4096 {
			update.Result, update.Error = string(b), ""
		}
		if question != "" && r.Question == question {
			switch result.Kind {
			case "answered", "declined":
				r.Question = ""
			case "rejected", "unsupported":
				update.Question = ""
			}
		}
	}
	r.Requests[q.RequestId] = update
	s.snapshot(out, r)
	if s.records[q.TurnId] != r || !s.save(q.TurnId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	out.ErrorCode, out.ControlReceiptJson = update.Error, update.Result
	return out
}
