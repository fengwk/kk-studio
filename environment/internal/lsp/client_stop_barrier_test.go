package lsp

import (
	"context"
	"errors"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// Rejects a stopped request promptly without abandoning managed cleanup.
func TestProtocol_StopExitBarrier(t *testing.T) {
	synctest.Test(t, testStopExitBarrier)
}

func testStopExitBarrier(t *testing.T) {
	gate := make(chan struct{})
	release := sync.OnceFunc(func() { close(gate) })
	supervisor := &fakeSupervisor{blockMethod: "slow/request", terminateGate: gate}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Stop(time.Second)
	defer release()
	if err := client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	request := make(chan error, 1)
	go func() {
		request <- client.Call(context.Background(), "slow/request", map[string]any{}, nil)
	}()
	waitForFakeRequest(t, supervisor.process, "slow/request")
	stop := make(chan error, 1)
	go func() { stop <- client.Stop(10 * time.Millisecond) }()
	select {
	case err := <-request:
		if err == nil || err.Error() != "LSP client stopped" {
			t.Fatalf("request error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("stopped request did not settle")
	}
	// A request woken by Stop may not resume until after the server exits.
	synctest.Wait()
	select {
	case <-client.exitSignal:
	default:
		t.Fatal("server exit was not observed during stop")
	}
	if got := supervisor.process.terminates.Load(); got != 1 {
		t.Fatalf("managed termination calls = %d, want 1", got)
	}
	if err := client.exitFailure(t.Context()); err == nil || err.Error() != "LSP client stopped" {
		t.Errorf("late request failure after explicit stop = %v", err)
	}
	select {
	case err := <-stop:
		t.Fatalf("stop returned before managed termination completed: %v", err)
	default:
	}
	release()
	if err := <-stop; err != nil {
		t.Fatal(err)
	}
}

// An externally exited server must finish managed cleanup before a replacement starts.
func TestPool_ExitedServerRetirement(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	gate := make(chan struct{})
	supervisor.terminateGate = gate
	first, err := pool.Lease(t.Context(), file)
	if err != nil {
		t.Fatal(err)
	}
	process := supervisor.process
	first.Release()
	process.exitOnce.Do(func() { process.done <- native.ProcessExit{Code: intPointer(12)} })
	select {
	case <-first.Client.exitSignal:
	case <-time.After(time.Second):
		t.Fatal("process exit was not observed")
	}
	deadline := time.After(time.Second)
	for process.terminates.Load() == 0 {
		select {
		case <-time.After(time.Millisecond):
		case <-deadline:
			t.Fatal("managed cleanup did not begin")
		}
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	if _, err := pool.Lease(ctx, file); !errors.Is(err, context.DeadlineExceeded) || supervisor.starts != 1 {
		t.Fatalf("lease during cleanup error=%v starts=%d", err, supervisor.starts)
	}
	close(gate)
	next, err := pool.Lease(t.Context(), file)
	if err != nil {
		t.Fatal(err)
	}
	defer next.Release()
	if next.Client == first.Client || process.terminates.Load() != 1 || supervisor.starts != 2 {
		t.Fatalf("starts=%d old terminations=%d", supervisor.starts, process.terminates.Load())
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Shares the failed termination result without retrying the stop.
func TestProtocol_StopFailureNoRetry(t *testing.T) {
	synctest.Test(t, testStopFailureNoRetry)
}

func testStopFailureNoRetry(t *testing.T) {
	gate := make(chan struct{})
	release := sync.OnceFunc(func() { close(gate) })
	terminateErr := errors.New("termination unavailable")
	supervisor := &fakeSupervisor{blockMethod: "slow/request", terminateGate: gate, terminateErr: terminateErr}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Stop(time.Second)
	defer release()
	if err := client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	requests := make(chan error, 2)
	for range 2 {
		go func() {
			requests <- client.Call(t.Context(), "slow/request", map[string]any{}, nil)
		}()
		waitForFakeRequest(t, supervisor.process, "slow/request")
	}
	// Both calls must be waiting for the same process exit before it is published.
	synctest.Wait()
	supervisor.process.exitOnce.Do(func() { supervisor.process.done <- native.ProcessExit{Code: intPointer(13)} })
	select {
	case <-client.exitSignal:
	case <-time.After(time.Second):
		t.Fatal("process exit was not observed")
	}
	stop := make(chan error, 1)
	go func() { stop <- client.Stop(time.Second) }()
	synctest.Wait()
	if supervisor.process.terminates.Load() != 1 {
		t.Fatal("managed stop did not start exactly once")
	}
	const want = "LSP server 'fake' exited (exit code 13)"
	for range 2 {
		select {
		case err := <-requests:
			if err == nil || err.Error() != want {
				t.Errorf("request after external exit = %v, want %q", err, want)
			}
		case <-time.After(time.Second):
			t.Fatal("request did not observe external exit")
		}
	}
	if err := client.exitFailure(t.Context()); err == nil || err.Error() != want {
		t.Errorf("late request failure after external exit = %v, want %q", err, want)
	}
	select {
	case err := <-stop:
		t.Fatalf("stop returned before managed termination completed: %v", err)
	default:
	}
	release()
	first := <-stop
	second := client.Stop(time.Second)
	if first == nil || first != second || !errors.Is(first, terminateErr) || supervisor.process.terminates.Load() != 1 {
		t.Fatalf("stop errors=%v,%v terminations=%d", first, second, supervisor.process.terminates.Load())
	}
}

// Verifies explicit stop can observe an exit report without waiting on its own stop scope.
func TestProtocol_StopDoesNotSelfWait(t *testing.T) {
	exitSeen := make(chan struct{}, 1)
	allowExit := make(chan struct{})
	supervisor := &fakeSupervisor{blockMethod: "slow/request", exitBlocks: true, exitSeen: exitSeen, allowProcessExit: allowExit}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	request := make(chan error, 1)
	go func() {
		request <- client.Call(context.Background(), "slow/request", map[string]any{}, nil)
	}()
	waitForFakeRequest(t, supervisor.process, "slow/request")
	stop := make(chan error, 1)
	go func() { stop <- client.Stop(time.Second) }()
	select {
	case <-exitSeen:
	case <-time.After(time.Second):
		t.Fatal("server did not observe exit")
	}
	supervisor.process.exitOnce.Do(func() { supervisor.process.done <- native.ProcessExit{Code: intPointer(0)} })
	select {
	case err := <-stop:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("stop self-waited after observing exit")
	}
	close(allowExit)
	select {
	case <-request:
	case <-time.After(time.Second):
		t.Fatal("request did not observe process exit")
	}
	if err := client.Stop(time.Second); err != nil {
		t.Fatal(err)
	}
}
