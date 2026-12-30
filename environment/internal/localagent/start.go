package localagent

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"log/slog"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

// startAttempt is the state of one START or COMPACT attempt carried through both admission checks.
type startAttempt struct {
	ctx          context.Context
	route        Route
	out          *p.LocalTurnResult
	plan         *p.LocalTurnPlan
	auth         *p.LocalLaunchAuthorization
	frozen       [32]byte
	compact      bool
	allowLaunch  bool
	id           int64
	matchesRoute bool
	launchPlan   Plan
	held         inputs
	releases     []func()
	probeErr     error
	prepareErr   error
}

func (s *Service) startControl(ctx context.Context, route Route, out *p.LocalTurnResult, start *p.LocalTurnStart, compact, allowLaunch bool, gate func(func(bool) *p.LocalTurnResult) *p.LocalTurnResult) *p.LocalTurnResult {
	auth := start.GetAuthorization()
	req := &startAttempt{
		ctx: ctx, route: route, out: out, plan: start.GetPlan(), auth: auth,
		frozen: digest(start), compact: compact, allowLaunch: allowLaunch,
		id: out.GetRunId(), matchesRoute: auth != nil && auth.DaemonInstanceId == route.Instance && auth.RouteGeneration == route.Generation,
	}
	if compact {
		req.frozen = sha256.Sum256(append(req.frozen[:], 1))
	}

	s.mu.Lock()
	if result := s.admitLocked(req, false, false); result != nil {
		s.mu.Unlock()
		return result
	}
	if s.host == nil {
		result := s.rejectStart(req, "UNAVAILABLE")
		s.mu.Unlock()
		return result
	}
	if invalidStartPlan(req.plan, req.compact) {
		result := s.rejectStart(req, "INVALID_PLAN")
		s.mu.Unlock()
		return result
	}
	s.starting[req.id] = true
	s.mu.Unlock()

	if req.compact || req.plan.NativeAgent != "" || req.plan.GetAppendSystemPrompt() != "" {
		capability, err := s.host.Probe(req.ctx, req.plan.Runtime)
		if err != nil || !capability.Supported || (req.compact && !capability.Capabilities.Compact) || (req.plan.NativeAgent != "" && !capability.Capabilities.NativeAgent) {
			req.probeErr = errors.New("unsupported runtime capability")
		}
	}
	if req.probeErr == nil {
		req.launchPlan, req.held, req.prepareErr = s.resolvePlanInputs(req.plan)
	}
	req.releases = req.held.releases()
	defer func() { releaseAll(req.releases) }()

	finalize := func(gateAllows bool) *p.LocalTurnResult {
		return s.finalizeStart(req, gateAllows)
	}
	if gate != nil {
		return gate(finalize)
	}
	return finalize(allowLaunch)
}

// admitLocked runs the checks shared by the initial and final admission points. The initial
// check rejects an offer that already left the launch window before inspecting state, keeps
// the starting flag and route ownership, and does not know the caller gate; the final check
// additionally requires gateAllows. The caller holds s.mu.
func (s *Service) admitLocked(req *startAttempt, final, gateAllows bool) *p.LocalTurnResult {
	out := req.out
	if s.failed != nil {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return out
	}
	if r := s.reconcile(req.route, out, req.auth); r != nil {
		if r.Digest != req.frozen && r.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_SEALED {
			out.ErrorCode = "PLAN_CONFLICT"
		}
		return out
	}
	if !final && out.ErrorCode == "" && req.matchesRoute && req.auth.GetIssuedAtMillis() > 0 {
		age := s.authorizationAge(req.auth)
		if age < -launchClockSkew || (age >= launchWindow && age < journalWindow) {
			return s.rejectStart(req, "AUTHORIZATION_EXPIRED")
		}
	}
	if out.State != notStarted {
		return out
	}
	if !final {
		if s.starting[req.id] {
			out.ErrorCode = "BUSY"
			return out
		}
		if !req.matchesRoute || req.auth.GetIssuedAtMillis() <= 0 {
			out.ErrorCode = "UNKNOWN_EXECUTION"
			return out
		}
	}
	age := s.authorizationAge(req.auth)
	if age < -launchClockSkew || age >= launchWindow {
		return s.rejectStart(req, "AUTHORIZATION_EXPIRED")
	}
	if s.closing || req.ctx.Err() != nil || !req.allowLaunch || final && !gateAllows {
		return s.rejectStart(req, "ADMISSION_PAUSED")
	}
	return nil
}

// rejectStart records the rejection and, on the original route, durable no-start evidence.
// The caller holds s.mu.
func (s *Service) rejectStart(req *startAttempt, code string) *p.LocalTurnResult {
	out := req.out
	out.ErrorCode = code
	if req.matchesRoute && s.records[req.id] == nil {
		out.State = notStarted
		out.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION
		if len(s.records) < maxRecords {
			r := &journalRecord{Authorization: proto.CloneOf(req.auth), Digest: req.frozen, State: notStarted, NoStartEvidence: out.NoStartEvidence, Requests: make(map[string]requestReceipt), Expires: s.admissionNow().Add(journalWindow)}
			if s.save(req.id, r) {
				s.records[req.id] = r
			} else {
				out.ErrorCode = "JOURNAL_UNAVAILABLE"
				out.State = unknown
				out.NoStartEvidence = p.LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED
			}
		}
	}
	return out
}

