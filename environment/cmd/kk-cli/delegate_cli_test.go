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
		op         executionipc.Operation
		args, want []string
		generated  bool
	}{
		{"user.plugin.edit", []string{"user", "plugin", "edit", "sample", "--expect-version", "0", "--data", "{\n}\n"}, []string{"sample", "--data", "{}", "--expect-version", "0"}, false},
		{"user.agent.share", []string{"user", "agent", "share", "10", "--user", "3"}, []string{"10", "--user", "3"}, false},
		{"schedule.history", []string{"user", "schedule", "history", "4"}, []string{"4", "--limit", "20"}, false},
		{"workspace.compare", []string{"thread", "workspace", "compare", "4", "--head", "7"}, []string{"4", "--head", "7"}, false},
		{"workspace.inspect", []string{"thread", "workspace", "show"}, nil, false},
		{"thread.interactions", []string{"thread", "interaction", "list", "--cursor", "0:1"}, []string{"--cursor", "0:1"}, false},
		{"thread.interactions", []string{"thread", "interaction", "list", "10", "--cursor", "1234:9007199254740993"}, []string{"10", "--cursor", "1234:9007199254740993"}, false},
		{"workspace.checkpoint", []string{"thread", "workspace", "checkpoint", "10", "--entry=11"}, []string{"10", "--entry", "11"}, false},
		{"workspace.diff", []string{"thread", "workspace", "diff", "--to", "12", "--from", "11"}, []string{"--from", "11", "--to", "12"}, false},
		{"session.create", []string{"space", "session", "create", "--title", "New session", "--workspace-mode", "MANAGED", "--agent", "1", "--environment", "2"}, []string{"--agent", "1", "--environment", "2", "--key", "GENERATED", "--title", "New session", "--workspace-mode", "MANAGED"}, true},
		{"session.fork", []string{"thread", "branch", "fork", "4", "--at", "6", "--title", "Fork", "--environment", "2", "--workspace-mode", "EXISTING", "--cwd", identity.CWD, "--key", key}, []string{"4", "--at", "6", "--cwd", identity.CWD, "--environment", "2", "--key", key, "--title", "Fork", "--workspace-mode", "EXISTING"}, false},
		{"thread.branch", []string{"thread", "branch", "create", "10", "--at", "11", "--name", "Alternative", "--message", "one\r\n\ttwo", "--key", key}, []string{"10", "--at", "11", "--key", key, "--message", "one\r\n\ttwo", "--name", "Alternative"}, false},
		{"thread.wait", []string{"thread", "execution", "wait", "10", "--key", key, "--timeout", "0"}, []string{"10", "--key", key, "--timeout", "0"}, false},
		{"thread.approve", []string{"thread", "interaction", "approve", "10", "--interaction", "11"}, []string{"10", "--interaction", "11", "--key", "GENERATED"}, true},
		{"thread.deny", []string{"thread", "interaction", "deny", "10", "--interaction", "11", "--key", key}, []string{"10", "--interaction", "11", "--key", key}, false},
		{"thread.answer", []string{"thread", "interaction", "answer", "10", "--interaction", "11", "--answers", `{"answers":[]}`}, []string{"10", "--answers", `{"answers":[]}`, "--interaction", "11", "--key", "GENERATED"}, true},
		{"thread.decline", []string{"thread", "interaction", "decline", "10", "--key", key, "--interaction", "11"}, []string{"10", "--interaction", "11", "--key", key}, false},
		{"folder.move", []string{"space", "folder", "move", "10", "--to", "root", "--expect-parent", "11", "--before", "12"}, []string{"10", "--before", "12", "--expect-parent", "11", "--to", "root"}, false},
		{"space.transfer", strings.Fields("space profile transfer 10 --confirmation=" + key + " --user 3 --expect-version 0"), strings.Fields("10 --expect-version 0 --user 3 --confirmation " + key), false},
		{"space.transfer", strings.Fields("space profile transfer 10 --user 3 --expect-version 0"), strings.Fields("10 --expect-version 0 --user 3"), false},
		{"thread.delete", []string{"thread", "branch", "delete", "10", "--confirmation", key}, []string{"10", "--confirmation", key}, false},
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
		if req.Operation != tc.op || !slices.Equal(req.Args, tc.want) || out.String() != "accepted=true\n" {
			t.Fatalf("%v: request=%+v, want args %v; stdout=%q", tc.args, req, tc.want, out.String())
		}
	}

	before := calls.Load()
	for _, legacy := range []string{"space show", "space list", "user show", "session export", "group remove 4", "thread status", "thread history 4", "workspace inspect", "trash list", "schedule list", "env cp", "env exec", "cli capabilities"} {
		if err := run(t.Context(), strings.Fields(legacy), io.Discard, nil); err != unknownCommand {
			t.Fatalf("expected unknown command for %s: %v", legacy, err)
		}
	}
	for _, args := range [][]string{
		{"user", "provider", "create", "--data", "{}", "--api-key", "invalid"},
		{"user", "agent", "edit", "7", "--data", "{}"},
		{"user", "schedule", "run", "3"},
		{"thread", "interaction", "answer", "10", "--interaction", "11", "--answers", `{"question":"unwrapped"}`},
		{"thread", "interaction", "approve", "10", "--interaction", "11", "--key", "invalid"},
		{"thread", "workspace", "show", "0"}, {"thread", "workspace", "show", "01"}, {"thread", "workspace", "show", "+1"},
		{"thread", "workspace", "show", "9223372036854775808"}, {"thread", "workspace", "show", " 1"},
		{"thread", "interaction", "list", "--cursor"},
		{"thread", "interaction", "list", "--cursor", "1:0"},
		{"thread", "interaction", "list", "--cursor", " 1:2"},
		{"thread", "interaction", "list", "--cursor", "1:2:3"},
		{"thread", "interaction", "list", "--cursor", "1:2", "--cursor", "1:3"},
		{"thread", "workspace", "show", key}, {"thread", "workspace", "checkpoint", "10"},
		{"space", "session", "create", "--agent", "1", "--environment", "2", "--title", "T", "--workspace-mode", "EXISTING"},
		{"space", "session", "create", "--agent", "1", "--environment", "2", "--title", "T", "--workspace-mode", "MANAGED", "--cwd", identity.CWD},
		{"thread", "execution", "wait", "10", "--key", key, "--timeout", "16"},
		{"thread", "message", "send", "10", "--control", "2", "--head", "3", "--message", "M"},
		{"thread", "message", "send", "10", "--control", "2", "--message", "\x00"},
		{"thread", "message", "send", "10", "--control", "2", "--message", "--key"},
		{"thread", "message", "send", "10", "--control", "2", "--message", "M", "--message=M"},
		{"thread", "message", "send", "10", "--control", "2", "--message", "M", "--user", "3"},
		{"space", "folder", "move", "10", "--to", "root", "--expect-parent", "11", "--before", "12", "--after", "13"},
		{"thread", "branch", "delete", "10", "--confirm=true"},
		{"user", "agent", "share", "10", "--user", "3", "--confirmation", key},
		{"space", "folder", "delete", "10", "--confirmation", key, "--confirmation", key},
	} {
		if err := run(t.Context(), args, io.Discard, nil); err == nil || strings.Contains(err.Error(), key) || !strings.HasPrefix(err.Error(), "usage: kk-cli "+args[0]+" "+args[1]) {
			t.Errorf("%v: expected usage error, got %v", args, err)
		}
	}
	if calls.Load() != before {
		t.Fatal("invalid commands reached the handler")
	}

	var out, stderr bytes.Buffer
	err = run(t.Context(), []string{"--json", "thread", "message", "send", "10", "--control", "2", "--message", "M"}, &out, nil)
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
	err = run(t.Context(), []string{"thread", "execution", "stop", "10", "--key", key, "--control", "2"}, io.Discard, nil)
	stderr.Reset()
	if err == nil {
		t.Fatal("expected unknown outcome after failed write")
	}
	writeCLIError(&stderr, true, err)
	if got := stderr.String(); !strings.Contains(got, `"outcome":"UNKNOWN"`) || !strings.Contains(got, key) || calls.Load() != before+2 {
		t.Fatalf("failed write replayed or lost original key: %s; calls=%d", got, calls.Load()-before)
	}
}

