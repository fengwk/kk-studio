package lsp

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// Rejects a stopped request promptly without abandoning managed cleanup.
func TestProtocol_StopExitBarrier(t *testing.T) {
	gate := make(chan struct{})
	supervisor := &fakeSupervisor{blockMethod: "slow/request", terminateGate: gate}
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
	go func() { stop <- client.Stop(10 * time.Millisecond) }()
	select {
	case err := <-request:
		if err == nil || err.Error() != "LSP client stopped" {
			t.Fatalf("request error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("stopped request did not settle")
	}
	select {
	case err := <-stop:
		t.Fatalf("stop returned before managed termination completed: %v", err)
	default:
	}
	close(gate)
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
	gate := make(chan struct{})
	terminateErr := errors.New("termination unavailable")
	supervisor := &fakeSupervisor{blockMethod: "slow/request", terminateGate: gate, terminateErr: terminateErr}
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
	supervisor.process.exitOnce.Do(func() { supervisor.process.done <- native.ProcessExit{Code: intPointer(13)} })
	select {
	case <-client.exitSignal:
	case <-time.After(time.Second):
		t.Fatal("process exit was not observed")
	}
	if err := <-request; err == nil {
		t.Fatal("expected process exit error")
	}
	stop := make(chan error, 1)
	go func() { stop <- client.Stop(time.Second) }()
	stopDeadline := time.After(time.Second)
	for supervisor.process.terminates.Load() == 0 {
		select {
		case <-time.After(time.Millisecond):
		case <-stopDeadline:
			t.Fatal("managed stop did not start")
		}
	}
	close(gate)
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
