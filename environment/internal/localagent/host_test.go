package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

const fakeHostWait = 5 * time.Second

func awaitFakeHostValue[T any](t *testing.T, ch <-chan T, what string) T {
	t.Helper()
	select {
	case value := <-ch:
		return value
	case <-time.After(fakeHostWait):
		t.Fatalf("timed out waiting for %s", what)
		panic("unreachable")
	}
}

func awaitSignal(t *testing.T, ctx context.Context, signal <-chan struct{}) {
	t.Helper()
	select {
	case <-signal:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

type fakeSupervisor struct {
	process *fakeBridge
	specs   []native.ProcessSpec
}

func (s *fakeSupervisor) Start(_ context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	s.specs = append(s.specs, spec)
	return s.process, nil
}
func (s *fakeSupervisor) Close(context.Context) error { return nil }

type fakeBridge struct {
	fromHost   *io.PipeReader
	toHost     *io.PipeWriter
	stdin      *io.PipeWriter
	stdout     *io.PipeReader
	exited     chan struct{}
	terminates error
}

func newFakeBridge(t *testing.T) *fakeBridge {
	p := &fakeBridge{exited: make(chan struct{})}
	p.fromHost, p.stdin = io.Pipe()
	p.stdout, p.toHost = io.Pipe()
	t.Cleanup(func() {
		_ = p.fromHost.Close()
		_ = p.toHost.Close()
	})
	return p
}

func (p *fakeBridge) PID() int              { return 1 }
func (p *fakeBridge) Stdin() io.WriteCloser { return p.stdin }
func (p *fakeBridge) Stdout() io.ReadCloser { return p.stdout }
func (p *fakeBridge) Stderr() io.ReadCloser { return io.NopCloser(strings.NewReader("")) }
func (p *fakeBridge) Wait(ctx context.Context) (native.ProcessExit, error) {
	select {
	case <-p.exited:
		code := 0
		return native.ProcessExit{Code: &code}, nil
	case <-ctx.Done():
		return native.ProcessExit{}, ctx.Err()
	}
}
func (p *fakeBridge) Terminate(context.Context, time.Duration) error { return p.terminates }

func startFake(t *testing.T, plan Plan, p *fakeBridge) (LocalRuntimeHost, *fakeSupervisor, *Turn) {
	t.Helper()
	s := &fakeSupervisor{process: p}
	h, err := New(s, filepath.Join(plan.Cwd, "node"), filepath.Join(plan.Cwd, "bridge.mjs"), plan.Cwd, func() string { return "login-bin" })
	if err != nil {
		t.Fatal(err)
	}
	h.SessionEnvironment = func() map[string]string { return map[string]string{"SESSION_ONLY": "synthetic"} }
	turn, err := h.StartTurn(t.Context(), plan, nil)
	if err != nil {
		t.Fatal(err)
	}
	return h, s, turn
}

func writeFrame(t *testing.T, writer io.Writer, frame any) {
	t.Helper()
	if err := json.NewEncoder(writer).Encode(frame); err != nil {
		t.Fatal(err)
	}
}

func TestListModelsUsesBoundedOneShotBridgeAndMapsResults(t *testing.T) {
	for _, tc := range []struct {
		name string
		json string
		kind p.LocalModelList_Kind
	}{
		{name: "ok", json: `{"kind":"OK","models":[{"id":"m1","displayName":"Model One","providerId":"provider","providerName":"Provider","effortLevels":["low","high"],"defaultEffort":"high","isDefault":true,"disabledReason":"not available"}]}`, kind: p.LocalModelList_OK},
		{name: "unauthenticated", json: `{"kind":"UNAUTHENTICATED","detail":"sign in"}`, kind: p.LocalModelList_UNAUTHENTICATED},
		{name: "unsupported", json: `{"kind":"UNSUPPORTED","detail":"no models"}`, kind: p.LocalModelList_UNSUPPORTED},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cwd := t.TempDir()
			bridge := newFakeBridge(t)
			supervisor := &fakeSupervisor{process: bridge}
			host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
			if err != nil {
				t.Fatal(err)
			}
			go func() {
				_, _ = io.WriteString(bridge.toHost, tc.json+"\n")
				_ = bridge.toHost.Close()
				close(bridge.exited)
			}()
			result, err := host.ListModels(t.Context(), "claude", cwd)
			if err != nil || result.GetKind() != tc.kind {
				t.Fatalf("list models: result=%v err=%v", result, err)
			}
			if tc.kind == p.LocalModelList_OK {
				model := result.GetModels()[0]
				if model.GetId() != "m1" || model.GetDisplayName() != "Model One" || model.GetProviderId() != "provider" || model.GetProviderName() != "Provider" || !reflect.DeepEqual(model.GetEffortLevels(), []string{"low", "high"}) || model.GetDefaultEffort() != "high" || !model.GetIsDefault() || model.GetDisabledReason() != "not available" {
					t.Fatalf("model fields were not mapped: %v", model)
				}
				if len(supervisor.specs) != 1 || !reflect.DeepEqual(supervisor.specs[0].Args, []string{filepath.Join(cwd, "bridge.mjs"), "--list-models", "claude", cwd}) {
					t.Fatalf("unexpected bridge invocation: %v", supervisor.specs)
				}
			}
		})
	}
}

