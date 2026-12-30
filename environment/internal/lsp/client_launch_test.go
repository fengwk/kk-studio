package lsp

import (
	"context"
	"errors"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

type blockingResult struct {
	entered, release chan struct{}
	written          bool
}

func (r *blockingResult) UnmarshalJSON([]byte) error {
	close(r.entered)
	<-r.release
	r.written = true
	return nil
}

func TestClient_CancelDuringResultDecode(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		client, err := Launch(t.Context(), ServerConfig{ID: "jdtls", Command: []string{"jdtls"}}, t.TempDir(), "jdtls", &fakeSupervisor{}, nil)
		if err != nil {
			t.Fatal(err)
		}
		defer client.Stop(time.Second)
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		result := &blockingResult{entered: make(chan struct{}), release: make(chan struct{})}
		done := make(chan error, 1)
		go func() { done <- client.Call(ctx, "java/classFileContents", nil, result) }()
		<-result.entered
		cancel()
		synctest.Wait()
		select {
		case err := <-done:
			close(result.release)
			t.Fatalf("Call returned before result write completed: %v", err)
		default:
		}
		close(result.release)
		if err := <-done; err != nil || !result.written {
			t.Fatalf("accepted response: error=%v written=%v", err, result.written)
		}
	})
}

// Verify launch exit and convergence error reporting.
func TestProtocol_LaunchFailureStates(t *testing.T) {
	_, emptyErr := Launch(context.Background(), ServerConfig{ID: "empty"}, t.TempDir(), "", nil, nil)
	var emptyBootstrap *LspBootstrapError
	if !errors.As(emptyErr, &emptyBootstrap) || !emptyBootstrap.Converged || emptyBootstrap.Error() != "LSP server 'empty' cannot be started: " {
		t.Fatalf("empty command error = %#v", emptyErr)
	}
	cases := []struct {
		name      string
		cause     error
		converged bool
	}{{"spawn failure", errors.New("spawn failed"), true}, {"unconverged process scope", native.ErrScopeNotConverged, false}}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			supervisor := &fakeSupervisor{startErr: tc.cause}
			_, err := Launch(context.Background(), ServerConfig{ID: "broken", Command: []string{"jdtls"}}, t.TempDir(), "/resolved/path/jdtls", supervisor, nil)
			var bootstrap *LspBootstrapError
			if !errors.As(err, &bootstrap) || bootstrap.Converged != tc.converged || !errors.Is(err, tc.cause) || bootstrap.Error() != "LSP server 'broken' cannot be started: /resolved/path/jdtls" {
				t.Fatalf("launch error = %#v", err)
			}
		})
	}
	supervisor := &fakeSupervisor{earlyExit: &native.ProcessExit{Code: intPointer(7)}}
	_, err := Launch(context.Background(), ServerConfig{ID: "dead", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	var bootstrap *LspBootstrapError
	if !errors.As(err, &bootstrap) || !bootstrap.Converged || bootstrap.Error() != "LSP server 'dead' exited before initialization (exit code 7)" {
		t.Fatalf("early exit error = %#v", err)
	}
}

// Checks initialize timeout cleanup for a server that never replies.
func TestProtocol_InitializeTimeout(t *testing.T) {
	supervisor := &fakeSupervisor{blockMethod: "initialize"}
	client, err := Launch(context.Background(), ServerConfig{ID: "slow", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	err = client.Initialize(context.Background(), 20*time.Millisecond)
	if err == nil || (!strings.HasPrefix(err.Error(), "LSP request timed out after ") || !strings.Contains(err.Error(), " (initialize).")) || time.Since(start) > time.Second {
		t.Fatalf("initialize timeout = %v after %s", err, time.Since(start))
	}
	if err := client.Stop(10 * time.Millisecond); err != nil {
		t.Fatalf("stop after failed initialize = %v", err)
	}
}

// Reports a server crash without exposing stderr.
func TestProtocol_Crash(t *testing.T) {
	supervisor := &fakeSupervisor{blockMethod: "slow/request"}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	requestResult := make(chan error, 1)
	go func() {
		requestResult <- client.Call(context.Background(), "slow/request", map[string]any{}, nil)
	}()
	waitForFakeRequest(t, supervisor.process, "slow/request")
	if _, err = supervisor.process.stderrW.Write([]byte("private server stderr")); err != nil {
		t.Fatal(err)
	}
	supervisor.process.exitOnce.Do(func() { supervisor.process.done <- native.ProcessExit{Code: intPointer(11)} })
	select {
	case <-client.exitSignal:
	case <-time.After(time.Second):
		t.Fatal("managed exit was not observed")
	}
	if err = supervisor.process.stdoutW.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case err = <-requestResult:
	case <-time.After(time.Second):
		t.Fatal("request did not observe process exit")
	}
	if err == nil || err.Error() != "LSP server 'fake' exited (exit code 11)" {
		t.Fatalf("crash error = %v", err)
	}
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatalf("repeated stop = %v", err)
	}
}

// Cancels a sent request via the protocol without stopping the server.
func TestProtocol_RequestCancellation(t *testing.T) {
	supervisor := &fakeSupervisor{blockMethod: "slow/request"}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	requestResult := make(chan error, 1)
	go func() {
		requestResult <- client.Call(ctx, "slow/request", map[string]any{}, nil)
	}()
	waitForFakeRequest(t, supervisor.process, "slow/request")
	cancel()
	select {
	case err = <-requestResult:
	case <-time.After(time.Second):
		t.Fatal("cancelled request did not return")
	}
	if err == nil || err.Error() != "Operation cancelled" {
		t.Fatalf("cancelled request error = %v", err)
	}
	select {
	case <-supervisor.process.cancelled:
	case <-time.After(time.Second):
		t.Fatal("server did not receive cancellation notification")
	}
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}

func waitForFakeRequest(t *testing.T, process *fakeProcess, want string) {
	t.Helper()
	deadline := time.After(time.Second)
	for {
		select {
		case method := <-process.requests:
			if method == want {
				return
			}
		case <-deadline:
			t.Fatalf("request %q was not sent", want)
		}
	}
}

// Redacts the server error payload.
func TestProtocol_ServerErrorRedaction(t *testing.T) {
	supervisor := &fakeSupervisor{errorMethod: "test/error"}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	err = client.Call(context.Background(), "test/error", map[string]any{}, nil)
	if err == nil || err.Error() != "LSP request failed (test/error)" || strings.Contains(err.Error(), "secret server details") {
		t.Fatalf("server error=%v", err)
	}
	if err = client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}

// Retains both the early-exit launch failure and managed cleanup failure.
func TestProtocol_LaunchWaitFailure(t *testing.T) {
	waitErr := errors.New("supervisor wait failed")
	supervisor := &fakeSupervisor{waitErr: waitErr}
	_, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	var bootstrap *LspBootstrapError
	if !errors.As(err, &bootstrap) || bootstrap.Error() != "LSP server 'fake' failed to start" || !errors.Is(err, waitErr) || bootstrap.Converged {
		t.Fatalf("launch error = %#v", err)
	}
	if supervisor.process.terminates.Load() != 0 {
		t.Fatalf("unexpected cleanup attempt count = %d", supervisor.process.terminates.Load())
	}
	_ = supervisor.process.Terminate(context.Background(), 0)
}

func TestProtocol_LaunchCleanupFailure(t *testing.T) {
	cleanupErr := errors.New("termination did not converge")
	supervisor := &fakeSupervisor{earlyExit: &native.ProcessExit{Code: intPointer(9)}, terminateErr: cleanupErr}
	_, err := Launch(context.Background(), ServerConfig{ID: "dead", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	var bootstrap *LspBootstrapError
	var aggregate *LspAggregateError
	if !errors.As(err, &bootstrap) || bootstrap.Converged || !errors.As(err, &aggregate) || aggregate.Error() != "LSP launch failed and cleanup failed" || len(aggregate.Errors) != 2 || !errors.Is(err, cleanupErr) || bootstrap.Error() != "LSP server 'dead' exited before initialization (exit code 9)" {
		t.Fatalf("launch cleanup error = %#v", err)
	}
}

// Rejects already-cancelled and already-expired requests before sending JSON-RPC.
func TestProtocol_PreAbortedRequest(t *testing.T) {
	supervisor := &fakeSupervisor{events: make(chan fakeRequest, 16)}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if err = client.Call(ctx, "textDocument/definition", map[string]any{}, nil); err == nil || err.Error() != "Operation cancelled" {
		t.Fatalf("cancelled request error=%v", err)
	}
	deadline, expire := context.WithDeadline(context.Background(), time.Now().Add(-time.Second))
	defer expire()
	if err = client.Call(deadline, "textDocument/definition", map[string]any{}, nil); err == nil || err.Error() != "Operation timed out" {
		t.Fatalf("expired request error=%v", err)
	}
	if err = client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
	if err = client.Call(context.Background(), "textDocument/definition", map[string]any{}, nil); err == nil || err.Error() != "LSP client stopped" {
		t.Fatalf("request after stop error=%v", err)
	}
	for len(supervisor.events) > 0 {
		if event := <-supervisor.events; event.Method == "textDocument/definition" {
			t.Fatal("aborted request was sent")
		}
	}

}

// Verifies definition and workspace-symbol requests require advertised capabilities.
func TestProtocol_CapabilityRequired(t *testing.T) {
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "plain", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	client.mu.Lock()
	client.capabilities = ServerCapabilities{}
	client.mu.Unlock()
	if _, err = client.Definition(context.Background(), "unused.go", 1, 0); err == nil || err.Error() != "LSP server 'plain' does not advertise go-to-definition support." {
		t.Fatalf("definition error = %v", err)
	}
	if _, err = client.WorkspaceSymbols(context.Background(), "x", 1); err == nil || err.Error() != "LSP server 'plain' does not advertise workspace symbol support." {
		t.Fatalf("workspace symbols error = %v", err)
	}
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}
