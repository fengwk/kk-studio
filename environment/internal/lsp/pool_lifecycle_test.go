package lsp

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// Protect structured keys and default initialization timeout.
func TestPool_StructuredKeyAndDefaults(t *testing.T) {
	first := ServerConfig{ID: "a|b", Command: []string{"x", "y"}, Extensions: []string{".go"}}
	second := ServerConfig{ID: "a", Command: []string{"b|x", "y"}, Extensions: []string{".go"}}
	if poolKey("root", first) == poolKey("root", second) {
		t.Fatal("distinct configuration tuples collided")
	}
	copyOfFirst := cloneServer(first)
	if poolKey("root", first) != poolKey("root", copyOfFirst) {
		t.Fatal("identical configuration tuples produced different keys")
	}
	withEnvironment := ServerConfig{ID: "server", Command: []string{"server"}, Env: map[string]string{"A": "one"}}
	changedEnvironment := ServerConfig{ID: "server", Command: []string{"server"}, Env: map[string]string{"A": "two"}}
	if poolKey("root", withEnvironment) == poolKey("root", changedEnvironment) {
		t.Fatal("pool key ignored changed server environment")
	}
	pool := NewPool(&Discovery{}, &fakeSupervisor{}, PoolOptions{})
	if pool.options.InitializeTimeout != 180*time.Second || pool.options.IdleTimeout != 5*time.Minute || pool.options.ShutdownGrace != time.Second {
		t.Fatalf("pool defaults = %#v", pool.options)
	}
}

func testPool(t *testing.T, options PoolOptions) (*Pool, *fakeSupervisor, string) {
	t.Helper()
	root := t.TempDir()
	executable := filepath.Join(root, "fake-lsp")
	if err := os.WriteFile(executable, []byte("fake"), 0700); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(root, "source.go")
	if err := os.WriteFile(file, []byte("package source\n"), 0600); err != nil {
		t.Fatal(err)
	}
	discovery, err := NewDiscovery([]ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}, ResolverOptions{})
	if err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	return NewPool(discovery, supervisor, options), supervisor, file
}