func TestListModelsRejectsUnknownRuntimeWithoutLaunching(t *testing.T) {
	cwd := t.TempDir()
	supervisor := &fakeSupervisor{}
	host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	result, err := host.ListModels(t.Context(), "unknown", cwd)
	if err != nil || result.GetKind() != p.LocalModelList_UNSUPPORTED || len(supervisor.specs) != 0 {
		t.Fatalf("unknown runtime should be unsupported without launch: result=%v err=%v specs=%v", result, err, supervisor.specs)
	}
}

func TestListModelsHonorsContextDeadline(t *testing.T) {
	cwd := t.TempDir()
	bridge := newFakeBridge(t)
	supervisor := &fakeSupervisor{process: bridge}
	host, err := New(supervisor, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	if _, err := host.ListModels(ctx, "claude", cwd); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected bounded timeout, got %v", err)
	}
}

// An accepted interrupt, logical completion and supervisor proof are three
// separate observations. Repeated START never sends a second prompt or handle.
func TestTurnLifecycle(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	bridge := newFakeBridge(t)
	plan := Plan{RunID: nextTestID(), Runtime: "claude", Cwd: t.TempDir(), Input: "fixture", NativeSessionID: "saved-1", IPCAddr: "127.0.0.1:1", ExecutionHandle: "fixture-handle"}
	host, supervisor, turn := startFake(t, plan, bridge)
	if turn.Snapshot().Terminal != nil {
		t.Fatal("new turn is already terminal")
	}
	duplicate, err := host.StartTurn(ctx, plan, nil)
	if err != nil || duplicate != turn || len(supervisor.specs) != 1 {
		t.Fatalf("duplicate start: %v", err)
	}
	changed := plan
	changed.ExecutionHandle += "-changed"
	if _, err := host.StartTurn(ctx, changed, nil); !errors.Is(err, ErrPlanConflict) {
		t.Fatalf("changed plan: %v", err)
	}
	spec := supervisor.specs[0]
	path := "PATH=" + plan.Cwd + string(os.PathListSeparator) + "login-bin"
	if spec.Directory != plan.Cwd || !spec.TrackDetachedDescendants ||
		!reflect.DeepEqual(spec.Env, []string{path, "KK_IPC_ADDR=" + plan.IPCAddr, "KK_EXECUTION_HANDLE=" + plan.ExecutionHandle}) {
		t.Fatal("bridge did not receive the turn environment or descendant tracking")
	}
	reader := json.NewDecoder(bridge.fromHost)
	read := func(kind string) command {
		t.Helper()
		var cmd command
		if err := reader.Decode(&cmd); err != nil || cmd.Type != kind {
			t.Fatalf("expected %s command, got %s: %v", kind, cmd.Type, err)
		}
		return cmd
	}
	stop := context.AfterFunc(ctx, func() { _ = bridge.fromHost.Close(); _ = bridge.toHost.Close() })
	defer stop()
	start := read("start")
	if start.SessionEnv["SESSION_ONLY"] != "synthetic" || strings.Contains(string(start.Plan), "synthetic") {
		t.Fatal("session variables must only cross the transient command boundary")
	}
	var sent Plan
	if err := json.Unmarshal(start.Plan, &sent); err != nil || sent.NativeSessionID != plan.NativeSessionID || sent.Input != plan.Input || strings.Contains(string(start.Plan), plan.ExecutionHandle) {
		t.Fatal("unexpected bridge plan")
	}
	writeFrame(t, bridge.toHost, Event{Type: "session", StreamEpoch: start.StreamEpoch, Seq: 1, NativeSessionID: "saved-1", Capabilities: Capabilities{Answer: true}})
	if _, err := host.Steer(ctx, plan.RunID, "request", "not allowed"); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("unsupported steer: %v", err)
	}
	answered := make(chan error, 1)
	go func() {
		result, err := host.Answer(ctx, plan.RunID, "q1", QuestionAnswer{Kind: "declined"})
		if err == nil && result.Kind != "answered" {
			err = errors.New("answer was not acknowledged")
		}
		answered <- err
	}()
	answer := read("answer")
	if answer.RequestID != "q1" || answer.Answer.Kind != "declined" {
		t.Fatal("incorrect answer command")
	}
	writeFrame(t, bridge.toHost, map[string]any{"type": "result", "id": answer.ID, "outcome": ControlResult{Kind: "answered"}})
	if err := awaitFakeHostValue(t, answered, "answer reply"); err != nil {
		t.Fatal(err)
	}
	aborted := make(chan error, 1)
	go func() {
		result, err := host.Abort(ctx, plan.RunID)
		if err == nil && result.Kind != "accepted" {
			err = errors.New("abort was not acknowledged")
		}
		aborted <- err
	}()
	abort := read("abort")
	writeFrame(t, bridge.toHost, map[string]any{"type": "result", "id": abort.ID, "outcome": ControlResult{Kind: "accepted"}})
	if err := awaitFakeHostValue(t, aborted, "abort reply"); err != nil {
		t.Fatal(err)
	}
	if turn.Snapshot().Terminal != nil || turn.Snapshot().Scope != nil {
		t.Fatal("abort acknowledgement changed logical or process state")
	}
	writeFrame(t, bridge.toHost, Event{Type: "ended", StreamEpoch: start.StreamEpoch, Seq: 2, Outcome: json.RawMessage(`{"kind":"aborted"}`)})
	awaitSignal(t, ctx, turn.LogicalDone())
	if turn.Snapshot().Terminal == nil || turn.Snapshot().Terminal.Type != "ended" || turn.Snapshot().Scope != nil {
		t.Fatal("logical end must settle the terminal event without settling the scope")
	}
	if _, err := host.Abort(ctx, plan.RunID); !errors.Is(err, ErrNotActive) {
		t.Fatalf("late abort: %v", err)
	}
	_ = bridge.toHost.Close()
	close(bridge.exited)
	awaitSignal(t, ctx, turn.ExitDone())
	if scope := turn.Snapshot().Scope; !scope.Confirmed || scope.Err != nil {
		t.Fatalf("unexpected scope result: %+v", scope)
	}
	duplicate, err = host.StartTurn(ctx, plan, nil)
	if err != nil || duplicate != turn || duplicate.Snapshot().Terminal.Type != "ended" || len(supervisor.specs) != 1 {
		t.Fatalf("ended duplicate: %v", err)
	}
}

// Invalid stream identity forces cleanup but cannot manufacture a scope exit.
func TestUnconfirmedExit(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	bridge := newFakeBridge(t)
	bridge.terminates = native.ErrScopeNotConverged
	plan := Plan{RunID: nextTestID(), Runtime: "claude", Cwd: t.TempDir(), Input: "fixture", IPCAddr: "127.0.0.1:1", ExecutionHandle: "fixture-handle"}
	_, _, turn := startFake(t, plan, bridge)
	stop := context.AfterFunc(ctx, func() { _ = bridge.toHost.Close() })
	defer stop()
	writeFrame(t, bridge.toHost, Event{Type: "ended", StreamEpoch: "wrong", Seq: 1})
	awaitSignal(t, ctx, turn.ExitDone())
	state := turn.Snapshot()
	if state.Terminal == nil || state.Terminal.Type != "ended" || state.Scope.Confirmed || !errors.Is(state.Scope.Err, native.ErrScopeNotConverged) {
		t.Fatalf("invalid stream should be failed with unconfirmed exit: %+v", state)
	}
}