func TestCapabilityHelp(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, revoke, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: 1, ControlID: 2, CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	defer revoke()
	var revoked atomic.Bool
	server, err := executionipc.Listen(registry, executionTools(func(_ context.Context, _ executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if req.Operation != "cli.capabilities" || len(req.Args) != 0 {
			t.Errorf("unexpected call: %v", req.Operation)
		}
		if revoked.Load() {
			return json.RawMessage(`{"operations":[]}`), nil
		}
		return json.RawMessage(`{"operations":["thread.status","environment.list","skill.list","user.environment.share"]}`), nil
	}, nil, nil, nil, nil, nil), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	for path, want := range map[string]string{"": "environment\nskill\nthread\nuser", "user environment": "--user ID [--confirmation UUID]", "user environment share": "one-time UUID", "skill list": "SKILL.md", "thread": "thread branch show", "thread branch": "thread branch show", "thread branch show": "Usage: kk-cli thread branch show", "environment": "environment list"} {
		var out bytes.Buffer
		if err := run(t.Context(), append(strings.Fields(path), "--help"), &out, nil); err != nil || !strings.Contains(out.String(), want) || strings.Contains(out.String(), "delete") || strings.Contains(out.String(), "daemon") || strings.Contains(out.String(), "thread history") || strings.Contains(out.String(), "copy") {
			t.Fatalf("%q: %q %v", path, out.String(), err)
		}
	}
	for _, path := range []string{"space", "thread history", "thread branch delete", "daemon bind", "environment copy", "cli capabilities"} {
		var out bytes.Buffer
		if err := run(t.Context(), append(strings.Fields(path), "--help"), &out, nil); err == nil || out.Len() != 0 {
			t.Fatalf("hidden %q: %q %v", path, out.String(), err)
		}
	}
	revoked.Store(true)
	var out bytes.Buffer
	if err := run(t.Context(), nil, &out, nil); err != nil || out.String() != "No commands available for this execution.\n" {
		t.Fatalf("empty capabilities: %q %v", out.String(), err)
	}
	out.Reset()
	for _, path := range []string{"thread", "thread branch", "thread branch show", "skill list", "user environment share"} {
		if err := run(t.Context(), append(strings.Fields(path), "--help"), &out, nil); err != unknownCommand || out.Len() != 0 {
			t.Fatalf("revoked %q: %q %v", path, out.String(), err)
		}
	}
	t.Setenv(executionipc.HandleEnv, "")
	if err := run(t.Context(), nil, &out, nil); err == nil || out.Len() != 0 {
		t.Fatal("failed open without handle")
	}
	t.Setenv(executionipc.HandleEnv, handle)
	t.Setenv(executionipc.AddressEnv, "")
	if err := run(t.Context(), nil, &out, nil); err == nil || out.Len() != 0 {
		t.Fatal("failed open without IPC")
	}
}

func TestRemovedIDERecoveryCommand(t *testing.T) {
	t.Setenv(executionipc.AddressEnv, "")
	t.Setenv(executionipc.HandleEnv, "")
	for _, args := range [][]string{
		{"ide-recovery", "list"},
		{"daemon", "ide-recovery", "--help"},
		{"daemon", "ide-recovery", "list", "--data-dir", t.TempDir()},
	} {
		var out bytes.Buffer
		if err := run(t.Context(), args, &out, nil); err != unknownCommand || out.Len() != 0 {
			t.Errorf("%v: got %q, err=%v", args, out.String(), err)
		}
	}
}

func TestOfflineCLIHelp(t *testing.T) {
	t.Setenv(executionipc.AddressEnv, "")
	t.Setenv(executionipc.HandleEnv, "")
	for _, tc := range []struct {
		args []string
		want string
	}{
		{nil, "require an active execution"},
		{[]string{"thread", "workspace", "compare", "--help"}, "manifestPath"},
		{[]string{"user", "schedule", "create", "--help"}, "NEW_SESSION"},
		{[]string{"thread", "branch", "list", "--help"}, "[SESSION_ID]"},
		{[]string{"--json", "thread", "--help"}, "kk-cli thread history"},
		{[]string{"thread", "history", "list", "--help"}, "Limit: 1–100 (default 20)"},
		{[]string{"thread", "interaction", "list", "--help"}, "--cursor CURSOR"},
		{[]string{"daemon", "--help"}, "kk-cli daemon check"},
		{[]string{"mcp", "call", "--help"}, "--tool TOOL"},
	} {
		var out bytes.Buffer
		if err := run(t.Context(), tc.args, &out, nil); err != nil || !strings.Contains(out.String(), tc.want) || strings.Contains(out.String(), "ide-recovery") || strings.Contains(out.String(), "recover IDE drafts") {
			t.Fatalf("help %v: got %q, err=%v", tc.args, out.String(), err)
		}
	}
}
