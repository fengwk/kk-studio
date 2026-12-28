package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestDelegateExecutionCommandsForwardCanonicalFlagPairs(t *testing.T) {
	const id1 = "11111111-1111-4111-8111-111111111111"
	const id2 = "22222222-2222-4222-8222-222222222222"
	const id3 = "33333333-3333-4333-8333-333333333333"
	const id4 = "44444444-4444-4444-8444-444444444444"
	cwd := t.TempDir()
	registry := new(executionipc.Registry)
	handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: id1, ControlID: id2, CWD: cwd})
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	requests := make(chan executionipc.Request, 32)
	server, err := executionipc.Listen(registry, func(_ context.Context, _ executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		calls.Add(1)
		requests <- req
		return json.RawMessage(`{"accepted":true}`), nil
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()

	cases := []struct {
		args []string
		want executionipc.Request
	}{
		{[]string{"workspace", "inspect", "--thread", id1}, executionipc.Request{Operation: executionipc.WorkspaceInspect, Args: []string{"--thread", id1}}},
		{[]string{"workspace", "inspect", "--thread=" + id1}, executionipc.Request{Operation: executionipc.WorkspaceInspect, Args: []string{"--thread", id1}}},
		{[]string{"workspace", "checkpoint", "--entry", id2, "--thread", id1}, executionipc.Request{Operation: executionipc.WorkspaceCheckpoint, Args: []string{"--entry", id2, "--thread", id1}}},
		{[]string{"workspace", "diff", "--to", id3, "--thread", id1, "--from", id2}, executionipc.Request{Operation: executionipc.WorkspaceDiff, Args: []string{"--from", id2, "--thread", id1, "--to", id3}}},
		{[]string{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "Task", "--message", "line 1\nline 2", "--workspace-mode", "MANAGED"}, executionipc.Request{Operation: executionipc.SessionCreate, Args: []string{"--agent", id2, "--environment", id3, "--key", id1, "--message", "line 1\nline 2", "--title", "Task", "--workspace-mode", "MANAGED"}}},
		{[]string{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "Task", "--message", "M", "--workspace-mode", "EXISTING", "--cwd", cwd}, executionipc.Request{Operation: executionipc.SessionCreate, Args: []string{"--agent", id2, "--cwd", cwd, "--environment", id3, "--key", id1, "--message", "M", "--title", "Task", "--workspace-mode", "EXISTING"}}},
		{[]string{"thread", "branch", "--key", id1, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id4}, executionipc.Request{Operation: executionipc.ThreadBranch, Args: []string{"--agent", id3, "--head", id4, "--key", id1, "--message", "M", "--thread", id2, "--title", "T"}}},
		{[]string{"thread", "branch", "--key", id1, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--entry", id4}, executionipc.Request{Operation: executionipc.ThreadBranch, Args: []string{"--agent", id3, "--entry", id4, "--key", id1, "--message", "M", "--thread", id2, "--title", "T"}}},
		{[]string{"thread", "send", "--key", id1, "--thread", id2, "--message", "M", "--head", id3, "--agent", id4}, executionipc.Request{Operation: executionipc.ThreadSend, Args: []string{"--agent", id4, "--head", id3, "--key", id1, "--message", "M", "--thread", id2}}},
		{[]string{"thread", "send", "--key", id1, "--thread", id2, "--message", "M", "--control", id3}, executionipc.Request{Operation: executionipc.ThreadSend, Args: []string{"--control", id3, "--key", id1, "--message", "M", "--thread", id2}}},
		{[]string{"thread", "stop", "--key", id1, "--thread", id2, "--control", id3}, executionipc.Request{Operation: executionipc.ThreadStop, Args: []string{"--control", id3, "--key", id1, "--thread", id2}}},
		{[]string{"thread", "send", "--key", id1, "--thread", id2, "--message", "line1\r\n\tline2", "--control", id3}, executionipc.Request{Operation: executionipc.ThreadSend, Args: []string{"--control", id3, "--key", id1, "--message", "line1\r\n\tline2", "--thread", id2}}},
		{[]string{"thread", "wait", "--thread", id1, "--sequence", "7", "--timeout", "15"}, executionipc.Request{Operation: executionipc.ThreadWait, Args: []string{"--sequence", "7", "--thread", id1, "--timeout", "15"}}},
		{[]string{"thread", "status", "--thread", id1}, executionipc.Request{Operation: executionipc.ThreadStatus, Args: []string{"--thread", id1}}},
		{[]string{"agent", "list", "--cursor", "c"}, executionipc.Request{Operation: executionipc.AgentList, Args: []string{"--cursor", "c"}}},
	}
	for _, tc := range cases {
		var out bytes.Buffer
		if err := run(ctx, tc.args, &out, nil); err != nil {
			t.Fatalf("%v: %v", tc.args, err)
		}
		got := <-requests
		if !reflect.DeepEqual(got, tc.want) || out.String() != "{\"accepted\":true}\n" {
			t.Errorf("%v: forwarded %+v, want %+v; output %q", tc.args, got, tc.want, out.String())
		}
	}
	if calls.Load() != int32(len(cases)) {
		t.Fatalf("calls = %d, want one per valid command", calls.Load())
	}

	invalid := [][]string{
		{"workspace", "inspect"},
		{"workspace", "inspect", "--thread", "bad"},
		{"workspace", "inspect", "--thread", id1, "--thread", id1},
		{"workspace", "checkpoint", "--thread", id1},
		{"workspace", "diff", "--thread", id1, "--from", id2},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M"},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--cwd", cwd},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "managed"},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "MANAGED", "--cwd", cwd},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "MANAGED", "--cwd", ""},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode=MANAGED", "--cwd="},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "EXISTING"},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message", "M", "--workspace-mode", "EXISTING", "--cwd", "relative"},
		{"session", "create", "--key", id1, "--agent", id2, "--environment", id3, "--title", "T", "--message"},
		{"thread", "branch", "--key", id1, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id4, "--use-current-files", "true"},
		{"thread", "branch", "--key", id1, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--use-current-files", "true"},
		{"thread", "branch", "--key", id1, "--thread", id2, "--agent", id3, "--title", "T", "--message", "M", "--head", id1, "--entry", id4},
		{"thread", "send", "--key", id1, "--thread", id2, "--message", "M", "--head", id3},
		{"thread", "send", "--key", id1, "--thread", id2, "--message", "M", "--control", id3, "--agent", id4},
		{"thread", "stop", "--key", id1, "--thread", id2},
		{"thread", "wait", "--thread", id1, "--sequence", "-1"},
		{"thread", "wait", "--thread", id1, "--sequence", "0"},
		{"thread", "wait", "--thread", id1, "--sequence", "1", "--timeout", "16"},
		{"thread", "send", "--key", id1, "--thread", id2, "--title\nX", "M"},
		{"thread", "wait", "--thread", id1, "--sequence", "1", "--shell", "echo hi"},
		{"thread", "send", "--key", id1, "--thread", id2, "--message", "--control"},
	}
	beforeInvalid := calls.Load()
	for _, args := range invalid {
		err := run(ctx, args, io.Discard, nil)
		if err == nil || !strings.HasPrefix(err.Error(), "usage: kk-cli "+args[0]+" "+args[1]) {
			t.Errorf("%v: error = %v, want usage", args, err)
		}
	}
	if got := calls.Load() - beforeInvalid; got != 0 {
		t.Fatalf("invalid arguments reached IPC handler %d times", got)
	}

	var topHelp bytes.Buffer
	if err := run(ctx, []string{"--help"}, &topHelp, nil); err != nil || !strings.Contains(topHelp.String(), "workspace") || !strings.Contains(topHelp.String(), "agent") || !strings.Contains(topHelp.String(), "thread") {
		t.Fatalf("top help = %q, err = %v", topHelp.String(), err)
	}
	for _, group := range []string{"agent", "workspace", "session", "thread"} {
		var groupHelp bytes.Buffer
		if err := run(ctx, []string{group, "--help"}, &groupHelp, nil); err != nil || !strings.Contains(groupHelp.String(), "kk-cli "+group+" ") {
			t.Fatalf("%s help = %q, err = %v", group, groupHelp.String(), err)
		}
		if group == "thread" {
			for _, action := range []string{"status", "branch", "send", "stop", "wait"} {
				if !strings.Contains(groupHelp.String(), "kk-cli thread "+action+" ") {
					t.Errorf("thread help missing %s: %q", action, groupHelp.String())
				}
			}
		}
	}
	var agentHelp bytes.Buffer
	if err := run(ctx, []string{"agent", "--help"}, &agentHelp, nil); err != nil || !strings.Contains(agentHelp.String(), "kk-cli agent list ") || !strings.Contains(agentHelp.String(), "kk-cli agent inspect ") {
		t.Fatalf("agent help = %q, err = %v", agentHelp.String(), err)
	}
}

func TestDelegateExecutionDoesNotReplayOnFailure(t *testing.T) {
	registry := new(executionipc.Registry)
	handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: "e", ControlID: "t", CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	server, err := executionipc.Listen(registry, func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		calls.Add(1)
		return nil, io.ErrUnexpectedEOF
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	t.Setenv(executionipc.AddressEnv, server.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	if err := run(t.Context(), []string{"thread", "stop", "--key", "11111111-1111-4111-8111-111111111111", "--thread", "22222222-2222-4222-8222-222222222222", "--control", "33333333-3333-4333-8333-333333333333"}, io.Discard, nil); err == nil {
		t.Fatal("expected failed write to report an error")
	}
	if got := calls.Load(); got != 1 {
		t.Fatalf("failed write handler attempts = %d, want exactly 1", got)
	}
}