// invalidStartPlan reports whether the plan asks for something the host cannot faithfully run.
func invalidStartPlan(plan *p.LocalTurnPlan, compact bool) bool {
	switch {
	case plan == nil: // A request without a plan has nothing to launch.
		return true
	case !runtimeName(plan.Runtime): // Only runtimes known to this Daemon are launchable.
		return true
	case !filepath.IsAbs(plan.Cwd): // Native processes require an absolute working directory.
		return true
	case proto.Size(plan) > 256<<10: // The plan stays within its bounded wire budget.
		return true
	case compact && (plan.NativeSessionId == "" || plan.Input != "" || plan.FreshSessionPrefix != ""): // COMPACT resumes an idle session without new input.
		return true
	case !compact && plan.Input == "": // A START needs user input.
		return true
	case plan.NativeAgent != "" && plan.Runtime != "claude": // Native agents are defined only for claude.
		return true
	case launchArgsUnsupported(plan.Runtime, plan.LaunchArgs): // Runtimes without launch arguments reject them.
		return true
	case appendSystemPromptUnsupported(plan.Runtime, plan.GetAppendSystemPrompt()): // Runtimes without prompt extension reject it.
		return true
	}
	return false
}

// finalizeStart rechecks admission under s.mu and either admits the turn into the journal or rejects it.
func (s *Service) finalizeStart(req *startAttempt, gateAllows bool) *p.LocalTurnResult {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.starting, req.id)
	if result := s.admitLocked(req, true, gateAllows); result != nil {
		return result
	}
	if req.probeErr != nil {
		return s.rejectStart(req, "UNSUPPORTED_CAPABILITY")
	}
	if len(s.live) >= s.limit() || len(s.records) >= maxRecords {
		return s.rejectStart(req, "CAPACITY")
	}
	if req.prepareErr != nil {
		return s.rejectStart(req, "HANDOFF_UNAVAILABLE")
	}
	handle, revoke, err := s.registry.Issue(context.Background(), executionipc.Identity{ExecutionID: req.auth.ExecutionId, ControlID: req.auth.ControlId, EnvironmentOwner: req.auth.EnvironmentOwner, CWD: req.plan.GetCwd()})
	if err != nil {
		return s.rejectStart(req, "INVALID_PLAN")
	}
	r := &journalRecord{Authorization: proto.CloneOf(req.auth), Cwd: req.plan.Cwd, Digest: req.frozen, HeldTempEntries: req.held.keys(), State: accepted, Requests: make(map[string]requestReceipt), Expires: s.admissionNow().Add(journalWindow)}
	if !s.save(req.id, r) {
		revoke()
		req.out.State = unknown
		req.out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return req.out
	}
	live := &liveTurn{ready: make(chan struct{}), revoke: revoke}
	s.records[req.id], s.live[req.id] = r, live
	s.installHolds(req.id, "start", req.releases)
	req.releases = nil
	s.snapshot(req.out, r)
	// The operation belongs to this daemon, not the requesting connection.
	id, launchPlan, compact := req.id, req.launchPlan, req.compact
	s.work.Go(func() { s.launch(id, r, launchPlan, compact, handle, live) })
	return req.out
}

func (s *Service) launch(id int64, r *journalRecord, plan Plan, compact bool, handle string, live *liveTurn) {
	revoke := live.revoke
	readyClosed := false
	finished := false
	closeReady := func() {
		if !readyClosed {
			readyClosed = true
			close(live.ready)
		}
	}
	defer func() {
		if recovered := recover(); recovered != nil {
			slog.Error("Local turn launcher panicked", "runId", id, "panic", recovered)
			revoke()
			closeReady()
			if !finished {
				finished = true
				s.observe(id, r, failedEvent(r.Epoch, "runtime_exited", fmt.Sprintf("local turn failed unexpectedly: %v", recovered)))
				s.finish(id, r, &ScopeExit{Confirmed: false, Err: fmt.Errorf("local turn launcher panicked: %v", recovered)})
			}
			if h, ok := s.host.(*host); ok {
				h.mu.Lock()
				delete(h.turns, id)
				h.mu.Unlock()
			}
		}
	}()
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
	closeReady()
	if err != nil {
		revoke()
		s.observe(id, r, failedEvent(r.Epoch, "session_open_failed", "local admission failed"))
		// StartTurn errors occur before a process scope exists; persist that evidence
		// and release the concurrency slot without fabricating a process exit.
		finished = true
		s.finish(id, r, nil)
		return
	}
	<-turn.LogicalDone()
	revoke()
	<-turn.ExitDone()
	state := turn.Snapshot()
	s.observe(id, r, *state.Terminal) // Covers launch and supervision errors without a bridge frame.
	finished = true
	s.finish(id, r, state.Scope)
	if h, ok := s.host.(*host); ok {
		h.mu.Lock()
		delete(h.turns, id)
		h.mu.Unlock()
	}
}
