package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"strings"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

// interactAction is one parsed control request together with its host invocation.
type interactAction struct {
	execution string
	question  string
	input     string
	steer     *p.LocalTurnSteer
	answer    *QuestionAnswer
	invoke    func(context.Context) (ControlResult, error)
}

// interactionState carries the identity and prepared temp holds of one delivery.
type interactionState struct {
	hash     [32]byte
	owner    string
	resolved inputs
	releases []func()
}

// interact runs one control request while s.mu is held and returns with s.mu still held.
// Attachment resolution releases and reacquires the lock inside the prepare step.
func (s *Service) interact(ctx context.Context, route Route, q *p.LocalTurnControl, out *p.LocalTurnResult) *p.LocalTurnResult {
	action, ok := s.parseInteractionAction(q, out)
	if !ok {
		return out
	}
	r, ok := s.resolveInteractionTarget(q, action, out)
	if !ok {
		return out
	}
	if !s.validateInteractionAction(q, action, out) {
		return out
	}
	prepared := &interactionState{hash: interactionDigest(q), owner: "steer:" + q.RequestId}
	live, done := s.replayInteractionReceipt(r, q, prepared.hash, out)
	if done {
		return out
	}
	if !s.interactionDeliverable(route, q, r, action, live, out) {
		return out
	}
	if action.steer != nil && len(action.steer.GetTempEntries()) != 0 {
		if live.preparing == nil {
			live.preparing = make(map[string][32]byte)
		}
		live.preparing[q.RequestId] = prepared.hash
		s.mu.Unlock()
		prepared.resolved, action.input = s.resolveSteerInput(r.Cwd, action.steer, action.input)
		prepared.releases = prepared.resolved.releases()
		defer func() { releaseAll(prepared.releases) }()
		s.mu.Lock()
		if s.settlePreparedInteraction(live, r, q, action, prepared, out) {
			return out
		}
	}
	if !s.persistInteractionIntent(q, r, action, prepared, live, out) {
		return out
	}
	s.mu.Unlock()
	result, err := executeInteraction(ctx, action, live)
	class, code := classifyControlResult(result, err)
	s.mu.Lock()
	s.recordInteractionResultLocked(q, r, action, class, code, result, prepared.owner, out)
	return out
}

// parseInteractionAction extracts the action target and selects the host invocation.
// Content validation runs after the target identity is confirmed.
func (s *Service) parseInteractionAction(q *p.LocalTurnControl, out *p.LocalTurnResult) (*interactAction, bool) {
	action := &interactAction{}
	switch a := q.Action.(type) {
	case *p.LocalTurnControl_Abort:
		action.execution = a.Abort.GetExecutionId()
		action.invoke = func(ctx context.Context) (ControlResult, error) { return s.host.Abort(ctx, q.RunId) }
	case *p.LocalTurnControl_Answer:
		answer := a.Answer
		action.execution, action.question = answer.GetExecutionId(), answer.GetQuestionId()
		action.invoke = func(ctx context.Context) (ControlResult, error) {
			return s.host.Answer(ctx, q.RunId, answer.QuestionId, *action.answer)
		}
	case *p.LocalTurnControl_Steer:
		action.steer = a.Steer
		action.execution, action.input = a.Steer.GetExecutionId(), a.Steer.GetInput()
		action.invoke = func(ctx context.Context) (ControlResult, error) {
			return s.host.Steer(ctx, q.RunId, q.RequestId, action.input)
		}
	case *p.LocalTurnControl_StopJob:
		job := a.StopJob
		action.execution = job.GetExecutionId()
		action.invoke = func(ctx context.Context) (ControlResult, error) { return s.host.StopJob(ctx, q.RunId, job.JobId) }
	case *p.LocalTurnControl_NativeCommand:
		action.execution = a.NativeCommand.GetExecutionId()
	default:
		out.ErrorCode = "INVALID_REQUEST"
		return nil, false
	}
	out.ExecutionId = action.execution
	return action, true
}

