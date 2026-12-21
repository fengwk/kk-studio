package localagent

import (
	"context"
	"errors"
	"path/filepath"
	"regexp"
	"strings"
	"unicode"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/skills"
)

const maxSkillsResultBytes = 2 << 20

func (s *Service) executeSkills(ctx context.Context, request *p.LocalSkillsRequest, out *p.LocalTurnResult) *p.LocalTurnResult {
	result, err := skills.Execute(ctx, filepath.Dir(s.dir), []byte(request.GetRequestJson()))
	if err != nil {
		code, message := skillFailure(ctx, err)
		out.Skills = &p.LocalSkillsResult{ErrorCode: code, ErrorMessage: message}
		return out
	}
	if len(result) > maxSkillsResultBytes {
		out.Skills = &p.LocalSkillsResult{ErrorCode: "SKILLS_OPERATION_FAILED", ErrorMessage: "Skills operation result exceeds the size limit"}
		return out
	}
	out.Skills = &p.LocalSkillsResult{ResultJson: string(result)}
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