// Coalesces simultaneous leases while a process launch is held open.
func TestPool_CoalescesBoot(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	supervisor.startEntered = make(chan struct{}, 1)
	supervisor.startGate = make(chan struct{})
	const callers = 4
	type result struct {
		lease *Lease
		err   error
	}
	results := make(chan result, callers)
	for i := 0; i < callers; i++ {
		go func() {
			lease, err := pool.Lease(context.Background(), file)
			results <- result{lease: lease, err: err}
		}()
	}
	select {
	case <-supervisor.startEntered:
	case <-time.After(time.Second):
		t.Fatal("launch did not start")
	}
	server, _ := pool.discovery.RequireServer(file)
	root, _ := pool.discovery.WorkspaceRoot(server, file)
	key := poolKey(root, server)
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		pool.mu.Lock()
		boot := pool.boots[key]
		waiters := 0
		if boot != nil {
			waiters = boot.waiters
		}
		pool.mu.Unlock()
		if waiters == callers {
			break
		}
		time.Sleep(time.Millisecond)
	}
	pool.mu.Lock()
	boot := pool.boots[key]
	waiters := 0
	if boot != nil {
		waiters = boot.waiters
	}
	pool.mu.Unlock()
	if waiters != callers {
		close(supervisor.startGate)
		t.Fatal("all leases did not join the same boot")
	}
	close(supervisor.startGate)
	leases := make([]*Lease, 0, callers)
	for i := 0; i < callers; i++ {
		got := <-results
		if got.err != nil {
			t.Fatal(got.err)
		}
		leases = append(leases, got.lease)
	}
	for _, lease := range leases {
		if lease.Client != leases[0].Client {
			t.Fatal("concurrent leases received different clients")
		}
		lease.Release()
	}
	if supervisor.starts != 1 {
		t.Fatalf("started %d clients, want one", supervisor.starts)
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Ignores an earlier idle callback after the client is borrowed and returned again.
func TestPool_StaleIdleCallback(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	t.Cleanup(func() {
		if err := pool.Close(); err != nil {
			t.Error(err)
		}
	})
	first, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	first.Release()
	staleGeneration := first.entry.idleGeneration

	second, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	// The old callback may already be runnable when a lease takes the client.
	pool.retire(first.entry, staleGeneration)
	if !second.Client.IsAlive() || supervisor.process.terminates.Load() != 0 {
		t.Fatal("stale idle callback stopped a borrowed client")
	}
	second.Release()
	if second.entry != first.entry {
		t.Fatal("second lease did not reuse the first entry")
	}

	// Run the old callback's retirement attempt only after the second release.
	pool.retire(first.entry, staleGeneration)
	pool.mu.Lock()
	current := pool.entries[first.entry.key]
	pool.mu.Unlock()
	if current != first.entry || !first.Client.IsAlive() || supervisor.process.terminates.Load() != 0 {
		t.Fatal("stale idle callback retired the returned client")
	}
}

func TestPool_RetiresBootNeverBorrowed(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: 10 * time.Millisecond, ShutdownGrace: time.Millisecond})
	supervisor.exitBlocks = true
	t.Cleanup(func() {
		if err := pool.Close(); err != nil {
			t.Error(err)
		}
	})
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	server, err := pool.discovery.RequireServer(file)
	if err != nil {
		t.Fatal(err)
	}
	server, executable, err := pool.resolveServer(ctx, server)
	if err != nil {
		t.Fatal(err)
	}
	root, err := pool.discovery.WorkspaceRoot(server, file)
	if err != nil {
		t.Fatal(err)
	}
	key := poolKey(root, server)
	// Hold the waiter outside awaitBoot until the real boot has published the entry.
	bootCtx, cancelBoot := context.WithCancel(ctx)
	defer cancelBoot()
	b := &boot{serverID: server.ID, done: make(chan struct{}), cancel: cancelBoot, waiters: 1}
	pool.boots[key] = b
	pool.start(bootCtx, key, server, root, executable, b)
	if b.err != nil {
		t.Fatal(b.err)
	}
	waitCtx, cancelWait := context.WithCancel(ctx)
	cancelWait()
	if lease, retry, err := pool.awaitBoot(waitCtx, key, b); lease != nil || retry || !errors.Is(err, context.Canceled) {
		t.Fatalf("abandoned boot lease=%v retry=%t err=%v", lease, retry, err)
	}
	select {
	case <-b.client.exitSignal:
	case <-ctx.Done():
		t.Fatal("unused boot did not retire without a lease release")
	}
	if pool.ActiveClientCount() != 0 || supervisor.process.terminates.Load() != 1 {
		t.Fatalf("active=%d terminations=%d", pool.ActiveClientCount(), supervisor.process.terminates.Load())
	}
}

