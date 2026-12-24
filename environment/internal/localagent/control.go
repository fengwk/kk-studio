package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"strings"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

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
		} else if old.inFlight {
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
			r.Requests[q.RequestId] = requestReceipt{Digest: hash, Error: rejection}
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
	r.Requests[q.RequestId] = requestReceipt{Digest: hash, Question: question, Error: "DELIVERY_UNKNOWN", HeldTempEntries: resolved.keys(), inFlight: true}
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
