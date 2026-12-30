package localagent

import (
	"context"
	"encoding/json"
	"google.golang.org/protobuf/proto"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

const maxApprovalReason = 4 << 10

// approve delivers one decision while s.mu is held and returns with s.mu still held.
// It keeps no receipt: the bridge never reuses an approval ID, so a repeated decision
// reports a settled approval instead of granting another one.
func (s *Service) approve(ctx context.Context, action *p.LocalTurnApprove, out *p.LocalTurnResult) *p.LocalTurnResult {
	if executionID := action.GetExecutionId(); executionID > 0 {
		out.ExecutionId = proto.Int64(executionID)
	}
	r := s.records[out.GetRunId()]
	if r == nil || action.GetExecutionId() != r.Authorization.ExecutionId {
		out.ErrorCode = "UNKNOWN_EXECUTION"
		return out
	}
	s.snapshot(out, r)
	decision := map[p.LocalTurnApprove_Decision]string{p.LocalTurnApprove_ALLOW: "allow", p.LocalTurnApprove_DENY: "deny"}[action.GetDecision()]
	if decision == "" || action.GetApprovalId() == "" || len(action.GetApprovalId()) > 256 || len(action.GetReason()) > maxApprovalReason {
		out.ErrorCode = "INVALID_INPUT"
		return out
	}
	live := s.live[out.GetRunId()]
	if live == nil || r.Terminal != nil {
		out.ErrorCode = "NOT_ACTIVE"
		return out
	}
	s.mu.Unlock()
	result, err := executeInteraction(ctx, &interactAction{invoke: func(ctx context.Context) (ControlResult, error) {
		return s.host.Approve(ctx, out.GetRunId(), action.GetApprovalId(), decision, action.GetReason())
	}}, live)
	_, code := classifyControlResult(result, err)
	s.mu.Lock()
	s.snapshot(out, r)
	out.ErrorCode = code
	if code == "" {
		receipt, _ := json.Marshal(ControlResult{Kind: result.Kind, Code: result.Code, Reason: truncateUTF8(result.Reason, 1024)})
		out.ControlReceiptJson = string(receipt)
	}
	return out
}