// Evicts only an idle client and terminates its managed process.
func TestPool_IdleEviction(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: 10 * time.Millisecond, ShutdownGrace: 10 * time.Millisecond})
	lease, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	lease.Release()
	deadline := time.Now().Add(time.Second)
	for (pool.ActiveClientCount() != 0 || supervisor.process.terminates.Load() == 0) && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if pool.ActiveClientCount() != 0 || supervisor.process.terminates.Load() != 1 {
		t.Fatalf("active clients=%d terminations=%d", pool.ActiveClientCount(), supervisor.process.terminates.Load())
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Report cleanup errors with an aggregate cause.
func TestPool_CloseReportsCleanupFailure(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	lease, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	lease.Release()
	cleanupErr := errors.New("managed termination failed")
	supervisor.process.terminateErr = cleanupErr
	first := pool.Close()
	var cleanup *LspCleanupError
	var aggregate *LspAggregateError
	if !errors.As(first, &cleanup) || cleanup.Error() != "LSP client pool failed to release all resources (1 cleanup failure(s))" || !errors.As(first, &aggregate) || aggregate.Error() != "LSP client pool cleanup failures" || !errors.Is(first, cleanupErr) {
		t.Fatalf("close error = %#v", first)
	}
	if second := pool.Close(); second != first {
		t.Fatalf("repeated close changed result: first=%p second=%p", first, second)
	}
}

// Preserves other waiters when one caller times out during a shared boot.
func TestPool_IndependentWaiters(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	supervisor.startEntered = make(chan struct{}, 1)
	supervisor.startGate = make(chan struct{})
	firstCtx, cancelFirst := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancelFirst()

	firstResult := make(chan error, 1)
	secondResult := make(chan *Lease, 1)
	go func() {
		_, err := pool.Lease(firstCtx, file)
		firstResult <- err
	}()
	select {
	case <-supervisor.startEntered:
	case <-time.After(time.Second):
		t.Fatal("startup did not reach supervisor")
	}
	go func() { lease, _ := pool.Lease(context.Background(), file); secondResult <- lease }()
	server, _ := pool.discovery.RequireServer(file)
	root, _ := pool.discovery.WorkspaceRoot(server, file)
	key := poolKey(root, server)
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		pool.mu.Lock()
		waiters := pool.boots[key].waiters
		pool.mu.Unlock()
		if waiters == 2 {
			break
		}
		time.Sleep(time.Millisecond)
	}
	select {
	case err := <-firstResult:
		var timeout *LspTimeoutError
		if !errors.As(err, &timeout) || err.Error() != "Operation timed out" {
			t.Fatalf("timed out waiter error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("timed out waiter waited for startup")
	}
	close(supervisor.startGate)
	var lease *Lease
	select {
	case lease = <-secondResult:
	case <-time.After(2 * time.Second):
		t.Fatal("remaining waiter did not receive its client")
	}
	if lease == nil {
		t.Fatal("remaining waiter received no lease")
	}
	lease.Release()
	if supervisor.starts != 1 {
		t.Fatalf("starts=%d", supervisor.starts)
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Cancels a shared boot after its last waiter exits and waits for its cleanup result.
func TestPool_LastWaiterCancelsBoot(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{InitializeTimeout: time.Second, ShutdownGrace: time.Second})
	supervisor.startEntered = make(chan struct{}, 1)
	supervisor.startGate = make(chan struct{})
	ctx, cancel := context.WithCancel(context.Background())

	result := make(chan error, 1)
	go func() {
		_, err := pool.Lease(ctx, file)
		result <- err
	}()
	select {
	case <-supervisor.startEntered:
	case <-time.After(time.Second):
		t.Fatal("startup did not reach supervisor")
	}
	server, _ := pool.discovery.RequireServer(file)
	root, _ := pool.discovery.WorkspaceRoot(server, file)
	pool.mu.Lock()
	attempt := pool.boots[poolKey(root, server)]
	pool.mu.Unlock()
	cancel()
	select {
	case err := <-result:
		if err == nil || err.Error() != "Operation cancelled" {
			t.Fatalf("cancelled lease error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("last waiter did not return promptly")
	}
	close(supervisor.startGate)
	select {
	case <-attempt.done:
	case <-time.After(2 * time.Second):
		t.Fatal("abandoned boot did not settle")
	}
	if !errors.Is(attempt.err, context.Canceled) {
		t.Fatalf("boot error=%v", attempt.err)
	}
	if supervisor.process.terminates.Load() != 1 {
		t.Fatalf("terminations=%d", supervisor.process.terminates.Load())
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Close a pool while startup is blocked and await cleanup.
func TestPool_CloseDuringBoot(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{InitializeTimeout: 20 * time.Millisecond, ShutdownGrace: time.Second})
	supervisor.startEntered = make(chan struct{}, 1)
	supervisor.startGate = make(chan struct{})

	leaseResult := make(chan error, 1)
	go func() {
		_, err := pool.Lease(context.Background(), file)
		leaseResult <- err
	}()
	select {
	case <-supervisor.startEntered:
	case <-time.After(time.Second):
		t.Fatal("startup did not reach supervisor")
	}
	closed := make(chan error, 1)
	go func() { closed <- pool.Close() }()
	select {
	case err := <-closed:
		t.Fatalf("close returned before held launch: %v", err)
	case <-time.After(10 * time.Millisecond):
	}
	close(supervisor.startGate)
	select {
	case err := <-leaseResult:
		if err == nil {
			t.Fatal("lease unexpectedly succeeded after close")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("lease did not settle after startup cleanup")
	}
	select {
	case err := <-closed:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("pool close did not wait for startup cleanup")
	}
	if supervisor.process.terminates.Load() != 1 {
		t.Fatalf("terminations=%d", supervisor.process.terminates.Load())
	}
}

// Clean up an initialization failure and return it to the lease.
func TestPool_InitializeFailureCleanup(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{InitializeTimeout: 20 * time.Millisecond, ShutdownGrace: time.Second})
	supervisor.blockMethod = "initialize"

	_, err := pool.Lease(context.Background(), file)
	var bootstrap *LspBootstrapError
	if !errors.As(err, &bootstrap) || !bootstrap.Converged || supervisor.process.terminates.Load() != 1 {
		t.Fatalf("lease error=%v terminations=%d", err, supervisor.process.terminates.Load())
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Keep a key isolated when initialize and cleanup both fail.
func TestPool_InitializeCleanupFailure(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{InitializeTimeout: 20 * time.Millisecond, ShutdownGrace: time.Second})
	cleanupErr := errors.New("managed process cleanup failed")
	supervisor.blockMethod = "initialize"
	supervisor.terminateErr = cleanupErr

	_, firstErr := pool.Lease(context.Background(), file)
	var bootstrap *LspBootstrapError
	var aggregate *LspAggregateError
	if !errors.As(firstErr, &bootstrap) || bootstrap.Converged || bootstrap.Error() != "LSP client startup failed and cleanup failed" || !errors.As(firstErr, &aggregate) || aggregate.Error() != "LSP client startup failed and cleanup failed" || len(aggregate.Errors) != 2 || !errors.Is(firstErr, cleanupErr) {
		t.Fatalf("initialize cleanup error=%v ", firstErr)
	}
	_, secondErr := pool.Lease(context.Background(), file)
	if secondErr != firstErr || supervisor.starts != 1 {
		t.Fatalf("second error=%v starts=%d ", secondErr, supervisor.starts)
	}
	closeErr := pool.Close()
	var cleanup *LspCleanupError
	if !errors.As(closeErr, &cleanup) || !errors.Is(closeErr, cleanupErr) {
		t.Fatalf("pool close error=%v", closeErr)
	}
}

// Verifies a converged process-start failure can be retried.
func TestPool_ConvergedRetry(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	spawnErr := errors.New("spawn rejected")
	supervisor.startErr = spawnErr

	_, firstErr := pool.Lease(context.Background(), file)
	var bootstrap *LspBootstrapError
	if !errors.As(firstErr, &bootstrap) || !bootstrap.Converged || !errors.Is(firstErr, spawnErr) {
		t.Fatalf("first lease error=%v ", firstErr)
	}
	supervisor.startErr = nil
	lease, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	lease.Release()
	if supervisor.starts != 2 {
		t.Fatalf("start attempts = %d, want 2", supervisor.starts)
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// Retains an unconverged failure without starting a replacement.
func TestPool_UnconvergedIsolation(t *testing.T) {
	pool, supervisor, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	supervisor.startErr = native.ErrScopeNotConverged

	_, firstErr := pool.Lease(context.Background(), file)
	var bootstrap *LspBootstrapError
	if !errors.As(firstErr, &bootstrap) || bootstrap.Converged {
		t.Fatalf("first lease error=%v ", firstErr)
	}
	_, secondErr := pool.Lease(context.Background(), file)
	if secondErr != firstErr || supervisor.starts != 1 {
		t.Fatalf("second error=%v starts=%d ", secondErr, supervisor.starts)
	}
	if err := pool.Close(); err == nil {
		t.Fatal("close hid the unresolved start failure")
	}
}

// Rejects an already-cancelled lease without increasing its in-flight count.
func TestPool_PreAbortedWarmLease(t *testing.T) {
	pool, _, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	lease, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	lease.Release()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()

	if _, err = pool.Lease(ctx, file); err == nil || err.Error() != "Operation cancelled" {
		t.Fatalf("cancelled lease error = %v", err)
	}
	pool.mu.Lock()
	for _, entry := range pool.entries {
		if entry.inFlight != 0 {
			pool.mu.Unlock()
			t.Fatalf("cancelled lease increased in-flight count to %d", entry.inFlight)
		}
	}
	pool.mu.Unlock()
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
}

// A closed pool must not grant another lease, even after it has been warmed.
func TestPool_RejectsLeaseAfterClose(t *testing.T) {
	pool, _, file := testPool(t, PoolOptions{IdleTimeout: time.Hour})
	lease, err := pool.Lease(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	lease.Release()
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}

	if _, err := pool.Lease(context.Background(), file); err == nil || err.Error() != "LSP service is closed" {
		t.Fatalf("closed lease error=%v ", err)
	}
}
