package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func TestDelegateExecutionContract(t *testing.T) {
	const key = "11111111-1111-4111-8111-111111111111"
	const rejected = `{"code":"HEAD_CHANGED","outcome":"NOT_STARTED","message":"Read status again.","details":{"head":"9007199254740993"}}`
	registry := new(executionipc.Registry)
	identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}
	handle, revoke, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	defer revoke()
	var calls atomic.Int32
	requests := make(chan executionipc.Request, 32)
	handler := executionTools(func(_ context.Context, id executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if id != identity {
			t.Error("execution identity did not come from the IPC grant")
		}
		calls.Add(1)
		requests <- req
		switch req.Operation {
		case executionipc.ThreadSend:
			return json.RawMessage(rejected), nil
		case executionipc.ThreadStop:
			return nil, io.ErrUnexpectedEOF
		default:
			return json.RawMessage(`{"accepted":true}`), nil
		}
	}, nil, nil, nil, nil, nil)
	server, err := executionipc.Listen(registry, handler, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)

	for _, tc := range []struct {
		args, want []string
		generated  bool
	}{
		{[]string{"workspace", "inspect"}, nil, false},
		{[]string{"thread", "interactions", "--cursor", "0:1"}, []string{"--cursor", "0:1"}, false},
		{[]string{"thread", "interactions", "10", "--cursor", "1234:9007199254740993"}, []string{"10", "--cursor", "1234:9007199254740993"}, false},
		{[]string{"workspace", "checkpoint", "10", "--entry=11"}, []string{"10", "--entry", "11"}, false},
		{[]string{"workspace", "diff", "--to", "12", "--from", "11"}, []string{"--from", "11", "--to", "12"}, false},
		{[]string{"session", "create", "--title", "New session", "--workspace-mode", "MANAGED", "--agent", "1", "--environment", "2"}, []string{"--agent", "1", "--environment", "2", "--key", "GENERATED", "--title", "New session", "--workspace-mode", "MANAGED"}, true},
		{[]string{"session", "fork", "4", "--at", "6", "--title", "Fork", "--environment", "2", "--workspace-mode", "EXISTING", "--cwd", identity.CWD, "--key", key}, []string{"4", "--at", "6", "--cwd", identity.CWD, "--environment", "2", "--key", key, "--title", "Fork", "--workspace-mode", "EXISTING"}, false},
		{[]string{"thread", "branch", "10", "--at", "11", "--name", "Alternative", "--message", "one\r\n\ttwo", "--key", key}, []string{"10", "--at", "11", "--key", key, "--message", "one\r\n\ttwo", "--name", "Alternative"}, false},
		{[]string{"thread", "wait", "10", "--key", key, "--timeout", "0"}, []string{"10", "--key", key, "--timeout", "0"}, false},
		{[]string{"thread", "approve", "10", "--interaction", "11"}, []string{"10", "--interaction", "11", "--key", "GENERATED"}, true},
		{[]string{"thread", "deny", "10", "--interaction", "11", "--key", key}, []string{"10", "--interaction", "11", "--key", key}, false},
		{[]string{"thread", "answer", "10", "--interaction", "11", "--answers", `{"answers":[]}`}, []string{"10", "--answers", `{"answers":[]}`, "--interaction", "11", "--key", "GENERATED"}, true},
		{[]string{"thread", "decline", "10", "--key", key, "--interaction", "11"}, []string{"10", "--interaction", "11", "--key", key}, false},
		{[]string{"group", "move", "10", "--to", "root", "--expect-parent", "11", "--before", "12"}, []string{"10", "--before", "12", "--expect-parent", "11", "--to", "root"}, false},
		{[]string{"trash", "delete", "10", "--confirmation", "server-token"}, []string{"10", "--confirmation", "server-token"}, false},
	} {
		var out bytes.Buffer
		if err := run(t.Context(), tc.args, &out, nil); err != nil {
			t.Fatalf("%v: %v", tc.args, err)
		}
		req := <-requests
		if tc.generated {
			if pos := slices.Index(tc.want, "GENERATED"); len(req.Args) <= pos || !uuid.Canonical(req.Args[pos]) {
				t.Fatalf("missing generated key: %v", req.Args)
			} else {
				tc.want[pos] = req.Args[pos]
			}
		}
		if req.Operation != executionipc.Operation(tc.args[0]+"."+tc.args[1]) || !slices.Equal(req.Args, tc.want) || out.String() != "accepted=true\n" {
			t.Fatalf("%v: request=%+v, want args %v; stdout=%q", tc.args, req, tc.want, out.String())
		}
	}

	before := calls.Load()
	for _, args := range [][]string{
		{"thread", "answer", "10", "--interaction", "11", "--answers", `{"question":"unwrapped"}`},
		{"thread", "approve", "10", "--interaction", "11", "--key", "invalid"},
		{"workspace", "inspect", "0"}, {"workspace", "inspect", "01"}, {"workspace", "inspect", "+1"},
		{"workspace", "inspect", "9223372036854775808"}, {"workspace", "inspect", " 1"},
		{"thread", "interactions", "--cursor"},
		{"thread", "interactions", "--cursor", "1:0"},
		{"thread", "interactions", "--cursor", " 1:2"},
		{"thread", "interactions", "--cursor", "1:2:3"},
		{"thread", "interactions", "--cursor", "1:2", "--cursor", "1:3"},
		{"workspace", "inspect", key}, {"workspace", "checkpoint", "10"},
		{"session", "create", "--agent", "1", "--environment", "2", "--title", "T", "--workspace-mode", "EXISTING"},
		{"session", "create", "--agent", "1", "--environment", "2", "--title", "T", "--workspace-mode", "MANAGED", "--cwd", identity.CWD},
		{"thread", "wait", "10", "--key", key, "--timeout", "16"},
		{"thread", "send", "10", "--control", "2", "--head", "3", "--message", "M"},
		{"thread", "send", "10", "--control", "2", "--message", "\x00"},
		{"thread", "send", "10", "--control", "2", "--message", "--key"},
		{"thread", "send", "10", "--control", "2", "--message", "M", "--message=M"},
		{"thread", "send", "10", "--control", "2", "--message", "M", "--user", "3"},
		{"group", "move", "10", "--to", "root", "--expect-parent", "11", "--before", "12", "--after", "13"},
		{"trash", "delete", "10", "--confirm=true"},
	} {
		if err := run(t.Context(), args, io.Discard, nil); err == nil || !strings.HasPrefix(err.Error(), "usage: kk-cli "+args[0]+" "+args[1]) {
			t.Errorf("%v: expected usage error, got %v", args, err)
		}
	}
	if calls.Load() != before {
		t.Fatal("invalid commands reached the handler")
	}

	var out, stderr bytes.Buffer
	err = run(t.Context(), []string{"--json", "thread", "send", "10", "--control", "2", "--message", "M"}, &out, nil)
	if err == nil || out.Len() != 0 {
		t.Fatalf("rejected call: stdout %q, error %v", out.String(), err)
	}
	writeCLIError(&stderr, true, err)
	if stderr.String() != rejected+"\n" {
		t.Fatalf("JSON error lost business details: %s", &stderr)
	}
	stderr.Reset()
	writeCLIError(&stderr, false, err)
	if !strings.Contains(stderr.String(), `code="HEAD_CHANGED"`) || !strings.Contains(stderr.String(), `message="Read status again."`) {
		t.Fatalf("text error lost business details: %s", &stderr)
	}
	err = run(t.Context(), []string{"thread", "stop", "10", "--key", key, "--control", "2"}, io.Discard, nil)
	stderr.Reset()
	if err == nil {
		t.Fatal("expected unknown outcome after failed write")
	}
	writeCLIError(&stderr, true, err)
	if got := stderr.String(); !strings.Contains(got, `"outcome":"UNKNOWN"`) || !strings.Contains(got, key) || calls.Load() != before+2 {
		t.Fatalf("failed write replayed or lost original key: %s; calls=%d", got, calls.Load()-before)
	}
}

func TestOfflineCLIHelp(t *testing.T) {
	t.Setenv(executionipc.AddressEnv, "")
	t.Setenv(executionipc.HandleEnv, "")
	for _, tc := range []struct {
		args []string
		want string
	}{
		{nil, "Start here: kk-cli space show"},
		{[]string{"--json", "thread", "--help"}, "kk-cli thread history"},
		{[]string{"thread", "history", "--help"}, "Limit: 1–100 (default 20)"},
		{[]string{"thread", "interactions", "--help"}, "--cursor CURSOR"},
		{[]string{"daemon", "ide-recovery", "--help"}, "--output ABS_PATH"},
		{[]string{"mcp", "call", "--help"}, "--tool TOOL"},
	} {
		var out bytes.Buffer
		if err := run(t.Context(), tc.args, &out, nil); err != nil || !strings.Contains(out.String(), tc.want) {
			t.Fatalf("help %v: got %q, err=%v", tc.args, out.String(), err)
		}
	}
}
