package localagent

import (
	"context"
	"errors"
	"reflect"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

type runtimeTestHost struct {
	startTestHost
	mu         sync.Mutex
	active     int
	maxActive  int
	probeCalls []string
	probe      func(context.Context, string) (ProbeResult, error)
	startPlan  chan Plan
	startCount atomic.Int32
}

func (h *runtimeTestHost) ListModels(context.Context, string, string) (*p.LocalModelList, error) {
	return &p.LocalModelList{Kind: p.LocalModelList_UNSUPPORTED}, nil
}

func (h *runtimeTestHost) Probe(ctx context.Context, runtime string) (ProbeResult, error) {
	h.mu.Lock()
	h.active++
	if h.active > h.maxActive {
		h.maxActive = h.active
	}
	h.probeCalls = append(h.probeCalls, runtime)
	h.mu.Unlock()
	defer func() {
		h.mu.Lock()
		h.active--
		h.mu.Unlock()
	}()
	if h.probe != nil {
		return h.probe(ctx, runtime)
	}
	v := ProbeResult{Runtime: runtime, Installed: true, Supported: true, Version: "1.0.0"}
	v.Capabilities.Answer = true
	v.Capabilities.Steer = "supported"
	v.Capabilities.Compact = true
	v.Capabilities.NativeAgent = runtime == "claude"
	return v, nil
}

func (h *runtimeTestHost) StartTurn(_ context.Context, plan Plan, _ func(Event)) (*Turn, error) {
	h.startCount.Add(1)
	if h.startPlan != nil {
		h.startPlan <- plan
	}
	return nil, errors.New("pre-process failure")
}

func (h *runtimeTestHost) Compact(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error) {
	return h.StartTurn(ctx, plan, observe)
}

func (*runtimeTestHost) Abort(context.Context, int64) (ControlResult, error) {
	return ControlResult{}, ErrNotActive
}

func (*runtimeTestHost) Answer(context.Context, int64, string, QuestionAnswer) (ControlResult, error) {
	return ControlResult{}, ErrNotActive
}

func (*runtimeTestHost) Steer(context.Context, int64, string, string) (ControlResult, error) {
	return ControlResult{Kind: "accepted"}, nil
}

func (h *runtimeTestHost) calls() []string {
	h.mu.Lock()
	defer h.mu.Unlock()
	return append([]string(nil), h.probeCalls...)
}

func (h *runtimeTestHost) peak() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.maxActive
}

func TestRuntimeNamesCoverTheFifteenSupportedTypes(t *testing.T) {
	want := []string{
		"claude", "codex", "opencode", "pi", "antigravity",
		"bottega", "codebuddy", "devin", "dsh", "factory",
		"grok", "kimi", "muse", "qwen", "qoder",
	}
	if !reflect.DeepEqual(runtimeIDs, want) {
		t.Fatalf("generated runtime IDs = %v, want %v", runtimeIDs, want)
	}
	for _, name := range want {
		if !runtimeName(name) {
			t.Fatalf("runtime %q is not accepted", name)
		}
	}
	if runtimeName("cursor") || runtimeName("unknown") {
		t.Fatal("unsupported runtime was accepted")
	}
}

