package lsp

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestPool_CloseCancelsBlockedInitializedNotification(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{ShutdownGrace: time.Millisecond})
	supervisor.blockInitialized = true
	supervisor.startEntered = make(chan struct{}, 1)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	leaseDone := make(chan error, 1)
	go func() {
		_, err := pool.Lease(ctx, file)
		leaseDone <- err
	}()
	select {
	case <-supervisor.startEntered:
	case <-ctx.Done():
		t.Fatal("LSP process was not started")
	}
	process := supervisor.process
	defer process.Terminate(context.Background(), 0)
	select {
	case <-process.stdinWriteEntered:
	case <-ctx.Done():
		t.Fatal("initialized notification did not reach blocked stdin")
	}
	closed := make(chan error, 1)
	go func() { closed <- pool.Close() }()
	select {
	case err := <-closed:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("pool shutdown waited for the blocked initialized notification")
	}
	if err := <-leaseDone; err == nil || process.terminates.Load() != 1 {
		t.Fatalf("lease error=%v terminations=%d", err, process.terminates.Load())
	}
}

// Cancels the boot once both waiters have aborted.
func TestPool_AbortWaitersConverge(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour, ShutdownGrace: 5 * time.Millisecond})
	supervisor.startEntered = make(chan struct{}, 1)
	supervisor.startGate = make(chan struct{})
	cancelCtx, cancel := context.WithCancel(context.Background())
	timeoutCtx, timeoutCancel := context.WithTimeout(context.Background(), time.Second)
	defer timeoutCancel()

	results := make(chan error, 2)
	go func() {
		_, err := pool.Lease(cancelCtx, file)
		results <- err
	}()
	select {
	case <-supervisor.startEntered:
	case <-time.After(time.Second):
		t.Fatal("startup did not enter supervisor")
	}
	go func() {
		_, err := pool.Lease(timeoutCtx, file)
		results <- err
	}()
	server, _ := pool.discovery.RequireServer(file)
	root, _ := pool.discovery.WorkspaceRoot(server, file)
	key := poolKey(root, server)
	waitDeadline := time.After(time.Second)
	var bootAttempt *boot
	for {
		pool.mu.Lock()
		bootAttempt = pool.boots[key]
		joined := bootAttempt != nil && bootAttempt.waiters == 2
		pool.mu.Unlock()
		if joined {
			break
		}
		select {
		case <-waitDeadline:
			t.Fatal("both waiters did not join the shared boot")
		case <-time.After(time.Millisecond):
		}
	}
	cancel()
	if err := <-results; err == nil || err.Error() != "Operation cancelled" {
		t.Fatalf("cancelled waiter error=%v", err)
	}
	select {
	case err := <-results:
		var timeout *LspTimeoutError
		if !errors.As(err, &timeout) || err.Error() != "Operation timed out" {
			t.Fatalf("timed out waiter error=%v", err)
		}
	case <-timeoutCtx.Done():
		err := <-results
		var timeout *LspTimeoutError
		if !errors.As(err, &timeout) || err.Error() != "Operation timed out" {
			t.Fatalf("timed out waiter error=%v", err)
		}
	}
	close(supervisor.startGate)
	deadline := time.After(2 * time.Second)
	select {
	case <-bootAttempt.done:
	case <-deadline:
		t.Fatal("abandoned boot did not settle")
	}
	if !errors.Is(bootAttempt.err, context.Canceled) {
		t.Fatalf("boot error=%v", bootAttempt.err)
	}
	if supervisor.starts != 1 || supervisor.process.terminates.Load() != 1 {
		t.Fatalf("starts=%d terminations=%d", supervisor.starts, supervisor.process.terminates.Load())
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}
