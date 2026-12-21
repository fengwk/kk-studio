package localagent

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skills"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// Management and admission must use the same card without a second binding.
func TestSkillsControlExecutesAgainstCardRoot(t *testing.T) {
	s := startTestService(t, nil, 1)
	root := filepath.Dir(s.dir)
	if err := native.EnsurePrivateDirectory(root); err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(root, "skills", "review")
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "SKILL.md"), []byte("---\nname: review\ndescription: Review changes\n---\n"), 0600); err != nil {
		t.Fatal(err)
	}
	query := func(body string) *p.LocalSkillsResult {
		t.Helper()
		out := s.Control(t.Context(), Route{}, &p.LocalTurnControl{
			TurnId: uuid.New(), RequestId: uuid.New(),
			Action: &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: body}},
		}, true)
		if out.ErrorCode != "" || out.Skills == nil {
			t.Fatalf("skills control failed: %v", out)
		}
		return out.Skills
	}
	if result := query(`{"action":"list"}`); result.GetResultJson() != `{"items":[{"name":"review","description":"Review changes","status":"local"}]}` {
		t.Fatalf("unexpected skill inventory: %v", result)
	}
	if result := query(`{"action":"update"}`); result.GetErrorCode() != "INVALID_REQUEST" || result.GetResultJson() != "" {
		t.Fatalf("unexpected invalid request result: %v", result)
	}
}

func TestSkillFailureProtectsInternalDetails(t *testing.T) {
	for _, tc := range []struct {
		err           error
		code, message string
	}{
		{&skills.Error{Code: "SOURCE_CHANGED", Status: 409, Message: "branch moved\nretry preview"}, "SOURCE_CHANGED", "branch moved retry preview"},
		{&skills.Error{Code: "INTERNAL", Status: 500, Message: "private path"}, "INTERNAL", "Skills operation failed"},
		{errors.New("private path"), "INTERNAL", "Skills operation failed"},
		{&skills.Error{Code: "SOURCE_TIMEOUT", Status: 504, Message: "the skill operation timed out"}, "SOURCE_TIMEOUT", "the skill operation timed out"},
		{context.DeadlineExceeded, "SKILLS_TIMEOUT", "Skills operation timed out"},
		{context.Canceled, "SKILLS_UNAVAILABLE", "Skills operation was cancelled"},
	} {
		if code, message := skillFailure(t.Context(), tc.err); code != tc.code || message != tc.message {
			t.Errorf("%s: got %q, %q", tc.code, code, message)
		}
	}
}
