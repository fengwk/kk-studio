package localagent

import (
	"context"
	"errors"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skills"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestSkillsControlExecutesAgainstCardRoot(t *testing.T) {
	ctx := t.Context()
	service, err := NewService(ctx, nil, filepath.Join(t.TempDir(), "journal"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		service.StopAdmission()
		service.Wait()
	}()

	cardRoot := t.TempDir()
	var gotRoot string
	var gotRequest []byte
	service.BindSkills(cardRoot, func(_ context.Context, root string, request []byte) ([]byte, error) {
		gotRoot, gotRequest = root, append([]byte(nil), request...)
		return []byte(`{"items":[{"name":"review","status":"installed"}]}`), nil
	})

	q := &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-list",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"list"}`}},
	}
	out := service.Control(ctx, Route{}, q, true)
	if out.ErrorCode != "" {
		t.Fatalf("skills control error = %q", out.ErrorCode)
	}
	if out.Skills == nil || out.Skills.GetResultJson() != `{"items":[{"name":"review","status":"installed"}]}` || out.Skills.GetErrorCode() != "" {
		t.Fatalf("skills result = %v", out.Skills)
	}
	if gotRoot != cardRoot || string(gotRequest) != `{"action":"list"}` {
		t.Fatalf("execute args = root %q request %q", gotRoot, gotRequest)
	}
}

func TestSkillsControlPreservesCodedFailuresAndRejectsInvalidResults(t *testing.T) {
	ctx := t.Context()
	service, err := NewService(ctx, nil, filepath.Join(t.TempDir(), "journal"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		service.StopAdmission()
		service.Wait()
	}()
	service.BindSkills(t.TempDir(), func(context.Context, string, []byte) ([]byte, error) {
		return nil, &skills.Error{Code: "SOURCE_CHANGED", Status: 409, Message: "branch moved\nretry preview"}
	})

	q := &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-update",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"update"}`}},
	}
	out := service.Control(ctx, Route{}, q, true)
	if out.ErrorCode != "" || out.Skills == nil {
		t.Fatalf("skills failure result = %v", out)
	}
	if out.Skills.GetErrorCode() != "SOURCE_CHANGED" || out.Skills.GetErrorMessage() != "branch moved retry preview" {
		t.Fatalf("skills failure = %v", out.Skills)
	}

	service.BindSkills(t.TempDir(), func(context.Context, string, []byte) ([]byte, error) {
		return nil, &skills.Error{Code: "INTERNAL", Status: 500, Message: "could not open /home/private/card: permission denied"}
	})
	out = service.Control(ctx, Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-add",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"add"}`}},
	}, true)
	if out.Skills == nil || out.Skills.GetErrorCode() != "INTERNAL" || out.Skills.GetErrorMessage() != "Skills operation failed" {
		t.Fatalf("internal skills failure = %v", out.Skills)
	}

	service.BindSkills(t.TempDir(), func(context.Context, string, []byte) ([]byte, error) {
		return nil, errors.New("disk write failed at /home/private/card")
	})
	out = service.Control(ctx, Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-unexpected",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"add"}`}},
	}, true)
	if out.Skills == nil || out.Skills.GetErrorCode() != "INTERNAL" || out.Skills.GetErrorMessage() != "Skills operation failed" {
		t.Fatalf("unexpected skills failure = %v", out.Skills)
	}

	service.BindSkills(t.TempDir(), func(context.Context, string, []byte) ([]byte, error) {
		return nil, &skills.Error{Code: "SOURCE_TIMEOUT", Status: 504, Message: "the skill operation timed out"}
	})
	out = service.Control(ctx, Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-timeout",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"list"}`}},
	}, true)
	if out.Skills == nil || out.Skills.GetErrorCode() != "SOURCE_TIMEOUT" || out.Skills.GetErrorMessage() != "the skill operation timed out" {
		t.Fatalf("timeout skills failure = %v", out.Skills)
	}

	service.BindSkills(t.TempDir(), func(context.Context, string, []byte) ([]byte, error) {
		return nil, context.DeadlineExceeded
	})
	out = service.Control(ctx, Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-deadline",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"list"}`}},
	}, true)
	if out.Skills == nil || out.Skills.GetErrorCode() != "SKILLS_TIMEOUT" || out.Skills.GetErrorMessage() != "Skills operation timed out" {
		t.Fatalf("deadline skills failure = %v", out.Skills)
	}

	service.BindSkills(t.TempDir(), func(context.Context, string, []byte) ([]byte, error) {
		return []byte(`[]`), nil
	})
	out = service.Control(ctx, Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-invalid",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"list"}`}},
	}, true)
	if out.Skills == nil || out.Skills.GetErrorCode() != "SKILLS_OPERATION_FAILED" || out.Skills.GetErrorMessage() != "Skills operation returned an invalid result" {
		t.Fatalf("invalid skills result = %v", out.Skills)
	}
}

func TestSkillsControlWithoutBindingIsUnavailable(t *testing.T) {
	ctx := t.Context()
	service, err := NewService(ctx, nil, filepath.Join(t.TempDir(), "journal"), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		service.StopAdmission()
		service.Wait()
	}()
	out := service.Control(ctx, Route{}, &p.LocalTurnControl{
		TurnId:    uuid.New(),
		RequestId: "skills-unbound",
		Action:    &p.LocalTurnControl_Skills{Skills: &p.LocalSkillsRequest{RequestJson: `{"action":"list"}`}},
	}, true)
	if out.ErrorCode != "UNAVAILABLE" || out.Skills != nil {
		t.Fatalf("unbound skills result = %v", out)
	}
}
