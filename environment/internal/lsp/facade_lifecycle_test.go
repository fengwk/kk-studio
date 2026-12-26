package lsp

import (
	"context"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// Keeps an acquired generation alive until its calls release it.
func TestFacade_GenerationSwap(t *testing.T) {
	facade := NewFacade(&fakeSupervisor{}, PoolOptions{})
	prepared, err := facade.Prepare([]config.LSPServerConfig{{ID: "go", Command: []string{"missing"}, Extensions: []string{".go"}}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = prepared.Publish(); err != nil {
		t.Fatal(err)
	}
	old := facade.current
	_, release := old.acquire()
	disabled, err := facade.Prepare(nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = disabled.Publish(); err != nil {
		t.Fatal(err)
	}
	if old.service.Pool.closing {
		t.Fatal("old generation closed while a call was still acquired")
	}
	if got := facade.Support("/tmp/a.go"); got.Supported || got.Available || got.Language != nil {
		t.Fatalf("disabled support = %#v", got)
	}
	facade.FileChanged("/tmp/a.go")
	if facade.current.service != nil {
		t.Fatal("disabled facade retained a service generation")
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
	if err = facade.Close(); err != nil {
		t.Fatal(err)
	}
}

// Verifies publish swaps subsequent generation acquisitions while an old lease stays alive.
func TestFacade_PublishRoutesGenerations(t *testing.T) {
	facade := NewFacade(&fakeSupervisor{}, PoolOptions{})
	first, err := facade.Prepare([]config.LSPServerConfig{{ID: "go", Command: []string{"missing-go"}, Extensions: []string{".go"}}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := first.Publish(); err != nil {
		t.Fatal(err)
	}
	old := facade.current
	oldLease, releaseOld := old.acquire()
	if oldLease != old.service || oldLease == nil {
		t.Fatal("old generation did not provide its service")
	}
	second, err := facade.Prepare([]config.LSPServerConfig{{ID: "java", Command: []string{"missing-java"}, Extensions: []string{".java"}}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := second.Publish(); err != nil {
		t.Fatal(err)
	}
	if facade.current == old || facade.current.service == old.service {
		t.Fatal("publish did not install a new service generation")
	}
	if _, ok := facade.current.service.Discovery.Server("file.java"); !ok {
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
	if err := facade.Close(); err != nil {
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
	facade := NewFacade(supervisor, PoolOptions{ShutdownGrace: time.Millisecond})
	if err := publishServers(t, facade, []config.LSPServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
		t.Fatal(err)
	}
	if _, err := facade.Query(t.Context(), executionipc.LSPWorkspaceSymbols, []string{source, "main"}); err != nil {
		t.Fatal(err)
	}
	old := facade.current
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	result := make(chan error, 1)
	go func() {
		_, err := facade.Query(ctx, executionipc.LSPGotoDefinition, []string{source, "1"})
		result <- err
	}()
	waitForFakeRequest(t, supervisor.process, "textDocument/definition")
	if err := publishServers(t, facade, nil); err != nil {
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

// Validates prepared-generation retirement and rejects duplicate configurations.
func TestFacade_PreparedGenerationLifecycle(t *testing.T) {
	var nilGeneration *PreparedGeneration
	if err := nilGeneration.Publish(); err == nil || err.Error() != "invalid LSP generation" {
		t.Fatalf("nil generation publish error = %v", err)
	}
	if err := nilGeneration.Retire(); err != nil {
		t.Fatalf("nil generation retire error = %v", err)
	}

	facade := NewFacade(&fakeSupervisor{}, PoolOptions{})
	if err := publishServers(t, facade, []config.LSPServerConfig{{ID: "same", Command: []string{"a"}}, {ID: "same", Command: []string{"b"}}}); err == nil || err.Error() != "duplicate lsp server id: same" {
		t.Fatalf("duplicate configuration error = %v", err)
	}
	prepared, err := facade.Prepare(nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	if err = prepared.Retire(); err != nil {
		t.Fatal(err)
	}
	if err = facade.Close(); err != nil {
		t.Fatal(err)
	}
}