// validateInteractionAction rejects malformed action content after its execution identity is known.
func (s *Service) validateInteractionAction(q *p.LocalTurnControl, action *interactAction, out *p.LocalTurnResult) bool {
	switch a := q.Action.(type) {
	case *p.LocalTurnControl_Answer:
		var decoded QuestionAnswer
		if len(a.Answer.GetAnswerJson()) > 16<<10 || json.Unmarshal([]byte(a.Answer.GetAnswerJson()), &decoded) != nil || decoded.Kind == "" {
			out.ErrorCode = "INVALID_ANSWER"
			return false
		}
		action.answer = &decoded
	case *p.LocalTurnControl_Steer:
		if strings.TrimSpace(action.input) == "" || len(action.input) > 16<<10 {
			out.ErrorCode = "INVALID_INPUT"
			return false
		}
	case *p.LocalTurnControl_StopJob:
		if a.StopJob.GetJobId() == "" || len(a.StopJob.GetJobId()) > 256 {
			out.ErrorCode = "INVALID_INPUT"
			return false
		}
	}
	return true
}

// resolveInteractionTarget checks execution ownership and snapshots the record before any delivery.
func (s *Service) resolveInteractionTarget(q *p.LocalTurnControl, action *interactAction, out *p.LocalTurnResult) (*journalRecord, bool) {
	r := s.records[q.RunId]
	if r == nil || action.execution != r.Authorization.ExecutionId {
		out.ErrorCode = "UNKNOWN_EXECUTION"
		return nil, false
	}
	s.snapshot(out, r)
	if action.invoke == nil {
		out.ErrorCode = "UNSUPPORTED_CAPABILITY"
		return nil, false
	}
	return r, true
}

func interactionDigest(q *p.LocalTurnControl) [32]byte {
	request := proto.CloneOf(q)
	request.ReceiptOnly = false
	return digest(request)
}

// replayInteractionReceipt answers a repeated request or reports one already being prepared.
func (s *Service) replayInteractionReceipt(r *journalRecord, q *p.LocalTurnControl, hash [32]byte, out *p.LocalTurnResult) (*liveTurn, bool) {
	if old, ok := r.Requests[q.RequestId]; ok {
		switch {
		case old.Digest != hash:
			out.ErrorCode = "REQUEST_CONFLICT"
		case old.inFlight:
			// The original transport may be gone while its native command is in flight.
			out.ErrorCode = "DELIVERY_PENDING"
		default:
			out.ErrorCode, out.ControlReceiptJson = old.Error, old.Result
		}
		return nil, true
	}
	live := s.live[q.RunId]
	if live != nil {
		if digest, ok := live.preparing[q.RequestId]; ok {
			if digest != hash {
				out.ErrorCode = "REQUEST_CONFLICT"
			} else {
				out.ErrorCode = "DELIVERY_PENDING"
			}
			return live, true
		}
	}
	return live, false
}

// interactionDeliverable checks that the current live turn can accept one new request.
func (s *Service) interactionDeliverable(route Route, q *p.LocalTurnControl, r *journalRecord, action *interactAction, live *liveTurn, out *p.LocalTurnResult) bool {
	if q.GetReceiptOnly() {
		if live == nil || r.Terminal != nil {
			out.ErrorCode = "NOT_ACTIVE"
		} else {
			out.ErrorCode = "DELIVERY_UNKNOWN"
		}
		return false
	}
	if live == nil || r.Terminal != nil {
		out.ErrorCode = "NOT_ACTIVE"
		return false
	}
	if action.steer != nil && route.Instance != r.Authorization.DaemonInstanceId {
		// Reconciliation may read an old receipt above; this route cannot deliver new input.
		out.ErrorCode = "UNKNOWN_EXECUTION"
		return false
	}
	if q.GetAnswer() != nil {
		if action.question == "" || action.question != r.Question {
			out.ErrorCode = "STALE_QUESTION"
			return false
		}
		for _, old := range r.Requests {
			if old.Question == action.question {
				out.ErrorCode = "ANSWER_ALREADY_SUBMITTED"
				return false
			}
		}
	}
	requestLimit := requestBudget
	if q.GetAbort() != nil {
		requestLimit++
	} // Reserve a slot for stop.
	if len(r.Requests)+len(live.preparing) >= requestLimit {
		out.ErrorCode = "CAPACITY"
		return false
	}
	return true
}

