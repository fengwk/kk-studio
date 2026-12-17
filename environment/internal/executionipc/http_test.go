package executionipc

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestListenAuthenticatesAuthorizesAndPreservesIdentity(t *testing.T) {
	registry := new(Registry)
	allowed := []Operation{SpaceInspect}
	firstIdentity := Identity{ExecutionID: "execution-one", TurnID: "turn-one", CWD: testCWD(t)}
	firstHandle, err := registry.Issue(firstIdentity, allowed...)
	if err != nil {
		t.Fatal(err)
	}
	// Mutating the caller's slice must not alter the grant's authorization snapshot.
	allowed[0] = SessionExport
	secondIdentity := Identity{ExecutionID: "execution-two", TurnID: "turn-two", CWD: testCWD(t)}
	secondHandle, err := registry.Issue(secondIdentity, SpaceInspect)
	if err != nil {
		t.Fatal(err)
	}
	identities := make(chan Identity, 2)
	server, err := Listen(registry, func(_ context.Context, identity Identity, request Request) (json.RawMessage, error) {
		identities <- identity
		return json.RawMessage(`{"operation":"` + string(request.Operation) + `"}`), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })

	// Use net/http directly because Call rejects a missing bearer before sending a request.
	missingRequest, err := http.NewRequest(http.MethodPost, "http://"+server.Addr()+callPath, strings.NewReader(`{"operation":"space.inspect","args":[]}`))
	if err != nil {
		t.Fatal(err)
	}
	missingResponse, err := http.DefaultClient.Do(missingRequest)
	if err != nil {
		t.Fatal(err)
	}
	_ = missingResponse.Body.Close()
	if missingResponse.StatusCode != http.StatusUnauthorized {
		t.Fatalf("missing bearer status = %d, want %d", missingResponse.StatusCode, http.StatusUnauthorized)
	}

	request := Request{Operation: SpaceInspect}
	if result, err := Call(context.Background(), server.Addr(), firstHandle, request); err != nil || string(result) != `{"operation":"space.inspect"}` {
		t.Fatalf("authorized call = %s, %v", result, err)
	}
	if got := <-identities; got != firstIdentity {
		t.Fatalf("handler identity = %+v, want %+v", got, firstIdentity)
	}
	if _, err := Call(context.Background(), server.Addr(), firstHandle, Request{Operation: SessionExport}); !errors.Is(err, ErrForbidden) {
		t.Fatalf("operation outside copied authorization set error = %v, want ErrForbidden", err)
	}
	if _, err := Call(context.Background(), server.Addr(), secondHandle, request); err != nil {
		t.Fatal(err)
	}
	if got := <-identities; got != secondIdentity {
		t.Fatalf("second grant identity = %+v, want %+v", got, secondIdentity)
	}

	registry.Revoke(secondHandle)
	if _, err := Call(context.Background(), server.Addr(), secondHandle, request); !errors.Is(err, ErrExecutionRequired) {
		t.Fatalf("revoked bearer error = %v, want ErrExecutionRequired", err)
	}
}

func TestFileReferencesAreLimitedToPluginCalls(t *testing.T) {
	path := t.TempDir() + "/file"
	if !validFiles(Request{Operation: PluginCall, Files: map[string]string{"upload": path}}) {
		t.Fatal("absolute plugin-call file reference should be accepted")
	}
	for _, request := range []Request{
		{Operation: MCPCall, Files: map[string]string{"upload": path}},
		{Operation: PluginCall, Files: map[string]string{"upload": "relative"}},
		{Operation: PluginCall, Files: map[string]string{"": path}},
	} {
		if validFiles(request) {
			t.Errorf("invalid file request accepted: %+v", request)
		}
	}
}

func TestListenReturnsUnavailableForExplicitlyUnavailableOperation(t *testing.T) {
	registry := new(Registry)
	handle, err := registry.Issue(Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}, SpaceInspect)
	if err != nil {
		t.Fatal(err)
	}
	server, err := Listen(registry, func(context.Context, Identity, Request) (json.RawMessage, error) {
		return nil, ErrUnavailable
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })

	if _, err := Call(context.Background(), server.Addr(), handle, Request{Operation: SpaceInspect}); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("unavailable operation error = %v, want ErrUnavailable", err)
	}
}

func TestRevokeCancelsInFlightHandler(t *testing.T) {
	registry := new(Registry)
	handle, err := registry.Issue(Identity{ExecutionID: "execution", TurnID: "turn", CWD: testCWD(t)}, SpaceInspect)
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
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })

	callDone := make(chan error, 1)
	go func() {
		_, err := Call(context.Background(), server.Addr(), handle, Request{Operation: SpaceInspect})
		callDone <- err
	}()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("handler did not start")
	}
	registry.Revoke(handle)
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
