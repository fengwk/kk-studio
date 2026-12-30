package executionipc

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestListenAuthenticatesAuthorizesAndPreservesIdentity(t *testing.T) {
	registry := new(Registry)
	firstIdentity := Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)}
	firstHandle, _, err := registry.Issue(t.Context(), firstIdentity)
	if err != nil {
		t.Fatal(err)
	}
	secondIdentity := Identity{ExecutionID: 9007199254740994, ControlID: 9007199254740995, CWD: testCWD(t)}
	secondHandle, revokeSecond, err := registry.Issue(t.Context(), secondIdentity)
	if err != nil {
		t.Fatal(err)
	}
	identities := make(chan Identity, 2)
	server, err := Listen(registry, func(_ context.Context, identity Identity, request Request) (json.RawMessage, error) {
		identities <- identity
		return json.RawMessage(`{"operation":"` + string(request.Operation) + `"}`), nil
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })

	// Use net/http directly because Call always sends a well-formed bearer.
	for _, authorization := range []string{"", firstHandle, "Bearer unknown"} {
		raw, err := http.NewRequest(http.MethodPost, "http://"+server.Addr()+callPath, strings.NewReader(`{"operation":"space.show","args":[]}`))
		if err != nil {
			t.Fatal(err)
		}
		raw.Header.Set("Authorization", authorization)
		response, err := http.DefaultClient.Do(raw)
		if err != nil {
			t.Fatal(err)
		}
		_ = response.Body.Close()
		if response.StatusCode != http.StatusUnauthorized {
			t.Fatalf("status without a valid bearer = %d, want %d", response.StatusCode, http.StatusUnauthorized)
		}
	}

	request := Request{Operation: SpaceShow}
	if result, err := Call(context.Background(), server.Addr(), firstHandle, request); err != nil || string(result) != `{"operation":"space.show"}` {
		t.Fatalf("authorized call = %s, %v", result, err)
	}
	if got := <-identities; got != firstIdentity {
		t.Fatalf("handler identity = %+v, want %+v", got, firstIdentity)
	}
	for _, op := range []Operation{"unknown.operation", EnvExec} {
		if _, err := Call(context.Background(), server.Addr(), firstHandle, Request{Operation: op}); !errors.Is(err, ErrInvalidArguments) {
			t.Fatalf("%s on call endpoint error = %v, want ErrInvalidArguments", op, err)
		}
	}
	if _, err := Call(context.Background(), server.Addr(), secondHandle, request); err != nil {
		t.Fatal(err)
	}
	if got := <-identities; got != secondIdentity {
		t.Fatalf("second grant identity = %+v, want %+v", got, secondIdentity)
	}

	revokeSecond()
	assertInactiveHandle(t, server.Addr(), secondHandle)
}

func TestFileReferencesAreLimitedToPluginCalls(t *testing.T) {
	path := t.TempDir() + "/file"
	if !validFiles(Request{Operation: MCPCall, Args: []string{"user:demo", "--tool", "send"}, Files: map[string]string{"upload": path}}) {
		t.Fatal("absolute plugin-call file reference should be accepted")
	}
	for _, request := range []Request{
		{Operation: MCPCall, Files: map[string]string{"upload": path}},
		{Operation: MCPCall, Args: []string{"user:demo", "--tool", "send"}, Files: map[string]string{"upload": "relative"}},
		{Operation: MCPCall, Args: []string{"user:demo", "--tool", "send"}, Files: map[string]string{"": path}},
	} {
		if validFiles(request) {
			t.Errorf("invalid file request accepted: %+v", request)
		}
	}
}

func TestListenReturnsUnavailableForExplicitlyUnavailableOperation(t *testing.T) {
	registry := new(Registry)
	handle, _, err := registry.Issue(t.Context(), Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, func(context.Context, Identity, Request) (json.RawMessage, error) {
		return nil, ErrUnavailable
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })

	if _, err := Call(context.Background(), server.Addr(), handle, Request{Operation: SpaceShow}); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("unavailable operation error = %v, want ErrUnavailable", err)
	}
}

func TestRevokeCancelsInFlightHandler(t *testing.T) {
	registry := new(Registry)
	handle, revoke, err := registry.Issue(t.Context(), Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	started := make(chan struct{})
	canceled := make(chan struct{})
	server, err := Listen(registry, func(ctx context.Context, _ Identity, _ Request) (json.RawMessage, error) {
		close(started)
		<-ctx.Done()
		close(canceled)
		return nil, nil
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })

	callDone := make(chan error, 1)
	go func() {
		_, err := Call(context.Background(), server.Addr(), handle, Request{Operation: SpaceShow})
		callDone <- err
	}()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("handler did not start")
	}
	revoke()
	select {
	case <-canceled:
	case <-time.After(5 * time.Second):
		t.Fatal("revocation did not cancel handler context")
	}
	select {
	case err := <-callDone:
		if !errors.Is(err, ErrExecutionRequired) {
			t.Fatalf("in-flight call error = %v, want ErrExecutionRequired", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("in-flight call did not complete after cancellation")
	}
}

// A grant ends with the context it was issued under.
func TestGrantEndsWithItsContext(t *testing.T) {
	registry := new(Registry)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	handle, _, err := registry.Issue(ctx, Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, func(context.Context, Identity, Request) (json.RawMessage, error) {
		t.Error("ended grant reached the call handler")
		return nil, ErrUnavailable
	}, func(context.Context, Identity, ExecRequest, io.Writer, io.Writer) (ExecResult, error) {
		t.Error("ended grant reached the exec handler")
		return ExecResult{}, ErrUnavailable
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	cancel()
	assertInactiveHandle(t, server.Addr(), handle)
}

func assertInactiveHandle(t *testing.T, addr, handle string) {
	t.Helper()
	if _, err := Call(t.Context(), addr, handle, Request{Operation: SpaceShow}); !errors.Is(err, ErrExecutionRequired) {
		t.Errorf("call with inactive handle = %v, want execution required", err)
	}
	request := ExecRequest{Target: "target", Workdir: testCWD(t), Argv: []string{"command"}}
	if _, err := CallExec(t.Context(), addr, handle, request, io.Discard, io.Discard); !errors.Is(err, ErrExecutionRequired) {
		t.Errorf("exec with inactive handle = %v, want execution required", err)
	}
}

// Only errors written for the user cross IPC, and an oversized result is refused rather than cut.
func TestCallShowsOnlyDiagnostics(t *testing.T) {
	registry := new(Registry)
	handle, _, err := registry.Issue(t.Context(), Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, func(_ context.Context, _ Identity, request Request) (json.RawMessage, error) {
		switch request.Args[0] {
		case "diagnostic":
			return json.RawMessage(`"partial"`), Diagnostic("Operation timed out")
		case "oversized":
			return json.Marshal(strings.Repeat("a", maxResponse))
		default:
			return nil, errors.New("private handler error")
		}
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })
	for arg, want := range map[string]string{
		"diagnostic": "Operation timed out",
		"oversized":  "the result exceeds the local execution response limit",
		"private":    "local execution request failed",
	} {
		result, err := Call(t.Context(), server.Addr(), handle, Request{Operation: LSPGotoDefinition, Args: []string{arg}})
		if result != nil || err == nil || err.Error() != want {
			t.Errorf("%s: result bytes=%d error=%v, want only %q", arg, len(result), err, want)
		}
	}
}