func (s *Service) resolveSteerInput(cwd string, steer *p.LocalTurnSteer, input string) (inputs, string) {
	resolved := s.resolveReferences(cwd, steer.GetTempEntries())
	return resolved, appendReferenceBlock(input, "Attachments", steer.GetTempEntries(), resolved)
}

// settlePreparedInteraction revalidates the delivery after attachment resolution reacquired s.mu.
func (s *Service) settlePreparedInteraction(live *liveTurn, r *journalRecord, q *p.LocalTurnControl, action *interactAction, prepared *interactionState, out *p.LocalTurnResult) bool {
	delete(live.preparing, q.RequestId)
	s.snapshot(out, r)
	if s.failed != nil {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return true
	}
	if s.records[q.RunId] != r {
		out.ErrorCode = "NOT_ACTIVE"
		return true
	}
	rejection := ""
	switch {
	case s.live[q.RunId] != live || r.Terminal != nil:
		rejection = "NOT_ACTIVE"
	case len(action.input) > 16<<10:
		rejection = "INVALID_INPUT"
	}
	if rejection == "" {
		return false
	}
	r.Requests[q.RequestId] = requestReceipt{Digest: prepared.hash, Error: rejection}
	if !s.save(q.RunId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return true
	}
	out.ErrorCode = rejection
	return true
}

// persistInteractionIntent records the durable dispatch intent and installs its temp holds.
// A durable dispatch intent records only pins acquired for this input and is never dispatched
// again once committed, including after a crash.
func (s *Service) persistInteractionIntent(q *p.LocalTurnControl, r *journalRecord, action *interactAction, prepared *interactionState, live *liveTurn, out *p.LocalTurnResult) bool {
	r.Requests[q.RequestId] = requestReceipt{Digest: prepared.hash, Question: action.question, Error: "DELIVERY_UNKNOWN", HeldTempEntries: prepared.resolved.keys(), inFlight: true}
	if !s.save(q.RunId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return false
	}
	s.installHolds(q.RunId, prepared.owner, prepared.releases)
	prepared.releases = nil
	if q.GetAbort() != nil {
		live.revoke()
	}
	return true
}

// executeInteraction waits for the live turn to become ready and invokes the native command.
func executeInteraction(ctx context.Context, action *interactAction, live *liveTurn) (ControlResult, error) {
	if action.steer != nil {
		// Once admitted, disconnecting the RPC must not prevent recording its native result.
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(context.WithoutCancel(ctx), startupBudget)
		defer cancel()
	}
	select {
	case <-ctx.Done():
		// This request never reached the host.
		return ControlResult{Kind: "rejected"}, nil
	case <-live.ready:
		return action.invoke(ctx)
	}
}

// recordInteractionResultLocked stores the classified native result in the request receipt.
func (s *Service) recordInteractionResultLocked(q *p.LocalTurnControl, r *journalRecord, action *interactAction, class controlDisposition, code string, result ControlResult, owner string, out *p.LocalTurnResult) {
	s.snapshot(out, r)
	if s.records[q.RunId] != r {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return
	}
	update := r.Requests[q.RequestId] // A concurrent confirmed exit may have cleared its pins.
	update.inFlight, update.Error = false, code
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
		if action.question != "" && r.Question == action.question {
			r.Question = ""
		}
	case controlRejected:
		update.Question = ""
		update.HeldTempEntries = nil
	}
	r.Requests[q.RequestId] = update
	if !s.save(q.RunId, r) {
		out.ErrorCode = "JOURNAL_UNAVAILABLE"
		return
	}
	if class == controlRejected && action.steer != nil {
		s.releaseOwnerLocked(q.RunId, owner)
	}
	s.snapshot(out, r)
	out.ErrorCode, out.ControlReceiptJson = update.Error, update.Result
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
