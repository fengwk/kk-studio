package localagent

import (
	"context"
	"encoding/json"
	"errors"
	"google.golang.org/protobuf/proto"
	"io"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

type trackedBridge struct {
	*fakeBridge
	stderrR                      *io.PipeReader
	stderrW                      *io.PipeWriter
	stdoutRelease, stderrRelease chan struct{}
	stdoutReading                atomic.Int32
	stderrReading                atomic.Int32
	stdinWriting                 atomic.Int32
	terminateCalls               atomic.Int32
	exitCode                     int
}

func newTrackedBridge(t *testing.T) *trackedBridge {
	t.Helper()
	fb := newFakeBridge(t)
	stderrR, stderrW := io.Pipe()
	t.Cleanup(func() {
		_ = stderrR.Close()
		_ = stderrW.Close()
	})
	return &trackedBridge{fakeBridge: fb, stderrR: stderrR, stderrW: stderrW}
}

type trackedReader struct {
	io.ReadCloser
	active  *atomic.Int32
	release <-chan struct{}
}

func (r *trackedReader) Read(b []byte) (int, error) {
	r.active.Add(1)
	defer r.active.Add(-1)
	n, err := r.ReadCloser.Read(b)
	if r.release != nil {
		<-r.release
	}
	return n, err
}

type trackedWriter struct {
	io.WriteCloser
	active *atomic.Int32
}

func (w *trackedWriter) Write(b []byte) (int, error) {
	w.active.Add(1)
	defer w.active.Add(-1)
	return w.WriteCloser.Write(b)
}

func (b *trackedBridge) Stdin() io.WriteCloser {
	return &trackedWriter{WriteCloser: b.fakeBridge.Stdin(), active: &b.stdinWriting}
}

func (b *trackedBridge) Stdout() io.ReadCloser {
	return &trackedReader{ReadCloser: b.fakeBridge.Stdout(), active: &b.stdoutReading, release: b.stdoutRelease}
}

func (b *trackedBridge) Stderr() io.ReadCloser {
	return &trackedReader{ReadCloser: b.stderrR, active: &b.stderrReading, release: b.stderrRelease}
}

func (b *trackedBridge) Wait(ctx context.Context) (native.ProcessExit, error) {
	select {
	case <-b.exited:
		code := b.exitCode
		return native.ProcessExit{Code: &code}, nil
	case <-ctx.Done():
		return native.ProcessExit{}, ctx.Err()
	}
}

func (b *trackedBridge) Terminate(ctx context.Context, grace time.Duration) error {
	b.terminateCalls.Add(1)
	return b.fakeBridge.Terminate(ctx, grace)
}

type routedSupervisor struct {
	mu       sync.Mutex
	byHandle map[string]native.ManagedProcess
	fallback native.ManagedProcess
}

func (s *routedSupervisor) Start(_ context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, entry := range spec.Env {
		if value, ok := strings.CutPrefix(entry, "KK_EXECUTION_HANDLE="); ok {
			if proc, exists := s.byHandle[value]; exists {
				return proc, nil
			}
		}
	}
	return s.fallback, nil
}

func (s *routedSupervisor) Close(context.Context) error { return nil }

// Verifies oversized newline-less output and bridge crashes fail only that turn, reclaim its scope,
// and leave concurrent Local turns unaffected.
func TestOversizedNewlineLessOutputAndCrashIsolateSingleTurn(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	cwd := t.TempDir()
	badBridge := newTrackedBridge(t)
	crashBridge := newTrackedBridge(t)
	crashBridge.exitCode = 137
	goodBridge := newTrackedBridge(t)

	sup := &routedSupervisor{byHandle: map[string]native.ManagedProcess{
		"handle-bad":   badBridge,
		"handle-crash": crashBridge,
		"handle-good":  goodBridge,
	}}
	h, err := New(sup, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}

	turnBad, err := h.StartTurn(ctx, Plan{RunID: nextTestID(), Runtime: "claude", Cwd: cwd, Input: "bad", IPCAddr: "127.0.0.1:1", ExecutionHandle: "handle-bad"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	turnCrash, err := h.StartTurn(ctx, Plan{RunID: nextTestID(), Runtime: "claude", Cwd: cwd, Input: "crash", IPCAddr: "127.0.0.1:1", ExecutionHandle: "handle-crash"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	turnGood, err := h.StartTurn(ctx, Plan{RunID: nextTestID(), Runtime: "claude", Cwd: cwd, Input: "good", IPCAddr: "127.0.0.1:1", ExecutionHandle: "handle-good"}, nil)
	if err != nil {
		t.Fatal(err)
	}

	// Drain goodBridge's stdin and run it normally concurrently while badBridge overflows and crashBridge crashes.
	go func() {
		var start command
		_ = json.NewDecoder(goodBridge.fromHost).Decode(&start)
		writeFrame(t, goodBridge.toHost, Event{Type: "session", StreamEpoch: start.StreamEpoch, Seq: 1, NativeSessionID: "good-native"})
		writeFrame(t, goodBridge.toHost, Event{Type: "ended", StreamEpoch: start.StreamEpoch, Seq: 2, Outcome: json.RawMessage(`{"kind":"completed"}`)})
		_ = goodBridge.toHost.Close()
		close(goodBridge.exited)
	}()

	// badBridge writes 9 MiB with NO newline and leaves stdout open.
	go func() {
		chunk := []byte(strings.Repeat("x", 64<<10))
		for written := 0; written < 9<<20; written += len(chunk) {
			if _, err := badBridge.toHost.Write(chunk); err != nil {
				return
			}
		}
	}()

	// crashBridge closes stdout abruptly without emitting ended and exits with 137.
	go func() {
		_ = crashBridge.toHost.Close()
		close(crashBridge.exited)
	}()

	awaitSignal(t, ctx, turnBad.ExitDone())
	awaitSignal(t, ctx, turnCrash.ExitDone())
	awaitSignal(t, ctx, turnGood.ExitDone())

	badState := turnBad.Snapshot()
	if badState.Terminal == nil || !strings.Contains(string(badState.Terminal.Outcome), `"local_protocol_error"`) {
		t.Fatalf("oversized newline-less turn terminal=%+v, want local_protocol_error", badState.Terminal)
	}
	if badBridge.terminateCalls.Load() == 0 {
		t.Fatal("oversized turn did not terminate and reclaim its process scope")
	}
	if badBridge.stdoutReading.Load() != 0 || badBridge.stderrReading.Load() != 0 || badBridge.stdinWriting.Load() != 0 {
		t.Fatalf("oversized turn leaked active I/O goroutines after ExitDone: stdout=%d stderr=%d stdin=%d",
			badBridge.stdoutReading.Load(), badBridge.stderrReading.Load(), badBridge.stdinWriting.Load())
	}

	crashState := turnCrash.Snapshot()
	if crashState.Terminal == nil || !strings.Contains(string(crashState.Terminal.Outcome), `"runtime_exited"`) {
		t.Fatalf("crashed turn terminal=%+v, want runtime_exited", crashState.Terminal)
	}
	if crashState.Scope == nil || !crashState.Scope.Confirmed || crashState.Scope.Status.Code == nil || *crashState.Scope.Status.Code != 137 {
		t.Fatalf("crashed turn scope=%+v, want confirmed exit code 137", crashState.Scope)
	}

	goodState := turnGood.Snapshot()
	if goodState.Terminal == nil || !strings.Contains(string(goodState.Terminal.Outcome), `"completed"`) || goodState.Scope == nil || !goodState.Scope.Confirmed {
		t.Fatalf("concurrent good turn was impacted: %+v", goodState)
	}
}

// Verifies a panic inside an async turn observer fails only that turn and reclaims its process scope.
func TestObserverPanicIsIsolatedToCurrentTurnAndReclaimsScope(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	cwd := t.TempDir()
	panicBridge := newTrackedBridge(t)
	goodBridge := newTrackedBridge(t)
	sup := &routedSupervisor{byHandle: map[string]native.ManagedProcess{
		"handle-panic": panicBridge,
		"handle-good":  goodBridge,
	}}
	h, err := New(sup, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
	if err != nil {
		t.Fatal(err)
	}

	turnPanic, err := h.StartTurn(ctx, Plan{RunID: nextTestID(), Runtime: "claude", Cwd: cwd, Input: "panic", IPCAddr: "127.0.0.1:1", ExecutionHandle: "handle-panic"}, func(Event) {
		panic("observer boom")
	})
	if err != nil {
		t.Fatal(err)
	}
	turnGood, err := h.StartTurn(ctx, Plan{RunID: nextTestID(), Runtime: "claude", Cwd: cwd, Input: "good", IPCAddr: "127.0.0.1:1", ExecutionHandle: "handle-good"}, nil)
	if err != nil {
		t.Fatal(err)
	}

	go func() {
		var start command
		_ = json.NewDecoder(panicBridge.fromHost).Decode(&start)
		writeFrame(t, panicBridge.toHost, Event{Type: "session", StreamEpoch: start.StreamEpoch, Seq: 1, NativeSessionID: "panic-native"})
	}()
	go func() {
		var start command
		_ = json.NewDecoder(goodBridge.fromHost).Decode(&start)
		writeFrame(t, goodBridge.toHost, Event{Type: "session", StreamEpoch: start.StreamEpoch, Seq: 1, NativeSessionID: "good-native"})
		writeFrame(t, goodBridge.toHost, Event{Type: "ended", StreamEpoch: start.StreamEpoch, Seq: 2, Outcome: json.RawMessage(`{"kind":"completed"}`)})
		_ = goodBridge.toHost.Close()
		close(goodBridge.exited)
	}()

	awaitSignal(t, ctx, turnPanic.ExitDone())
	awaitSignal(t, ctx, turnGood.ExitDone())

	panicState := turnPanic.Snapshot()
	if panicState.Terminal == nil || !strings.Contains(string(panicState.Terminal.Outcome), `"failed"`) {
		t.Fatalf("panicking turn was not converted to failed terminal outcome: %+v", panicState)
	}
	if panicBridge.terminateCalls.Load() == 0 {
		t.Fatal("panicking turn did not terminate and reclaim its process scope")
	}
	if panicBridge.stdoutReading.Load() != 0 || panicBridge.stderrReading.Load() != 0 || panicBridge.stdinWriting.Load() != 0 {
		t.Fatalf("panicking turn leaked active I/O goroutines: stdout=%d stderr=%d stdin=%d",
			panicBridge.stdoutReading.Load(), panicBridge.stderrReading.Load(), panicBridge.stdinWriting.Load())
	}
	goodState := turnGood.Snapshot()
	if goodState.Terminal == nil || !strings.Contains(string(goodState.Terminal.Outcome), `"completed"`) {
		t.Fatalf("concurrent good turn was impacted by observer panic: %+v", goodState)
	}
}

// Verifies one-shot host calls (ListModels, Probe, Inventory) close pipes, terminate the process,
// and wait for stdout/stderr reader goroutines to exit BEFORE returning on ctx cancellation.
func TestOneShotCancellationJoinsAllReaderGoroutinesBeforeReturn(t *testing.T) {
	cases := []struct {
		name string
		call func(context.Context, LocalRuntimeHost, string) error
	}{
		{name: "ListModels", call: func(ctx context.Context, h LocalRuntimeHost, cwd string) error {
			_, err := h.ListModels(ctx, "claude", cwd)
			return err
		}},
		{name: "Probe", call: func(ctx context.Context, h LocalRuntimeHost, _ string) error {
			_, err := h.Probe(ctx, "claude")
			return err
		}},
		{name: "Inventory", call: func(ctx context.Context, h LocalRuntimeHost, cwd string) error {
			_, err := h.Inventory(ctx, "claude", cwd, "skills")
			return err
		}},
	}
	for _, tc := range cases {
		for _, first := range []string{"stdout", "stderr"} {
			t.Run(tc.name+"/"+first+"First", func(t *testing.T) {
				synctest.Test(t, func(t *testing.T) {
					cwd := t.TempDir()
					bridge := newTrackedBridge(t)
					bridge.stdoutRelease, bridge.stderrRelease = make(chan struct{}), make(chan struct{})
					a, b := bridge.stdoutRelease, bridge.stderrRelease
					if first == "stderr" {
						a, b = b, a
					}
					releaseFirst := sync.OnceFunc(func() { close(a) })
					releaseLast := sync.OnceFunc(func() { close(b) })
					defer releaseFirst()
					defer releaseLast()
					sup := &routedSupervisor{fallback: bridge}
					h, err := New(sup, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
					if err != nil {
						t.Fatal(err)
					}
					ctx, cancel := context.WithCancel(t.Context())
					defer cancel()
					done := make(chan error, 1)
					go func() { done <- tc.call(ctx, h, cwd) }()
					synctest.Wait()
					if bridge.stdoutReading.Load() != 1 || bridge.stderrReading.Load() != 1 {
						t.Fatal("both pipe reads must be blocked before cancellation")
					}
					cancel()
					synctest.Wait()
					releaseFirst()
					synctest.Wait()
					if len(done) != 0 || bridge.stdoutReading.Load()+bridge.stderrReading.Load() != 1 {
						t.Fatal("call must wait for the last reader")
					}
					releaseLast()
					synctest.Wait()
					if len(done) != 1 {
						t.Fatal("call did not return after both readers exited")
					}
					if err := <-done; !errors.Is(err, context.Canceled) {
						t.Fatalf("expected Canceled, got %v", err)
					}
					if n := bridge.terminateCalls.Load(); n != 1 {
						t.Fatalf("terminate calls=%d, want 1", n)
					}
					if bridge.stdoutReading.Load() != 0 || bridge.stderrReading.Load() != 0 {
						t.Fatalf("one-shot returned while reader goroutines were still active: stdout=%d stderr=%d",
							bridge.stdoutReading.Load(), bridge.stderrReading.Load())
					}
				})
			})
		}
	}
}

func TestHostReservationReleasedAfterLaunchPanic(t *testing.T) {
	cwd := t.TempDir()
	route := Route{uuid.New(), uuid.New()}
	id := nextTestID()
	start := startRequest(id, cwd, route, time.Now(), false)
	var h *host
	var reserved bool
	attempts := 0
	runtimeHost, err := New(new(fakeSupervisor), filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string {
		attempts++
		reserved = h.turns[id] != nil
		panic("fixture path lookup failed")
	})
	if err != nil {
		t.Fatal(err)
	}
	h = runtimeHost.(*host)
	s := startTestService(t, h, 1)
	if got := s.Control(t.Context(), route, start, true); got.State != accepted || got.ErrorCode != "" {
		t.Fatalf("start: %v", got)
	}
	s.work.Wait()
	if !reserved {
		t.Fatal("expected host reservation before panic")
	}
	assertTurnReleased(t, h, id)
	got := s.Control(t.Context(), route, start, true)
	s.work.Wait()
	if attempts != 1 || got.ErrorCode != "" || got.State != logicalEnd || !strings.Contains(got.Terminal.GetEventJson(), "runtime_exited") || got.Exit == nil || got.Exit.Confirmed {
		t.Fatalf("attempts=%d replay=%v", attempts, got)
	}
}

type panickingHost struct {
	*startTestHost
	panicStart atomic.Bool
	panicProbe string
}

func (h *panickingHost) StartTurn(ctx context.Context, plan Plan, observe func(Event)) (*Turn, error) {
	if h.panicStart.Load() {
		panic("launcher host panic")
	}
	return h.startTestHost.StartTurn(ctx, plan, observe)
}

func (h *panickingHost) Probe(ctx context.Context, runtime string) (ProbeResult, error) {
	if runtime == h.panicProbe {
		panic("probe host panic")
	}
	return h.startTestHost.Probe(ctx, runtime)
}

// Verifies async panic in Service.launch and Service.probe is isolated to that operation without crashing.
func TestServiceLaunchAndProbePanicIsolation(t *testing.T) {
	ph := &panickingHost{startTestHost: &startTestHost{}, panicProbe: "claude"}
	ph.panicStart.Store(true)
	service, err := NewService(t.Context(), ph, t.TempDir(), "127.0.0.1:1", new(executionipc.Registry), nil, func() int { return 1 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		service.StopAdmission()
		service.Wait()
	}()

	// 1. Probe with one panicking runtime must still return results for other runtimes.
	probeRes := service.Control(t.Context(), Route{Instance: uuid.New(), Generation: uuid.New()}, &p.LocalTurnControl{
		RequestId: "probe-panic",
		Action:    &p.LocalTurnControl_Probe{Probe: &p.LocalRuntimeProbe{Runtimes: []string{"claude", "codex"}}},
	}, false)
	if len(probeRes.Capabilities) != 2 || !probeRes.Capabilities[0].GetProbeFailed() || probeRes.Capabilities[1].GetProbeFailed() {
		t.Fatalf("probe did not isolate panicking runtime: %+v", probeRes.Capabilities)
	}

	// 2. StartTurn panic inside Service.launch must settle the turn and release the concurrency slot.
	route := Route{Instance: uuid.New(), Generation: uuid.New()}
	runID := nextTestID()
	auth := &p.LocalLaunchAuthorization{
		ExecutionId:      nextTestID(),
		ControlId:        nextTestID(),
		DaemonInstanceId: route.Instance,
		RouteGeneration:  route.Generation,
		IssuedAtMillis:   time.Now().UnixMilli(),
	}
	startRes := service.Control(t.Context(), route, &p.LocalTurnControl{
		RunId:     proto.Int64(runID),
		RequestId: "start-panic",
		Action: &p.LocalTurnControl_Start{Start: &p.LocalTurnStart{
			Authorization: auth,
			Plan:          &p.LocalTurnPlan{Runtime: "codex", Cwd: t.TempDir(), Input: "hello"},
		}},
	}, true)
	if startRes.ErrorCode != "" {
		t.Fatalf("start admission failed: %+v", startRes)
	}
	// Wait for the panicked launch goroutine to finish and release the concurrency slot.
	service.work.Wait()
	service.mu.Lock()
	liveCount := len(service.live)
	rec := service.records[runID]
	service.mu.Unlock()
	if liveCount != 0 || rec == nil || rec.Terminal == nil {
		t.Fatalf("panicked launch leaked live slot or missed terminal: live=%d rec=%+v", liveCount, rec)
	}
}

// Verifies oversized newline-terminated single line (>8 MiB + \n) fails only that turn and reclaims scope,
// and oversized one-shot responses close pipes, terminate, and join all reader goroutines before returning.
func TestOversizedSingleLineAndOneShotReclaimScopeAndJoinGoroutines(t *testing.T) {
	t.Run("turn oversized single line with newline", func(t *testing.T) {
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		defer cancel()
		cwd := t.TempDir()
		bridge := newTrackedBridge(t)
		sup := &routedSupervisor{fallback: bridge}
		h, err := New(sup, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
		if err != nil {
			t.Fatal(err)
		}
		turn, err := h.StartTurn(ctx, Plan{RunID: nextTestID(), Runtime: "claude", Cwd: cwd, Input: "long", IPCAddr: "127.0.0.1:1", ExecutionHandle: "handle-long"}, nil)
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			chunk := []byte(strings.Repeat("a", 64<<10))
			for written := 0; written < 9<<20; written += len(chunk) {
				if _, err := bridge.toHost.Write(chunk); err != nil {
					return
				}
			}
			_, _ = bridge.toHost.Write([]byte("\n"))
		}()
		awaitSignal(t, ctx, turn.ExitDone())
		state := turn.Snapshot()
		if state.Terminal == nil || !strings.Contains(string(state.Terminal.Outcome), `"local_protocol_error"`) {
			t.Fatalf("oversized line turn terminal=%+v, want local_protocol_error", state.Terminal)
		}
		if bridge.terminateCalls.Load() == 0 {
			t.Fatal("oversized single line turn did not terminate its process scope")
		}
		if bridge.stdoutReading.Load() != 0 || bridge.stderrReading.Load() != 0 || bridge.stdinWriting.Load() != 0 {
			t.Fatalf("oversized single line turn leaked I/O goroutines: stdout=%d stderr=%d stdin=%d",
				bridge.stdoutReading.Load(), bridge.stderrReading.Load(), bridge.stdinWriting.Load())
		}
	})

	t.Run("one-shot oversized response joins goroutines", func(t *testing.T) {
		cwd := t.TempDir()
		bridge := newTrackedBridge(t)
		sup := &routedSupervisor{fallback: bridge}
		h, err := New(sup, filepath.Join(cwd, "node"), filepath.Join(cwd, "bridge.mjs"), cwd, func() string { return "" })
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			chunk := []byte(strings.Repeat("z", 4096))
			for written := 0; written < 16*1024; written += len(chunk) {
				if _, err := bridge.toHost.Write(chunk); err != nil {
					return
				}
			}
		}()
		if _, err := h.Probe(t.Context(), "claude"); err == nil || !strings.Contains(err.Error(), "oversized") {
			t.Fatalf("expected oversized probe error, got %v", err)
		}
		if bridge.terminateCalls.Load() == 0 {
			t.Fatal("oversized probe did not terminate process")
		}
		if bridge.stdoutReading.Load() != 0 || bridge.stderrReading.Load() != 0 {
			t.Fatalf("oversized probe leaked reader goroutines: stdout=%d stderr=%d",
				bridge.stdoutReading.Load(), bridge.stderrReading.Load())
		}
	})
}
