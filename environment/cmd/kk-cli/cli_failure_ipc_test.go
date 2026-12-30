package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestCompiledCLIExecutionDiagnostics(t *testing.T) {
	binary := buildCLIForTest(t)
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
	const key = "11111111-1111-4111-8111-111111111111"
	const private = "test-only-private-value"
	const conflictMessage = "The thread history head changed. Run kk-cli thread branch show again."
	var calls atomic.Int32
	server, err := executionipc.Listen(registry, func(_ context.Context, got executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		calls.Add(1)
		if got != identity {
			t.Error("handler received the wrong execution identity")
		}
		switch request.Operation {
		case "user.agent.create":
			if !slices.Equal(request.Args, []string{"--data", `{"name":"fixture"}`}) {
				t.Error("expected compact stdin JSON")
			}
			return nil, executionipc.ErrForbidden
		case executionipc.SpaceShow:
			return nil, executionipc.ErrForbidden
		case executionipc.ThreadStatus:
			return nil, executionipc.ErrInvalidArguments
		case "thread.jobs":
			return json.RawMessage(`{"code":"RUNNING","message":"Job is running"}`), nil
		case "thread.compact":
			return errorJSON("MANUAL_COMPACTION_UNAVAILABLE", "NOT_STARTED", "Manual compaction is unavailable for this thread", ""), nil
		case "thread.decline":
			return errorJSON("OUTCOME_UNKNOWN", "UNKNOWN", "The answer outcome is unknown", key), nil
		case "thread.answer":
			return errorJSON("LOCAL_ANSWER_REJECTED", "FAILED", "The Local Agent rejected the answer request", key), nil
		case executionipc.ThreadSend, executionipc.ThreadStop:
			if !slices.Contains(request.Args, key) {
				t.Error("original key did not reach the handler")
			}
			if request.Operation == executionipc.ThreadSend {
				return json.RawMessage(`{"code":"HEAD_CHANGED","outcome":"NOT_STARTED","message":"` + conflictMessage + `","key":"` + key + `"}`), nil
			}
			return nil, errors.New(private)
		default:
			t.Error("unexpected operation reached the handler")
			return nil, executionipc.ErrUnavailable
		}
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })
	handle, revoke, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	defer revoke()

	for _, tc := range []struct {
		name                        string
		args                        []string
		code, outcome, message, key string
		calls                       int32
	}{
		{"stdin", []string{"user", "agent", "create", "--data", "-"}, "FORBIDDEN", "NOT_STARTED", executionipc.ErrForbidden.Error(), "", 1},
		{"forbidden", []string{"space", "profile", "show"}, "FORBIDDEN", "NOT_STARTED", executionipc.ErrForbidden.Error(), "", 1},
		{"invalid", []string{"thread", "branch", "show", "7"}, "INVALID_ARGUMENTS", "NOT_STARTED", executionipc.ErrInvalidArguments.Error(), "", 1},
		{"usage", []string{"thread", "branch", "show", private}, "INVALID_ARGUMENTS", "NOT_STARTED", "", "", 0},
		{"conflict", []string{"thread", "message", "send", "7", "--control", "8", "--message", private, "--key", key}, "HEAD_CHANGED", "NOT_STARTED", conflictMessage, key, 1},
		{"unknown", []string{"thread", "execution", "stop", "7", "--control", "8", "--key", key}, "OUTCOME_UNKNOWN", "UNKNOWN", "No reliable execution receipt was received. Check the current state before resending.", key, 1},
		{"compact-rejected", []string{"thread", "history", "compact", "7", "--head", "8"}, "MANUAL_COMPACTION_UNAVAILABLE", "NOT_STARTED", "", "", 1},
		{"decline-unknown", []string{"thread", "interaction", "decline", "7", "--interaction", "8", "--key", key}, "OUTCOME_UNKNOWN", "UNKNOWN", "", key, 1},
		{"answer-rejected", []string{"thread", "interaction", "answer", "7", "--interaction", "8", "--answers", `{"answers":[["yes"]]}`, "--key", key}, "LOCAL_ANSWER_REJECTED", "FAILED", "", key, 1},
		{"success-with-code", []string{"thread", "job", "list", "7"}, "", "", "", "", 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			for _, jsonMode := range []bool{false, true} {
				args := tc.args
				if jsonMode {
					args = append([]string{"--json"}, args...)
				}
				ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
				cmd := exec.CommandContext(ctx, binary, args...)
				cmd.Env = append(os.Environ(), executionipc.AddressEnv+"="+server.Addr(), executionipc.HandleEnv+"="+handle)
				if tc.name == "stdin" {
					cmd.Stdin = bytes.NewBufferString("{\n  \"name\": \"fixture\"\n}\n")
				}
				var stderr bytes.Buffer
				cmd.Stderr = &stderr
				before := calls.Load()
				stdout, err := cmd.Output()
				cancel()
				if got := calls.Load() - before; got != tc.calls {
					t.Fatalf("handler called %d times, want %d", got, tc.calls)
				}
				if tc.code == "" {
					if err != nil || stderr.Len() != 0 || !bytes.Contains(stdout, []byte("RUNNING")) {
						t.Fatal("ordinary code field must be printed to stdout with exit 0")
					}
					continue
				}
				var exit *exec.ExitError
				if !errors.As(err, &exit) || exit.ExitCode() != 1 || len(stdout) != 0 {
					t.Fatalf("want exit 1 and no stdout, got error=%v and %d stdout bytes", err, len(stdout))
				}
				text := stderr.String()
				if strings.Contains(text, private) || strings.Contains(text, handle) {
					t.Fatal("the diagnostic exposed private input or the execution handle")
				}
				if jsonMode {
					var got struct{ Code, Outcome, Message, Key string }
					if json.Unmarshal(stderr.Bytes(), &got) != nil || got.Code != tc.code || got.Outcome != tc.outcome || got.Key != tc.key ||
						got.Message == "" || (tc.message != "" && got.Message != tc.message) {
						t.Fatalf("JSON diagnostic did not preserve code, outcome, message and key: %s", stderr.Bytes())
					}
				} else {
					for field, want := range map[string]string{"code": tc.code, "outcome": tc.outcome, "message": tc.message, "key": tc.key} {
						if want != "" && !strings.Contains(text, field+"="+strconv.Quote(want)) {
							t.Errorf("text diagnostic lost %s: %s", field, text)
						}
					}
				}
			}
		})
	}
}
