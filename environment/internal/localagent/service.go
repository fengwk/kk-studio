package localagent

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/localjournal"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skills"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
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

	runtimeProbeTimeout     = 3 * time.Second
	runtimeProbeConcurrency = 4
)

// Route is taken from the authenticated control connection, never from a
// free-standing worker lease. Authorization is immutable across retries.
type Route struct{ Instance, Generation string }

type Service struct {
	journalCheckpoint func(string) error
	host              LocalRuntimeHost
	temp              *temp.Manager
	registry          *executionipc.Registry
	ipc, dir          string
	limit             func() int
	mu                sync.Mutex
	records           map[string]*localjournal.Record
	live              map[string]*liveTurn
	starting          map[string]bool
	tempHolds         map[string]map[string][]func()
	changed           chan struct{}
	failed            error
	closing           bool
	now               func() time.Time
	admissionMillis   int64 // nondecreasing wall-clock projection, guarded by mu
	stopped           chan struct{}
	swept             chan struct{}
	work              sync.WaitGroup
}

const bodyBackpressureGrace = 2 * time.Second

type liveTurn struct {
	ready     chan struct{}
	revoke    func()
	preparing map[string][32]byte // STEER reservations before any dispatch intent is persisted
}

func NewService(ctx context.Context, host LocalRuntimeHost, dir, ipc string, registry *executionipc.Registry, temporaryResources *temp.Manager, limit func() int) (*Service, error) {
	if registry == nil || ipc == "" || limit == nil {
		return nil, errors.New("local turn service is not configured")
	}
	if err := native.EnsurePrivateDirectory(dir); err != nil {
		return nil, err
	}
	s := &Service{host: host, temp: temporaryResources, registry: registry, ipc: ipc, dir: dir, limit: limit, records: make(map[string]*localjournal.Record), live: make(map[string]*liveTurn), starting: make(map[string]bool), tempHolds: make(map[string]map[string][]func()), changed: make(chan struct{}), now: time.Now, stopped: make(chan struct{}), swept: make(chan struct{})}
	if err := s.load(); err != nil {
		return nil, err
	}
	// A run left active by a killed Daemon can never produce another frame. Its logical end is
	// certain; the process exit stays unconfirmed because nothing observed it.
	for id, r := range s.records {
		if r.Terminal == nil && (r.State == accepted || r.State == running) {
			s.observe(id, r, failedEvent(r.Epoch, "runtime_exited", "the Daemon stopped while this run was active"))
		}
	}
	if s.failed != nil {
		return nil, s.failed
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
					s.prune(s.admissionNow())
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

// Pruning and authorization decisions share this nondecreasing wall clock under mu.
// Once this instance proves an offer too old to admit, no START can become fresh.
func (s *Service) admissionNow() time.Time {
	s.admissionMillis = max(s.admissionMillis, s.now().UnixMilli())
	return time.UnixMilli(s.admissionMillis)
}

func (s *Service) authorizationAge(auth *p.LocalLaunchAuthorization) time.Duration {
	return s.admissionNow().Sub(time.UnixMilli(auth.GetIssuedAtMillis()))
}

func canonicalID(id string) bool { return uuid.Canonical(id) }

func (s *Service) Control(ctx context.Context, route Route, q *p.LocalTurnControl, allowLaunch bool) *p.LocalTurnResult {
	return s.ControlWithAdmission(ctx, route, q, allowLaunch, nil)
}

// ControlWithAdmission lets the runtime hold its admission gate across the
// final journal acceptance point. The probe itself always runs outside both locks.
func (s *Service) ControlWithAdmission(ctx context.Context, route Route, q *p.LocalTurnControl, allowLaunch bool, gate func(func(bool) *p.LocalTurnResult) *p.LocalTurnResult) *p.LocalTurnResult {
	out := &p.LocalTurnResult{RunId: q.GetRunId(), RequestId: q.GetRequestId()}
	s.mu.Lock()
	if s.closing || ctx.Err() != nil {
		s.mu.Unlock()
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	s.work.Add(1)
	s.mu.Unlock()
	defer s.work.Done()
	if query := q.GetListModels(); query != nil {
		return s.listModels(ctx, query, out)
	}
	if query := q.GetInventory(); query != nil {
		return s.inventory(ctx, query, out)
	}
	if probe := q.GetProbe(); probe != nil {
		return s.probe(ctx, probe, out)
	}
	if request := q.GetSkills(); request != nil {
		return s.executeSkills(ctx, request, out)
	}
	if !canonicalID(q.RunId) || q.RequestId == "" || len(q.RequestId) > 256 || (q.GetReceiptOnly() && q.GetAnswer() == nil && q.GetSteer() == nil && q.GetStopJob() == nil) {
		out.ErrorCode = "INVALID_REQUEST"
		return out
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.prune(s.admissionNow())
	if s.failed != nil {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	switch action := q.Action.(type) {
	case *p.LocalTurnControl_Start:
		s.mu.Unlock()
		result := s.startControl(ctx, route, out, action.Start, false, allowLaunch, gate)
		s.mu.Lock()
		return result
	case *p.LocalTurnControl_Compact:
		s.mu.Unlock()
		result := s.startControl(ctx, route, out, action.Compact, true, allowLaunch, gate)
		s.mu.Lock()
		return result
	case *p.LocalTurnControl_Attach:
		a := action.Attach
		if a.GetSealIfUnstarted() {
			s.seal(route, out, a.GetAuthorization())
			if out.ErrorCode != "" || out.NoStartEvidence == p.LocalNoStartEvidence_LOCAL_NO_START_SEALED {
				return out
			}
		}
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

func (s *Service) seal(route Route, out *p.LocalTurnResult, auth *p.LocalLaunchAuthorization) *localjournal.Record {
	if !canonicalID(auth.GetExecutionId()) || !canonicalID(auth.GetTurnId()) || !canonicalID(auth.GetDaemonInstanceId()) || !canonicalID(auth.GetRouteGeneration()) || auth.GetIssuedAtMillis() <= 0 {
		out.ErrorCode = "INVALID_AUTHORIZATION"
		return nil
	}
	out.ExecutionId = auth.ExecutionId
	if r := s.records[out.RunId]; r != nil {
		if !proto.Equal(auth, r.Authorization) {
			out.ErrorCode = "IDENTITY_CONFLICT"
			return nil
		}
		s.snapshot(out, r)
		return r
	}
	age := s.authorizationAge(auth)
	if auth.DaemonInstanceId != route.Instance || auth.RouteGeneration != route.Generation || age < -launchClockSkew || age >= journalWindow {
		if age >= journalWindow && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation {
			out.History = expired
		}
		return nil
	}
	if age >= launchWindow {
		// No admission record exists, and even an in-flight START must recheck age
		// at its final admission point under this same lock. No tombstone needed.
		out.State = notStarted
		out.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_SEALED
		return nil
	}
	if len(s.records) >= localjournal.Records {
		out.ErrorCode = "CAPACITY"
		return nil
	}
	r := &localjournal.Record{Authorization: proto.CloneOf(auth), State: notStarted, NoStartEvidence: p.LocalNoStartEvidence_LOCAL_NO_START_SEALED, Requests: make(map[string]localjournal.Receipt), Expires: time.UnixMilli(auth.IssuedAtMillis).Add(journalWindow)}
	if !s.save(out.RunId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return nil
	}
	s.records[out.RunId] = r
	s.snapshot(out, r)
	return r
}

func (s *Service) reconcile(route Route, out *p.LocalTurnResult, auth *p.LocalLaunchAuthorization) *localjournal.Record {
	if !canonicalID(auth.GetExecutionId()) || !canonicalID(auth.GetTurnId()) || !canonicalID(auth.GetDaemonInstanceId()) || !canonicalID(auth.GetRouteGeneration()) || auth.GetIssuedAtMillis() <= 0 {
		out.ErrorCode = "INVALID_AUTHORIZATION"
		return nil
	}
	out.ExecutionId = auth.ExecutionId
	if r := s.records[out.RunId]; r != nil {
		if !proto.Equal(auth, r.Authorization) {
			out.ErrorCode = "IDENTITY_CONFLICT"
			return nil
		}
		s.snapshot(out, r)
		return r
	}
	age := s.authorizationAge(auth)
	switch {
	case age >= journalWindow:
		out.History = expired
	case age >= -launchClockSkew && age < launchWindow && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation:
		out.State = notStarted
	}
	return nil
}

func (s *Service) snapshot(out *p.LocalTurnResult, r *localjournal.Record) {
	out.ExecutionId = r.Authorization.ExecutionId
	out.State = r.State
	out.History = complete
	if r.Floor > r.Ack {
		out.History = trimmed
	}
	out.StreamEpoch, out.AckedCursor, out.LastCursor = r.Epoch, r.Ack, r.Last
	if s.live[out.RunId] != nil && r.Terminal == nil {
		out.QuestionId = r.Question
	}
	// These are immutable after assignment, including across ACK/pruning.
	out.Terminal, out.Exit = r.Terminal, r.Exit
	out.NoStartEvidence = r.NoStartEvidence
}

func digest(pmsg proto.Message) [32]byte {
	raw, _ := proto.MarshalOptions{Deterministic: true}.Marshal(pmsg)
	return sha256.Sum256(raw)
}

func (s *Service) startControl(ctx context.Context, route Route, out *p.LocalTurnResult, start *p.LocalTurnStart, compact, allowLaunch bool, gate func(func(bool) *p.LocalTurnResult) *p.LocalTurnResult) *p.LocalTurnResult {
	plan, auth := start.GetPlan(), start.GetAuthorization()
	frozen := digest(start)
	if compact {
		frozen = sha256.Sum256(append(frozen[:], 1))
	}
	id := out.RunId
	matchesRoute := auth != nil && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation
	reject := func(code string) *p.LocalTurnResult {
		out.ErrorCode = code
		if matchesRoute && s.records[id] == nil {
			out.State = notStarted
			out.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION
			if len(s.records) < localjournal.Records {
				r := &localjournal.Record{Authorization: proto.CloneOf(auth), Digest: frozen, State: notStarted, NoStartEvidence: out.NoStartEvidence, Requests: make(map[string]localjournal.Receipt), Expires: s.admissionNow().Add(journalWindow)}
				if s.save(id, r) {
					s.records[id] = r
				} else {
					out.ErrorCode = "JOURNAL_UNAVAILABLE"
					out.State = unknown
					out.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED
				}
			}
		}
		return out
	}

	s.mu.Lock()
	if s.failed != nil {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		s.mu.Unlock()
		return out
	}
	if r := s.reconcile(route, out, auth); r != nil {
		if r.Digest != frozen && r.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_SEALED {
			out.ErrorCode = "PLAN_CONFLICT"
		}
		s.mu.Unlock()
		return out
	}
	if out.ErrorCode == "" && matchesRoute && auth.GetIssuedAtMillis() > 0 {
		age := s.authorizationAge(auth)
		if age < -launchClockSkew || (age >= launchWindow && age < journalWindow) {
			result := reject("AUTHORIZATION_EXPIRED")
			s.mu.Unlock()
			return result
		}
	}
	if out.State != notStarted {
		s.mu.Unlock()
		return out
	}
	if s.starting[id] {
		out.ErrorCode = "BUSY"
		s.mu.Unlock()
		return out
	}
	if !matchesRoute || auth.GetIssuedAtMillis() <= 0 {
		out.ErrorCode = "UNKNOWN_EXECUTION"
		s.mu.Unlock()
		return out
	}
	age := s.authorizationAge(auth)
	if age < -launchClockSkew || age >= launchWindow {
		result := reject("AUTHORIZATION_EXPIRED")
		s.mu.Unlock()
		return result
	}
	if s.closing || ctx.Err() != nil || !allowLaunch {
		result := reject("ADMISSION_PAUSED")
		s.mu.Unlock()
		return result
	}
	if s.host == nil {
		result := reject("UNAVAILABLE")
		s.mu.Unlock()
		return result
	}
	if plan == nil || !runtimeName(plan.Runtime) || !filepath.IsAbs(plan.Cwd) || proto.Size(plan) > 256<<10 || (compact && (plan.NativeSessionId == "" || plan.Input != "" || plan.FreshSessionPrefix != "")) || (!compact && plan.Input == "") || (plan.FreshSessionPrefix != "" && compact) || (plan.NativeAgent != "" && plan.Runtime != "claude") || launchArgsUnsupported(plan.Runtime, plan.LaunchArgs) || appendSystemPromptUnsupported(plan.Runtime, plan.GetAppendSystemPrompt()) {
		result := reject("INVALID_PLAN")
		s.mu.Unlock()
		return result
	}
	s.starting[id] = true
	s.mu.Unlock()

	var probeErr error
	if compact || plan.NativeAgent != "" || plan.GetAppendSystemPrompt() != "" {
		capability, err := s.host.Probe(ctx, plan.Runtime)
		if err != nil || !capability.Supported || (compact && !capability.Capabilities.Compact) || (plan.NativeAgent != "" && !capability.Capabilities.NativeAgent) {
			probeErr = errors.New("unsupported runtime capability")
		}
	}

	var launchPlan Plan
	var held inputs
	var prepareErr error
	if probeErr == nil {
		launchPlan, held, prepareErr = s.resolvePlanInputs(plan)
	}
	releases := held.releases()
	defer func() { releaseAll(releases) }()

	// The final journal admission is the only point that must exclude a card
	// skill mutation. Capability probes and the runtime launch stay outside.
	admissionLock, admissionErr := skills.AcquireCardLock(ctx, filepath.Dir(s.dir), s.stopped)
	if admissionLock != nil {
		defer func() { _ = admissionLock.Close() }()
	}

	finalize := func(gateAllows bool) *p.LocalTurnResult {
		s.mu.Lock()
		defer s.mu.Unlock()
		delete(s.starting, id)
		if s.failed != nil {
			out.ErrorCode = "JOURNAL_UNAVAILABLE"
			return out
		}
		if r := s.reconcile(route, out, auth); r != nil {
			if r.Digest != frozen && r.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_SEALED {
				out.ErrorCode = "PLAN_CONFLICT"
			}
			return out
		}
		if out.State != notStarted {
			return out
		}
		age = s.authorizationAge(auth)
		if age < -launchClockSkew || age >= launchWindow {
			return reject("AUTHORIZATION_EXPIRED")
		}
		if s.closing || ctx.Err() != nil || !allowLaunch || !gateAllows {
			return reject("ADMISSION_PAUSED")
		}
		if probeErr != nil {
			return reject("UNSUPPORTED_CAPABILITY")
		}
		active := 0
		for _, r := range s.records {
			if r.Unconfirmed() {
				active++
			}
		}
		if active >= s.limit() || len(s.records) >= localjournal.Records {
			return reject("CAPACITY")
		}
		if prepareErr != nil {
			return reject("HANDOFF_UNAVAILABLE")
		}
		if admissionLock == nil {
			if errors.Is(admissionErr, native.ErrDirectoryLockTimeout) {
				out.ErrorCode = "BUSY"
			} else {
				out.ErrorCode = "UNAVAILABLE"
			}
			return out
		}
		ops := make([]executionipc.Operation, len(plan.AllowedOperations))
		for i, op := range plan.AllowedOperations {
			ops[i] = executionipc.Operation(op)
		}
		handle, revoke, err := executionipc.IssueForCall(context.Background(), s.registry, executionipc.Identity{ExecutionID: auth.ExecutionId, TurnID: auth.TurnId, CWD: plan.GetCwd()}, ops...)
		if err != nil {
			return reject("INVALID_OPERATIONS")
		}
		r := &localjournal.Record{Authorization: proto.CloneOf(auth), Cwd: plan.Cwd, Digest: frozen, HeldTempEntries: held.keys(), State: accepted, Requests: make(map[string]localjournal.Receipt), Expires: s.admissionNow().Add(journalWindow)}
		if !s.save(id, r) {
			revoke()
			out.State = unknown
			out.ErrorCode = "JOURNAL_UNAVAILABLE"
			return out
		}
		live := &liveTurn{ready: make(chan struct{}), revoke: revoke}
		s.records[id], s.live[id] = r, live
		s.installHolds(id, "start", releases)
		releases = nil
		s.snapshot(out, r)
		_ = admissionLock.Close()
		// The operation belongs to this daemon, not the requesting connection.
		s.work.Go(func() { s.launch(id, r, launchPlan, compact, handle, live) })
		return out
	}
	if gate != nil {
		return gate(finalize)
	}
	return finalize(allowLaunch)
}

func (s *Service) launch(id string, r *localjournal.Record, plan Plan, compact bool, handle string, live *liveTurn) {
	revoke := live.revoke
	plan.RunID, plan.IPCAddr, plan.ExecutionHandle = id, s.ipc, handle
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
		s.observe(id, r, failedEvent(r.Epoch, "session_open_failed", "local admission failed"))
		// StartTurn errors occur before a process scope exists; persist that evidence
		// and release the concurrency slot without fabricating a process exit.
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
	case "ended":
		return true
	}
	return false
}

func (s *Service) observe(id string, r *localjournal.Record, e Event) {
	body, err := json.Marshal(e)
	if err != nil {
		s.mu.Lock()
		s.failed = err
		s.notify()
		s.mu.Unlock()
		return
	}
	isTerminal := terminalEvent(e.Type)
	var deadline time.Time
	var waitingAck uint64
	for {
		s.mu.Lock()
		if r.Terminal != nil || s.failed != nil {
			s.mu.Unlock()
			return
		}
		if r.Epoch == "" {
			r.Epoch = e.StreamEpoch
		}
		event := &p.AgentTurnEvent{}
		if isTerminal {
			if e.Raw == nil {
				// The Daemon reports this end itself; make it the next frame of the stream.
				if r.Epoch == "" {
					r.Epoch = rand.Text()
				}
				e.StreamEpoch, e.Seq = r.Epoch, r.Last+1
				body = []byte(terminalFact(e).EventJson)
			}
			r.State, r.Question = logicalEnd, ""
			// Keep the terminal outcome independently of replayable stream bodies.
			r.Terminal = terminalFact(e)
			event.Body = &p.AgentTurnEvent_Terminal{Terminal: &p.LocalTurnTerminal{EventJson: string(body)}}
		} else {
			event.Body = &p.AgentTurnEvent_RuntimeEventJson{RuntimeEventJson: string(body)}
		}
		preview := proto.CloneOf(event)
		preview.RunId, preview.StreamEpoch, preview.Cursor = id, r.Epoch, r.Last+1
		data, marshalErr := proto.Marshal(preview)
		if marshalErr != nil {
			s.failed = marshalErr
			s.notify()
			s.mu.Unlock()
			return
		}
		if !isTerminal {
			floor := r.Floor
			bytes := r.BodyBytes + len(data)
			for bytes > bodyBudget && floor < r.Last {
				bytes -= len(r.Events[floor-r.Floor])
				floor++
			}
			if bytes > bodyBudget {
				floor = r.Last + 1
			}
			if floor > r.Ack && (!r.BackpressureUsed || r.BackpressureAck != r.Ack) && !s.closing {
				// Only ACK progress starts a new stall; unrelated notifications
				// must neither spend nor restart its grace period.
				now := time.Now()
				if deadline.IsZero() || waitingAck != r.Ack {
					deadline = now.Add(bodyBackpressureGrace)
					waitingAck = r.Ack
				}
				if now.Before(deadline) {
					changed := s.changed
					remaining := time.Until(deadline)
					s.mu.Unlock()
					timer := time.NewTimer(remaining)
					select {
					case <-changed:
					case <-s.stopped:
					case <-timer.C:
					}
					if !timer.Stop() {
						select {
						case <-timer.C:
						default:
						}
					}
					continue
				}
				r.BackpressureUsed, r.BackpressureAck = true, r.Ack
			}

			if e.Type == "session" {
				r.State = running
			}
			if e.Type == "question" {
				r.Question = e.RequestID
			}
		}
		s.append(id, r, event)
		s.mu.Unlock()
		return
	}
}

func (s *Service) finish(id string, r *localjournal.Record, scope *ScopeExit) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.live, id)
	r.Question = ""
	r.Expires = s.admissionNow().Add(journalWindow)
	if scope != nil {
		r.Exit = &p.LocalTurnExit{Confirmed: scope.Confirmed, Signal: scope.Status.Signal}
		if scope.Status.Code != nil {
			r.Exit.Code = proto.Int32(int32(*scope.Status.Code))
		}
		if scope.Confirmed {
			r.State = exited
			r.ClearHolds()
		}
		if s.append(id, r, &p.AgentTurnEvent{Body: &p.AgentTurnEvent_Exit{Exit: r.Exit}}) && scope.Confirmed {
			s.releaseHoldsLocked(id)
		}
		return
	}
	// The host definitively failed before creating a scope.
	r.State = notStarted
	r.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE
	r.ClearHolds()
	if s.save(id, r) {
		s.releaseHoldsLocked(id)
	}
}

func (s *Service) append(id string, r *localjournal.Record, e *p.AgentTurnEvent) bool {
	if r.Epoch == "" {
		return s.save(id, r)
	}
	r.Last++
	e.RunId, e.StreamEpoch, e.Cursor = id, r.Epoch, r.Last
	data, err := proto.Marshal(e)
	if err != nil {
		s.failed = err
		s.notify()
		return false
	}
	r.Events = append(r.Events, data)
	r.BodyBytes += len(data)
	for r.BodyBytes > bodyBudget {
		r.Trim(r.Floor + 1)
	}
	return s.save(id, r)
}

func runtimeName(name string) bool {
	return slices.Contains(runtimeIDs, name)
}

func launchArgsUnsupported(runtime string, args []string) bool {
	return len(args) > 0 && slices.Contains(noLaunchArgsRuntimes, runtime)
}

func appendSystemPromptUnsupported(runtime, prompt string) bool {
	return prompt != "" && slices.Contains(noSkillRuntimes, runtime)
}

func runtimeCapability(name string, value ProbeResult) *p.LocalRuntimeCapability {
	runtime := value.Runtime
	if runtime == "" {
		runtime = name
	}
	return &p.LocalRuntimeCapability{PermissionMode: value.Capabilities.PermissionMode, Runtime: runtime, Version: value.Version, Installed: value.Installed, Supported: value.Supported, NativeAgent: value.Capabilities.NativeAgent, Answer: value.Capabilities.Answer, Compact: value.Capabilities.Compact, Steer: value.Capabilities.Steer}
}

func (s *Service) listModels(ctx context.Context, query *p.LocalModelQuery, out *p.LocalTurnResult) *p.LocalTurnResult {
	if s.host == nil {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	models, err := s.host.ListModels(ctx, query.GetRuntime(), query.GetCwd())
	if err != nil {
		out.ErrorCode = "MODEL_LIST_FAILED"
		return out
	}
	out.Models = models
	return out
}

func (s *Service) probe(ctx context.Context, probe *p.LocalRuntimeProbe, out *p.LocalTurnResult) *p.LocalTurnResult {
	if s.host == nil {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	names := probe.Runtimes
	if len(names) == 0 {
		names = runtimeIDs
	}
	if len(names) > len(runtimeIDs) {
		out.ErrorCode = "INVALID_RUNTIME"
		return out
	}
	seen := make(map[string]bool, len(names))
	for _, name := range names {
		if !runtimeName(name) || seen[name] {
			out.ErrorCode = "INVALID_RUNTIME"
			return out
		}
		seen[name] = true
	}
	if len(names) == 1 {
		singleCtx, cancel := context.WithTimeout(ctx, runtimeProbeTimeout)
		defer cancel()
		value, err := s.host.Probe(singleCtx, names[0])
		if err != nil {
			out.ErrorCode = "PROBE_FAILED"
			return out
		}
		out.Capabilities = append(out.Capabilities, runtimeCapability(names[0], value))
		return out
	}
	capabilities := make([]*p.LocalRuntimeCapability, len(names))
	jobs := make(chan int)
	var workers sync.WaitGroup
	for range min(runtimeProbeConcurrency, len(names)) {
		workers.Add(1)
		go func() {
			defer workers.Done()
			for index := range jobs {
				probeCtx, cancel := context.WithTimeout(ctx, runtimeProbeTimeout)
				value, err := s.host.Probe(probeCtx, names[index])
				cancel()
				if err != nil {
					// One broken runtime must not discard the other probe results.
					capabilities[index] = &p.LocalRuntimeCapability{Runtime: names[index]}
					continue
				}
				capabilities[index] = runtimeCapability(names[index], value)
			}
		}()
	}
	for index := range names {
		jobs <- index
	}
	close(jobs)
	workers.Wait()
	out.Capabilities = append(out.Capabilities, capabilities...)
	return out
}

func (s *Service) interact(ctx context.Context, route Route, q *p.LocalTurnControl, out *p.LocalTurnResult) *p.LocalTurnResult {
	var execution, question, steerInput string
	steer := q.GetSteer()
	var invoke func(context.Context) (ControlResult, error)
	r := s.records[q.RunId]
	switch action := q.Action.(type) {
	case *p.LocalTurnControl_Abort:
		execution = action.Abort.GetExecutionId()
		invoke = func(ctx context.Context) (ControlResult, error) { return s.host.Abort(ctx, q.RunId) }
	case *p.LocalTurnControl_Answer:
		a := action.Answer
		execution, question = a.GetExecutionId(), a.GetQuestionId()
		var answer QuestionAnswer
		if len(a.GetAnswerJson()) > 16<<10 || json.Unmarshal([]byte(a.GetAnswerJson()), &answer) != nil || answer.Kind == "" {
			out.ErrorCode = "INVALID_ANSWER"
			return out
		}
		invoke = func(ctx context.Context) (ControlResult, error) {
			return s.host.Answer(ctx, q.RunId, a.QuestionId, answer)
		}
	case *p.LocalTurnControl_Steer:
		a := action.Steer
		execution, steerInput = a.GetExecutionId(), a.GetInput()
		if strings.TrimSpace(steerInput) == "" || len(steerInput) > 16<<10 {
			out.ErrorCode = "INVALID_INPUT"
			return out
		}
		invoke = func(ctx context.Context) (ControlResult, error) {
			return s.host.Steer(ctx, q.RunId, q.RequestId, steerInput)
		}
	case *p.LocalTurnControl_StopJob:
		a := action.StopJob
		execution = a.GetExecutionId()
		if a.GetJobId() == "" || len(a.GetJobId()) > 256 {
			out.ErrorCode = "INVALID_INPUT"
			return out
		}
		invoke = func(ctx context.Context) (ControlResult, error) { return s.host.StopJob(ctx, q.RunId, a.JobId) }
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
	requestForDigest := proto.CloneOf(q)
	requestForDigest.ReceiptOnly = false
	hash := digest(requestForDigest)
	if old, ok := r.Requests[q.RequestId]; ok {
		if old.Digest != hash {
			out.ErrorCode = "REQUEST_CONFLICT"
		} else if old.InFlight {
			// The original transport may be gone while its native command is in flight.
			out.ErrorCode = "DELIVERY_PENDING"
		} else {
			out.ErrorCode, out.ControlReceiptJson = old.Error, old.Result
		}
		return out
	}
	live := s.live[q.RunId]
	if live != nil {
		if digest, ok := live.preparing[q.RequestId]; ok {
			out.ErrorCode = "DELIVERY_PENDING"
			if digest != hash {
				out.ErrorCode = "REQUEST_CONFLICT"
			}
			return out
		}
	}
	if q.GetReceiptOnly() {
		if live == nil || r.Terminal != nil {
			out.ErrorCode = "NOT_ACTIVE"
		} else {
			out.ErrorCode = "DELIVERY_UNKNOWN"
		}
		return out
	}
	if live == nil || r.Terminal != nil {
		out.ErrorCode = "NOT_ACTIVE"
		return out
	}
	if steer != nil && route.Instance != r.Authorization.DaemonInstanceId {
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
	if len(r.Requests)+len(live.preparing) >= requestLimit {
		out.ErrorCode = "CAPACITY"
		return out
	}
	var resolved inputs
	var releases []func()
	owner := "steer:" + q.RequestId
	if steer != nil && len(steer.GetTempEntries()) != 0 {
		if live.preparing == nil {
			live.preparing = make(map[string][32]byte)
		}
		live.preparing[q.RequestId] = hash
		cwd := r.Cwd
		s.mu.Unlock()
		resolved = s.resolveReferences(cwd, steer.GetTempEntries())
		steerInput = appendReferenceBlock(steerInput, "Attachments", steer.GetTempEntries(), resolved)
		releases = resolved.releases()
		defer func() { releaseAll(releases) }()
		s.mu.Lock()
		delete(live.preparing, q.RequestId)
		s.snapshot(out, r)
		if s.failed != nil {
			out.ErrorCode = "JOURNAL_UNAVAILABLE"
			return out
		}
		if s.records[q.RunId] != r {
			out.ErrorCode = "NOT_ACTIVE"
			return out
		}
		var rejection string
		switch {
		case s.live[q.RunId] != live || r.Terminal != nil:
			rejection = "NOT_ACTIVE"
		case len(steerInput) > 16<<10:
			rejection = "INVALID_INPUT"
		}
		if rejection != "" {
			r.Requests[q.RequestId] = localjournal.Receipt{Digest: hash, Error: rejection}
			if !s.save(q.RunId, r) {
				out.ErrorCode = "JOURNAL_UNAVAILABLE"
				return out
			}
			out.ErrorCode = rejection
			return out
		}
	}
	// A durable dispatch intent records only pins acquired for this input.
	// Once committed it is never dispatched again, including after a crash.
	r.Requests[q.RequestId] = localjournal.Receipt{Digest: hash, Question: question, Error: "DELIVERY_UNKNOWN", HeldTempEntries: resolved.keys(), InFlight: true}
	if !s.save(q.RunId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	s.installHolds(q.RunId, owner, releases)
	releases = nil
	if q.GetAbort() != nil {
		live.revoke()
	}
	s.mu.Unlock()
	if steer != nil {
		// Once admitted, disconnecting the RPC must not prevent recording its native result.
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(context.WithoutCancel(ctx), startupBudget)
		defer cancel()
	}
	var result ControlResult
	var err error
	select {
	case <-ctx.Done():
		// This request never reached the host.
		result = ControlResult{Kind: "rejected"}
	case <-live.ready:
		result, err = invoke(ctx)
	}
	class, code := classifyControlResult(result, err)
	s.mu.Lock()
	s.snapshot(out, r)
	if s.records[q.RunId] != r {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	update := r.Requests[q.RequestId] // A concurrent confirmed exit may have cleared its pins.
	update.InFlight, update.Error = false, code
	if code == "" {
		// The kind is still authoritative when detail exceeds the receipt budget.
		b, _ := json.Marshal(result)
		if len(b) > 4096 {
			b, _ = json.Marshal(ControlResult{Kind: result.Kind})
		}
		update.Result = string(b)
	}
	switch class {
	case controlAccepted:
		if question != "" && r.Question == question {
			r.Question = ""
		}
	case controlRejected:
		update.Question = ""
		update.HeldTempEntries = nil
	}
	r.Requests[q.RequestId] = update
	if !s.save(q.RunId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	if class == controlRejected && steer != nil {
		s.releaseOwnerLocked(q.RunId, owner)
	}
	s.snapshot(out, r)
	out.ErrorCode, out.ControlReceiptJson = update.Error, update.Result
	return out
}

type controlDisposition uint8

const (
	controlUnknown controlDisposition = iota
	controlAccepted
	controlRejected
)

func classifyControlResult(result ControlResult, err error) (controlDisposition, string) {
	switch {
	case errors.Is(err, ErrNotActive):
		return controlRejected, "NOT_ACTIVE"
	case errors.Is(err, ErrUnsupported):
		return controlRejected, "UNSUPPORTED_CAPABILITY"
	case err == nil:
		switch result.Kind {
		case "accepted", "answered", "declined":
			return controlAccepted, ""
		case "rejected", "unsupported":
			return controlRejected, ""
		}
	}
	return controlUnknown, "DELIVERY_UNKNOWN"
}

func terminalFact(e Event) *p.LocalTurnTerminal {
	var outcome struct {
		Kind    string `json:"kind"`
		Code    string `json:"code,omitempty"`
		Message string `json:"message,omitempty"`
	}
	var fields struct {
		Outcome json.RawMessage `json:"outcome"`
	}
	body, _ := json.Marshal(e)
	_ = json.Unmarshal(body, &fields)
	_ = json.Unmarshal(fields.Outcome, &outcome)
	if len(outcome.Kind) > 64 {
		outcome.Kind = outcome.Kind[:64]
		for !utf8.ValidString(outcome.Kind) {
			outcome.Kind = outcome.Kind[:len(outcome.Kind)-1]
		}
	}
	if len(outcome.Message) > 4096 {
		outcome.Message = outcome.Message[:4096]
		for !utf8.ValidString(outcome.Message) {
			outcome.Message = outcome.Message[:len(outcome.Message)-1]
		}
	}
	if len(outcome.Code) > 256 {
		outcome.Code = outcome.Code[:256]
		for !utf8.ValidString(outcome.Code) {
			outcome.Code = outcome.Code[:len(outcome.Code)-1]
		}
	}
	fact, _ := json.Marshal(struct {
		Type        string `json:"type"`
		StreamEpoch string `json:"streamEpoch"`
		Seq         uint64 `json:"seq,omitempty"`
		Outcome     any    `json:"outcome"`
	}{"ended", e.StreamEpoch, e.Seq, outcome})
	return &p.LocalTurnTerminal{EventJson: string(fact)}
}