func TestProbeAllRuntimesIsBoundedAndIsolatesFailures(t *testing.T) {
	host := &runtimeTestHost{probe: func(ctx context.Context, runtime string) (ProbeResult, error) {
		select {
		case <-time.After(15 * time.Millisecond):
		case <-ctx.Done():
			return ProbeResult{}, ctx.Err()
		}
		if runtime == "grok" {
			return ProbeResult{}, errors.New("broken grok probe")
		}
		v := ProbeResult{Runtime: runtime, Installed: true, Supported: true, Version: "1.0.0"}
		v.Capabilities.Answer = runtime == "claude"
		v.Capabilities.Steer = "supported"
		v.Capabilities.Compact = runtime == "codex"
		v.Capabilities.NativeAgent = runtime == "claude"
		return v, nil
	}}
	service := startTestService(t, host, 1)
	start := time.Now()
	result := service.Control(t.Context(), Route{uuid.New(), uuid.New()}, &p.LocalTurnControl{
		RequestId: "probe-all",
		Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{}},
	}, false)
	if result.ErrorCode != "" {
		t.Fatalf("probe all failed: %v", result)
	}
	if elapsed := time.Since(start); elapsed >= runtimeProbeTimeout {
		t.Fatalf("probe all took %v, want under %v", elapsed, runtimeProbeTimeout)
	}
	if len(result.Capabilities) != len(runtimeIDs) {
		t.Fatalf("capabilities = %d, want %d", len(result.Capabilities), len(runtimeIDs))
	}
	for index, name := range runtimeIDs {
		capability := result.Capabilities[index]
		if capability.Runtime != name {
			t.Fatalf("capability %d runtime = %q, want %q", index, capability.Runtime, name)
		}
		if name == "grok" {
			if !capability.ProbeFailed || capability.Installed || capability.Supported || capability.Version != "" {
				t.Fatalf("failed runtime was not isolated: %v", capability)
			}
			continue
		}
		if capability.ProbeFailed || !capability.Installed || !capability.Supported || capability.Version != "1.0.0" {
			t.Fatalf("runtime %q missing result: %v", name, capability)
		}
	}
	if peak := host.peak(); peak < 2 || peak > runtimeProbeConcurrency {
		t.Fatalf("probe concurrency peaked at %d, want 2..%d", peak, runtimeProbeConcurrency)
	}
	if calls := host.calls(); len(calls) != len(runtimeIDs) {
		t.Fatalf("probe calls = %d, want %d", len(calls), len(runtimeIDs))
	}
}

func TestProbeTimeoutReturnsRemainingRuntimes(t *testing.T) {
	host := &runtimeTestHost{probe: func(ctx context.Context, runtime string) (ProbeResult, error) {
		if runtime == "claude" {
			<-ctx.Done()
			return ProbeResult{}, ctx.Err()
		}
		v := ProbeResult{Runtime: runtime, Installed: true, Supported: true, Version: "1.0.0"}
		return v, nil
	}}
	service := startTestService(t, host, 1)
	ctx, cancel := context.WithTimeout(t.Context(), 120*time.Millisecond)
	defer cancel()
	start := time.Now()
	result := service.Control(ctx, Route{uuid.New(), uuid.New()}, &p.LocalTurnControl{
		RequestId: "probe-timeout",
		Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{}},
	}, false)
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("probe exceeded caller timeout: %v", elapsed)
	}
	if result.ErrorCode != "" || len(result.Capabilities) != len(runtimeIDs) {
		t.Fatalf("probe timeout result: %v", result)
	}
	if capability := result.Capabilities[0]; capability.Runtime != "claude" || capability.Installed || capability.Supported || !capability.ProbeFailed {
		t.Fatalf("timed out runtime was not reported as a failed probe: %v", capability)
	}
	if capability := result.Capabilities[1]; capability.Runtime != "codex" || !capability.Supported || capability.ProbeFailed {
		t.Fatalf("healthy runtime lost after timeout: %v", capability)
	}
}

func TestProbeRejectsInvalidRuntimeLists(t *testing.T) {
	service := startTestService(t, &runtimeTestHost{}, 1)
	for _, runtimes := range [][]string{
		{"unknown"},
		{"claude", "claude"},
		append(append([]string{}, runtimeIDs...), "claude"),
	} {
		result := service.Control(t.Context(), Route{uuid.New(), uuid.New()}, &p.LocalTurnControl{
			RequestId: "probe-invalid",
			Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{Runtimes: runtimes}},
		}, false)
		if result.ErrorCode != "INVALID_RUNTIME" {
			t.Fatalf("runtimes %v: error = %q, want INVALID_RUNTIME", runtimes, result.ErrorCode)
		}
	}
}

