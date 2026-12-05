//go:build linux

package localagent

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/native"
)

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "__native-helper" {
		os.Exit(native.HelperMain(os.Args[2:]))
	}
	os.Exit(m.Run())
}

// Runs the production bundle away from node_modules under native supervision.
// A fake stream-json CLI proves the native argv, environment and question path.
func TestNodeBridgeIntegration(t *testing.T) {
	node := os.Getenv("KK_LOCALAGENT_TEST_NODE")
	if node == "" {
		t.Skip("build the bridge and set KK_LOCALAGENT_TEST_NODE to the absolute path to Node 24")
	}
	cwd := t.TempDir()
	copyFile := func(source, name string, mode os.FileMode) string {
		t.Helper()
		data, err := os.ReadFile(filepath.Join("../../localagent-bridge", source))
		if err != nil {
			t.Fatalf("build the bridge first: %v", err)
		}
		path := filepath.Join(cwd, name)
		if err := os.WriteFile(path, data, mode); err != nil {
			t.Fatal(err)
		}
		return path
	}
	bundleSource := os.Getenv("KK_LOCALAGENT_TEST_BUNDLE")
	if bundleSource == "" {
		bundleSource = filepath.Join("../../localagent-bridge", "dist/bridge.mjs")
	}
	bundleData, err := os.ReadFile(bundleSource)
	if err != nil {
		t.Fatalf("read bridge bundle %s: %v", bundleSource, err)
	}
	bundle := filepath.Join(cwd, "bridge.mjs")
	if err := os.WriteFile(bundle, bundleData, 0600); err != nil {
		t.Fatal(err)
	}
	fake := copyFile("fake-claude.mjs", "claude", 0700)
	t.Setenv("OAR_CLAUDE_BIN", fake)
	t.Setenv("HOME", cwd)
	t.Setenv("TMPDIR", cwd)
	t.Setenv("PATH", cwd+":"+filepath.Dir(node)+":/usr/bin:/bin")
	supervisor, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := supervisor.Close(ctx); err != nil {
			t.Error(err)
		}
	})
	host, err := New(supervisor, node, bundle, cwd)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	probe, err := host.Probe(ctx, "claude")
	if err != nil || !probe.Installed || !probe.Capabilities.Answer || !probe.Capabilities.NativeAgent {
		t.Fatalf("expected version-only probe for fixture: %+v, %v", probe, err)
	}

	questions := make(chan string, 1)
	var stream []Event
	plan := Plan{TurnID: "integration", Runtime: "claude", Cwd: cwd, Input: "fixture input", NativeAgent: "fixture-profile", NativeSessionID: "saved-session", IPCAddr: "127.0.0.1:1", ExecutionHandle: "fixture-handle"}
	turn, err := host.StartTurn(ctx, plan, func(event Event) {
		stream = append(stream, event)
		if event.Type == "question" {
			questions <- event.RequestID
		}
	})
	if err != nil {
		t.Fatal(err)
	}
	select {
	case id := <-questions:
		text := "Yes"
		response, err := host.Answer(ctx, plan.TurnID, id, QuestionAnswer{Kind: "answered", Answers: map[string]AnswerItem{"Continue?": {Text: &text}}})
		if err != nil || response.Kind != "answered" {
			t.Fatalf("answer: %+v, %v", response, err)
		}
	case <-turn.LogicalDone():
		t.Fatalf("expected a question before terminal state, got %+v", turn.Snapshot().Terminal)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	awaitSignal(t, ctx, turn.ExitDone())
	state := turn.Snapshot()
	if state.Terminal == nil || state.Terminal.Type != "turn_ended" || state.NativeSessionID != plan.NativeSessionID ||
		state.Scope == nil || !state.Scope.Confirmed || state.Scope.Status.Code == nil || *state.Scope.Status.Code != 0 {
		t.Fatalf("expected a resumed turn and independently settled scope: %+v terminal=%+v scope=%+v", state, state.Terminal, state.Scope)
	}
	var sawText bool
	for _, event := range stream {
		var payload struct{ Kind, Text string }
		if event.Type == "event" && json.Unmarshal(event.Event, &payload) == nil && payload.Kind == "text_delta" && payload.Text == "fixture text [redacted]" {
			sawText = true
		}
	}
	if !sawText || turn.HandleValid(plan.ExecutionHandle) {
		t.Fatal("missing redacted fixture text or handle remains active")
	}

	// The compact operation uses new scope/handle and native completion evidence.
	plan.TurnID, plan.Input, plan.ExecutionHandle = "compact", "", "compact-handle"
	compaction, err := host.Compact(ctx, plan, nil)
	if err != nil {
		t.Fatal(err)
	}
	awaitSignal(t, ctx, compaction.ExitDone())
	compacted := compaction.Snapshot()
	if compacted.Terminal.Type != "compact_ended" || string(compacted.Terminal.Outcome) != `{"kind":"completed"}` ||
		!compacted.Scope.Confirmed || compaction.StreamEpoch() == turn.StreamEpoch() || compaction.HandleValid(plan.ExecutionHandle) {
		t.Fatalf("native compaction did not complete: terminal=%+v scope=%+v", compacted.Terminal, compacted.Scope)
	}
}
