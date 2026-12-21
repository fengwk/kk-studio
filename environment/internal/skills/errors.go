package skills

import (
	"context"
	"errors"
	"fmt"
)

// Error is a domain failure with a stable code and HTTP status for the management API.
type Error struct {
	Code    string
	Status  int
	Message string
}

func (e *Error) Error() string {
	if e.Message == "" {
		return e.Code
	}
	return e.Code + ": " + e.Message
}

// Code returns the stable domain code for an error.
func Code(err error) string {
	if err == nil {
		return ""
	}
	var domain *Error
	if errors.As(err, &domain) {
		return domain.Code
	}
	return "INTERNAL"
}

func fail(code string, status int, format string, args ...any) *Error {
	return &Error{Code: code, Status: status, Message: fmt.Sprintf(format, args...)}
}

func contextError(ctx context.Context) error {
	if err := ctx.Err(); err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return fail("SOURCE_TIMEOUT", 504, "the skill operation timed out")
		}
		return fail("CANCELED", 503, "the skill operation was cancelled")
	}
	return nil
}

func internalError(message string, cause error) *Error {
	if cause == nil {
		return fail("INTERNAL", 500, "%s", message)
	}
	return fail("INTERNAL", 500, "%s: %v", message, cause)
}