func TestStartRejectsUnsupportedRuntimeOptions(t *testing.T) {
	cwd := t.TempDir()
	host := &runtimeTestHost{}
	service := startTestService(t, host, 2)
	route := Route{uuid.New(), uuid.New()}
	rejected := []func(*p.LocalTurnPlan){
		func(plan *p.LocalTurnPlan) { plan.Runtime, plan.LaunchArgs = "pi", []string{"--flag"} },
		func(plan *p.LocalTurnPlan) { plan.Runtime, plan.LaunchArgs = "dsh", []string{"--flag"} },
		func(plan *p.LocalTurnPlan) { plan.Runtime, plan.LaunchArgs = "bottega", []string{"--flag"} },
		func(plan *p.LocalTurnPlan) { plan.Runtime, plan.AppendSystemPrompt = "codebuddy", "SKILLS" },
		func(plan *p.LocalTurnPlan) { plan.Runtime, plan.AppendSystemPrompt = "devin", "SKILLS" },
	}
	for _, configure := range rejected {
		q := startRequest(nextTestID(), cwd, route, time.Now(), false)
		configure(q.GetStart().Plan)
		result := service.Control(t.Context(), route, q, true)
		if result.State != notStarted || result.ErrorCode != "INVALID_PLAN" || result.NoStartEvidence != p.LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION {
			t.Fatalf("plan %+v: result = %v", q.GetStart().Plan, result)
		}
	}
	if got := host.startCount.Load(); got != 0 {
		t.Fatalf("invalid plans launched %d times", got)
	}
}

func TestStartWithAppendSystemPromptProbesAndForwardsPlan(t *testing.T) {
	cwd := t.TempDir()
	host := &runtimeTestHost{startPlan: make(chan Plan, 1)}
	service := startTestService(t, host, 2)
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), cwd, route, time.Now(), false)
	q.GetStart().Plan.AppendSystemPrompt = "FROZEN SKILLS"
	result := service.Control(t.Context(), route, q, true)
	if result.State != accepted {
		t.Fatalf("append start rejected: %v", result)
	}
	plan := awaitFakeHostValue(t, host.startPlan, "append plan")
	if plan.AppendSystemPrompt != "FROZEN SKILLS" {
		t.Fatalf("append system prompt not forwarded: %+v", plan)
	}
	if calls := host.calls(); len(calls) != 1 || calls[0] != "claude" {
		t.Fatalf("append start probes = %v, want one claude probe", calls)
	}

	ordinaryHost := &runtimeTestHost{startPlan: make(chan Plan, 1)}
	ordinaryService := startTestService(t, ordinaryHost, 1)
	ordinary := startRequest(nextTestID(), cwd, route, time.Now(), false)
	if got := ordinaryService.Control(t.Context(), route, ordinary, true); got.State != accepted {
		t.Fatalf("ordinary start rejected: %v", got)
	}
	awaitFakeHostValue(t, ordinaryHost.startPlan, "ordinary plan")
	if calls := ordinaryHost.calls(); len(calls) != 0 {
		t.Fatalf("ordinary start without skills probed: %v", calls)
	}
}

func TestStartWithAppendSystemPromptRejectsUnsupportedProbe(t *testing.T) {
	cwd := t.TempDir()
	host := &runtimeTestHost{probe: func(context.Context, string) (ProbeResult, error) {
		return ProbeResult{Runtime: "claude", Installed: true, Supported: false}, nil
	}}
	service := startTestService(t, host, 1)
	route := Route{uuid.New(), uuid.New()}
	q := startRequest(nextTestID(), cwd, route, time.Now(), false)
	q.GetStart().Plan.AppendSystemPrompt = "FROZEN SKILLS"
	result := service.Control(t.Context(), route, q, true)
	if result.ErrorCode != "UNSUPPORTED_CAPABILITY" || result.State != notStarted {
		t.Fatalf("unsupported append probe was admitted: %v", result)
	}
	if got := host.startCount.Load(); got != 0 {
		t.Fatalf("unsupported append launched %d times", got)
	}
}

func TestResolvePlanInputsCarriesAppendSystemPrompt(t *testing.T) {
	launch, held, err := (&Service{}).resolvePlanInputs(&p.LocalTurnPlan{
		Runtime: "claude", Cwd: t.TempDir(), Input: "hello", AppendSystemPrompt: "FROZEN SKILLS",
	})
	if err != nil || len(held) != 0 {
		t.Fatalf("resolve plan: %+v / %v", launch, err)
	}
	if launch.AppendSystemPrompt != "FROZEN SKILLS" {
		t.Fatalf("append system prompt dropped: %+v", launch)
	}
}

func (*runtimeTestHost) StopJob(context.Context, int64, string) (ControlResult, error) {
	return ControlResult{}, ErrUnsupported
}
func (*runtimeTestHost) Approve(context.Context, int64, string, string, string) (ControlResult, error) {
	return ControlResult{}, errors.New("unexpected approve")
}
