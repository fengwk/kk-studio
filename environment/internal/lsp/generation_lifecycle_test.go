package lsp

import (
	"context"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// Keeps an acquired generation alive until its calls release it.
func TestService_GenerationSwap(t *testing.T) {
	owner := testService(&fakeSupervisor{}, PoolOptions{})
	prepared, err := prepareTestServers(owner, []ServerConfig{{ID: "go", Command: []string{"missing"}, Extensions: []string{".go"}}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	prepared.Publish()
	old := owner.current
	_, release := old.acquire()
	disabled, err := prepareTestServers(owner, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	disabled.Publish()
	if old.service.Pool.closing {
		t.Fatal("old generation closed while a call was still acquired")
	}
	if got := owner.Support("/tmp/a.go"); got.Supported || got.Available || got.Language != nil {
		t.Fatalf("disabled support = %#v", got)
	}
	if owner.current.service != nil {
		t.Fatal("disabled owner retained a service generation")
	}
	release()
	select {
	case <-old.done:
	case <-time.After(time.Second):
		t.Fatal("retired generation did not close after its call finished")
	}
	if old.service.Pool.Close() != nil {
		t.Fatal("repeated close returned an error")
	}
	if err = owner.Close(); err != nil {
		t.Fatal(err)
	}
}

// Verifies publish swaps subsequent generation acquisitions while an old lease stays alive.
func TestService_PublishRoutesGenerations(t *testing.T) {
	owner := testService(&fakeSupervisor{}, PoolOptions{})
	first, err := prepareTestServers(owner, []ServerConfig{{ID: "go", Command: []string{"missing-go"}, Extensions: []string{".go"}}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	first.Publish()
	old := owner.current
	oldLease, releaseOld := old.acquire()
	if oldLease != old.service || oldLease == nil {
		t.Fatal("old generation did not provide its service")
	}
	second, err := prepareTestServers(owner, []ServerConfig{{ID: "java", Command: []string{"missing-java"}, Extensions: []string{".java"}}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	second.Publish()
	if owner.current == old || owner.current.service == old.service {
		t.Fatal("publish did not install a new service generation")
	}
	if _, ok := owner.current.service.Discovery.Server("file.java"); !ok {
		t.Fatal("new service generation did not publish the java server")
	}
	if old.service.Pool.closing {
		t.Fatal("old generation closed while its lease was active")
	}
	releaseOld()
	select {
	case <-old.done:
	case <-time.After(time.Second):
		t.Fatal("old generation was not retired after releasing its lease")
	}
	if err := owner.Close(); err != nil {
		t.Fatal(err)
	}
}

// Cancelling the last query does not wait for retired-generation cleanup.
func TestQuery_CancelDuringGenerationRetirement(t *testing.T) {
	source := filepath.Join(t.TempDir(), "main.go")
	if err := os.WriteFile(source, []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	gate := make(chan struct{})
	openGate := sync.OnceFunc(func() { close(gate) })
	defer openGate()
	supervisor := &fakeSupervisor{blockMethod: "textDocument/definition", terminateGate: gate}
	owner := testService(supervisor, PoolOptions{ShutdownGrace: time.Millisecond})
	if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
		t.Fatal(err)
	}
	if _, err := owner.Query(t.Context(), executionipc.LSPWorkspaceSymbols, []string{source, "main"}); err != nil {
		t.Fatal(err)
	}
	old := owner.current
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	result := make(chan error, 1)
	go func() {
		_, err := owner.Query(ctx, executionipc.LSPGotoDefinition, []string{source, "1"})
		result <- err
	}()
	waitForFakeRequest(t, supervisor.process, "textDocument/definition")
	if err := publishServers(t, owner, nil); err != nil {
		t.Fatal(err)
	}
	cancel()
	select {
	case err := <-result:
		if err == nil || err.Error() != "Operation cancelled" {
			t.Fatalf("query error=%v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("cancelled query blocked on cleanup")
	}
	select {
	case <-old.done:
		t.Fatal("retirement completed before managed cleanup")
	default:
	}
	openGate()
	select {
	case <-old.done:
		if old.closeErr != nil || supervisor.process.terminates.Load() != 1 {
			t.Fatalf("retirement error=%v terminations=%d", old.closeErr, supervisor.process.terminates.Load())
		}
	case <-time.After(time.Second):
		t.Fatal("retirement did not complete")
	}
}

func TestService_CloseCancelsBlockedQueryInRetiredGeneration(t *testing.T) {
	source := filepath.Join(t.TempDir(), "main.go")
	if err := os.WriteFile(source, []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	owner := testService(supervisor, PoolOptions{ShutdownGrace: time.Millisecond})
	if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
		t.Fatal(err)
	}
	args := []string{source, "1"}
	if _, err := owner.Query(t.Context(), executionipc.LSPGotoDefinition, args); err != nil {
		t.Fatal(err)
	}
	process := supervisor.process
	process.blockStdinWrite.Store(true)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	result := make(chan error, 1)
	go func() {
		_, err := owner.Query(ctx, executionipc.LSPGotoDefinition, args)
		result <- err
	}()
	select {
	case <-process.stdinWriteEntered:
	case <-ctx.Done():
		t.Fatal("query did not reach the blocked LSP writer")
	}
	if err := publishServers(t, owner, nil); err != nil {
		t.Fatal(err)
	}
	if process.terminates.Load() != 0 {
		t.Fatal("configuration swap stopped an active generation")
	}
	closed := make(chan error, 1)
	go func() { closed <- owner.Close() }()
	select {
	case err := <-closed:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("close did not cancel the query and stop the retired generation")
	}
	if err := <-result; err == nil || err.Error() != "Operation cancelled" || ctx.Err() != nil {
		t.Fatalf("query error=%v, caller context=%v", err, ctx.Err())
	}
	if got := process.terminates.Load(); got != 1 {
		t.Fatalf("retired process terminations=%d, want 1", got)
	}
}

// Validates prepared-generation retirement and rejects duplicate configurations.
func TestService_PreparedGenerationLifecycle(t *testing.T) {
	owner := testService(&fakeSupervisor{}, PoolOptions{})
	if err := publishServers(t, owner, []ServerConfig{{ID: "same", Command: []string{"a"}}, {ID: "same", Command: []string{"b"}}}); err == nil || err.Error() != "duplicate lsp server id: same" {
		t.Fatalf("duplicate configuration error = %v", err)
	}
	prepared, err := prepareTestServers(owner, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	if err = prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	if err = owner.Close(); err != nil {
		t.Fatal(err)
	}
}
