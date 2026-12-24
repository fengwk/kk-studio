package localagent

import (
	"context"
	"crypto/sha256"
	"errors"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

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
			if len(s.records) < maxRecords {
				r := &journalRecord{Authorization: proto.CloneOf(auth), Digest: frozen, State: notStarted, NoStartEvidence: out.NoStartEvidence, Requests: make(map[string]requestReceipt), Expires: s.admissionNow().Add(journalWindow)}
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
			if r.unconfirmed() {
				active++
			}
		}
		if active >= s.limit() || len(s.records) >= maxRecords {
			return reject("CAPACITY")
		}
		if prepareErr != nil {
			return reject("HANDOFF_UNAVAILABLE")
		}
		ops := make([]executionipc.Operation, len(plan.AllowedOperations))
		for i, op := range plan.AllowedOperations {
			ops[i] = executionipc.Operation(op)
		}
		handle, revoke, err := executionipc.IssueForCall(context.Background(), s.registry, executionipc.Identity{ExecutionID: auth.ExecutionId, TurnID: auth.TurnId, CWD: plan.GetCwd()}, ops...)
		if err != nil {
			return reject("INVALID_OPERATIONS")
		}
		r := &journalRecord{Authorization: proto.CloneOf(auth), Cwd: plan.Cwd, Digest: frozen, HeldTempEntries: held.keys(), State: accepted, Requests: make(map[string]requestReceipt), Expires: s.admissionNow().Add(journalWindow)}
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
		// The operation belongs to this daemon, not the requesting connection.
		s.work.Go(func() { s.launch(id, r, launchPlan, compact, handle, live) })
		return out
	}
	if gate != nil {
		return gate(finalize)
	}
	return finalize(allowLaunch)
}

func (s *Service) launch(id string, r *journalRecord, plan Plan, compact bool, handle string, live *liveTurn) {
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
