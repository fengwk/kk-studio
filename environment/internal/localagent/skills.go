package localagent

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"unicode"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skills"
)

const maxSkillsResultBytes = 2 << 20

// SkillsExecutor runs one JSON skills management request against the card root.
type SkillsExecutor func(ctx context.Context, cardRoot string, request []byte) ([]byte, error)

type skillsBinding struct {
	cardRoot string
	execute  SkillsExecutor
}

// BindSkills installs the card-scoped skills management implementation.
func (s *Service) BindSkills(cardRoot string, execute SkillsExecutor) {
	s.mu.Lock()
	s.skills = skillsBinding{cardRoot: cardRoot, execute: execute}
	s.mu.Unlock()
}

func (s *Service) executeSkills(ctx context.Context, request *p.LocalSkillsRequest, out *p.LocalTurnResult) *p.LocalTurnResult {
	s.mu.Lock()
	binding := s.skills
	s.mu.Unlock()
	if binding.execute == nil || binding.cardRoot == "" {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	result, err := binding.execute(ctx, binding.cardRoot, []byte(request.GetRequestJson()))
	if err != nil {
		code, message := skillFailure(ctx, err)
		out.Skills = &p.LocalSkillsResult{ErrorCode: code, ErrorMessage: message}
		return out
	}
	trimmed := bytes.TrimSpace(result)
	if len(trimmed) == 0 || trimmed[0] != '{' || !json.Valid(trimmed) {
		out.Skills = &p.LocalSkillsResult{ErrorCode: "SKILLS_OPERATION_FAILED", ErrorMessage: "Skills operation returned an invalid result"}
		return out
	}
	if len(trimmed) > maxSkillsResultBytes {
		out.Skills = &p.LocalSkillsResult{ErrorCode: "SKILLS_OPERATION_FAILED", ErrorMessage: "Skills operation result exceeds the size limit"}
		return out
	}
	out.Skills = &p.LocalSkillsResult{ResultJson: string(trimmed)}
	return out
}

var skillErrorCodePattern = regexp.MustCompile(`^[A-Z][A-Z0-9_]{0,63}$`)

func skillFailure(ctx context.Context, err error) (string, string) {
	var domain *skills.Error
	if errors.As(err, &domain) {
		code := normalizeSkillCode(skills.Code(err))
		if domain.Status == 500 || domain.Code == "INTERNAL" {
			// Internal failures can carry host paths or other implementation details.
			return code, "Skills operation failed"
		}
		return code, safeSkillMessage(domain.Message)
	}
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return "SKILLS_TIMEOUT", "Skills operation timed out"
	}
	if errors.Is(err, context.Canceled) || errors.Is(ctx.Err(), context.Canceled) {
		return "SKILLS_UNAVAILABLE", "Skills operation was cancelled"
	}
	return normalizeSkillCode(skills.Code(err)), "Skills operation failed"
}

func normalizeSkillCode(code string) string {
	code = strings.ToUpper(strings.TrimSpace(code))
	if skillErrorCodePattern.MatchString(code) {
		return code
	}
	return "SKILLS_OPERATION_FAILED"
}

func safeSkillMessage(message string) string {
	message = strings.ToValidUTF8(strings.TrimSpace(message), "")
	if message == "" {
		return "Skills operation failed"
	}
	var builder strings.Builder
	count := 0
	for _, r := range message {
		if count >= 1024 {
			break
		}
		if unicode.IsControl(r) {
			r = ' '
		}
		builder.WriteRune(r)
		count++
	}
	result := strings.TrimSpace(builder.String())
	if result == "" {
		return "Skills operation failed"
	}
	return result
}
