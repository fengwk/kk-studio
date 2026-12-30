package lsp

import (
	"context"
	"errors"
	"io"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/sourcegraph/jsonrpc2"
)

// Verifies an unexpected JSON-RPC disconnect terminates its supervised process.
func TestClient_TransportFailureTerminatesProcess(t *testing.T) {
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	if err = supervisor.process.stdoutW.Close(); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(time.Second)
	for supervisor.process.terminates.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if got := supervisor.process.terminates.Load(); got != 1 {
		t.Fatalf("transport disconnect caused %d terminations, want 1", got)
	}
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatalf("stop after transport termination = %v", err)
	}
}

// Terminates a process when the JSON-RPC connection disconnects without a codec error.
func TestClient_TransportCloseTerminatesProcess(t *testing.T) {
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	if err = client.conn.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-client.transportDone:
	case <-time.After(time.Second):
		t.Fatal("transport close cleanup did not finish")
	}
	if got := supervisor.process.terminates.Load(); got != 1 {
		t.Fatalf("transport close caused %d terminations, want 1", got)
	}
	if got := client.getTransportFailure(); got == nil || got.Error() == "" {
		t.Fatalf("transport error = %v", got)
	}
	_ = client.Stop(time.Millisecond)
}

// Preserves both transport and process-cleanup failures.
func TestClient_TransportCleanupFailureIsAggregated(t *testing.T) {
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	cleanupErr := errors.New("terminate failed")
	supervisor.process.terminateErr = cleanupErr
	if err = supervisor.process.stdoutW.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-client.transportDone:
	case <-time.After(time.Second):
		t.Fatal("transport cleanup did not finish")
	}
	var transportErr *LspError
	var aggregate *LspAggregateError
	if !errors.As(client.transportErr, &transportErr) || transportErr.Error() != io.EOF.Error() || !errors.As(transportErr.Cause, &aggregate) || aggregate.Error() != "LSP transport failure and cleanup failure" || len(aggregate.Errors) != 2 || !errors.Is(client.transportErr, io.EOF) || !errors.Is(client.transportErr, cleanupErr) {
		t.Fatalf("transport error = %#v", client.transportErr)
	}
	_ = client.Stop(time.Millisecond)
}

// Preserve the exact banner-limit error through the client transport.
func TestClient_BannerLimitErrorIsReported(t *testing.T) {
	supervisor := &fakeSupervisor{blockMethod: "initialize"}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	initializeErr := make(chan error, 1)
	go func() { initializeErr <- client.Initialize(context.Background(), 2*time.Second) }()
	select {
	case method := <-supervisor.process.requests:
		if method != "initialize" {
			t.Fatalf("unexpected request before banner: %q", method)
		}
	case <-time.After(time.Second):
		t.Fatal("initialize request was not sent")
	}
	_, _ = io.WriteString(supervisor.process.stdoutW, strings.Repeat("x", maxBannerBytes+1))
	select {
	case err = <-initializeErr:
	case <-time.After(time.Second):
		t.Fatal("initialize did not fail after the invalid banner")
	}
	want := "LSP server produced more than 8192 bytes of non-protocol output before the first message"
	if err == nil || err.Error() != want {
		t.Fatalf("initialize error = %v, want %q", err, want)
	}
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatalf("stop after banner failure = %v", err)
	}
}

// An EOF reader can run after Wait publishes the exit but before it wakes waiters.
func TestClient_EOFBeforeExitNotification(t *testing.T) {
	client := &Client{server: ServerConfig{ID: "fake"}, exitSignal: make(chan struct{}), transportDone: make(chan struct{})}
	client.recordTransportFailure(io.EOF)
	close(client.transportDone)
	client.externalExit = &native.ProcessExit{Code: intPointer(13)}
	client.exitReported.Store(true)
	if client.IsAlive() {
		t.Error("reported exit still appears alive")
	}
	const want = "LSP server 'fake' exited (exit code 13)"
	if err := client.responseFailure(t.Context(), jsonrpc2.ErrClosed, "initialize"); err == nil || err.Error() != want {
		t.Errorf("EOF after exit = %v, want %q", err, want)
	}
	if err := client.exitError(); err == nil || err.Error() != want {
		t.Errorf("exit before notification = %v, want %q", err, want)
	}
}

func TestClient_ExitDuringEOFCleanup(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		client := &Client{server: ServerConfig{ID: "fake"}, exitSignal: make(chan struct{}), transportDone: make(chan struct{})}
		client.recordTransportFailure(io.EOF)
		done := make(chan error, 1)
		go func() { done <- client.responseFailure(t.Context(), jsonrpc2.ErrClosed, "initialize") }()
		synctest.Wait()
		client.reportExit(native.ProcessExit{Code: intPointer(13)}, nil)
		close(client.transportDone)
		if err := <-done; err == nil || err.Error() != "LSP server 'fake' exited (exit code 13)" {
			t.Fatalf("EOF while waiting for cleanup = %v", err)
		}
	})
}

// Preserves the transport failure when the server emits invalid non-protocol output and exits on its own,
// while still reporting the process exit code when self-exit only causes transport EOF.
func TestClient_InvalidFrameThenSelfExitPreservesTransportError(t *testing.T) {
	t.Run("invalid banner then self exit", func(t *testing.T) {
		supervisor := &fakeSupervisor{blockMethod: "initialize"}
		client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
		if err != nil {
			t.Fatal(err)
		}
		supervisor.process.exitOnce.Do(func() { supervisor.process.done <- native.ProcessExit{Code: intPointer(1)} })
		select {
		case <-client.exitSignal:
		case <-time.After(time.Second):
			t.Fatal("process exit signal did not arrive")
		}
		_, _ = io.WriteString(supervisor.process.stdoutW, strings.Repeat("x", maxBannerBytes+1))
		_ = supervisor.process.stdoutW.Close()
		select {
		case <-client.transportDone:
		case <-time.After(time.Second):
			t.Fatal("transport did not settle after invalid banner")
		}
		err = client.responseFailure(context.Background(), jsonrpc2.ErrClosed, "initialize")
		want := "LSP server produced more than 8192 bytes of non-protocol output before the first message"
		if err == nil || err.Error() != want {
			t.Fatalf("responseFailure error = %v, want %q", err, want)
		}
		if err := client.Stop(time.Millisecond); err != nil {
			t.Fatalf("stop after failure = %v", err)
		}
	})

	t.Run("self exit with transport EOF reports exit code", func(t *testing.T) {
		supervisor := &fakeSupervisor{blockMethod: "initialize"}
		client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
		if err != nil {
			t.Fatal(err)
		}
		supervisor.process.exitOnce.Do(func() { supervisor.process.done <- native.ProcessExit{Code: intPointer(2)} })
		select {
		case <-client.exitSignal:
		case <-time.After(time.Second):
			t.Fatal("process exit signal did not arrive")
		}
		_ = supervisor.process.stdoutW.Close()
		select {
		case <-client.transportDone:
		case <-time.After(time.Second):
			t.Fatal("transport did not settle after EOF")
		}
		if !client.processExitedWithTransportEOF() {
			t.Fatal("expected processExitedWithTransportEOF to be true")
		}
		err = client.responseFailure(context.Background(), jsonrpc2.ErrClosed, "initialize")
		want := "LSP server 'fake' exited (exit code 2)"
		if err == nil || err.Error() != want {
			t.Fatalf("responseFailure error = %v, want %q", err, want)
		}
		if err := client.Stop(time.Millisecond); err != nil {
			t.Fatalf("stop after EOF exit = %v", err)
		}
	})
}
