package card

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

const testSelector = testDeploymentID + "." + testEnvironmentID
const testEnvironmentID = "9007199254740993"
const testEnvironmentID2 = "9007199254740994"
const testEnvironmentID3 = "9007199254740995"
const testDeploymentID = "123e4567-e89b-12d3-a456-426614174000"
const testBindToken = "daemon-token-for-tests"
const testPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

func newTestStore(t *testing.T) Store {
	t.Helper()
	store, err := NewStore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	return store
}

func bindResponse(id, name, token string) []byte {
	data, _ := json.Marshal(map[string]string{
		"environmentId": id, "deploymentId": testDeploymentID, "environmentName": name,
		"daemonToken": token, "studioPublicKey": testPublicKey,
	})
	return data
}

func TestBindPostsTrustedRequestAndCreatesCard(t *testing.T) {
	store := newTestStore(t)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/daemon/bind" {
			t.Errorf("request = %s %s, want POST /api/daemon/bind", r.Method, r.URL.Path)
		}
		if got := r.Header.Get("Content-Type"); got != "application/json" {
			t.Errorf("Content-Type = %q, want application/json", got)
		}
		var body map[string]string
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Errorf("decode bind request: %v", err)
		}
		if len(body) != 2 || body["environmentId"] != testEnvironmentID || body["bindCode"] != "one-time-code" {
			t.Errorf("request body = %#v", body)
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(bindResponse(testEnvironmentID, "Production", testBindToken))
	}))
	defer server.Close()

	readCodeCalls := 0
	err := store.Bind(context.Background(), server.URL, testSelector, func() (string, error) {
		readCodeCalls++
		return "one-time-code", nil
	})
	if err != nil {
		t.Fatalf("Bind() error = %v", err)
	}
	if readCodeCalls != 1 {
		t.Fatalf("readCode called %d times, want once", readCodeCalls)
	}
	running, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatalf("Open() after bind: %v", err)
	}
	defer running.Close()
	if running.Metadata.EnvironmentName != "Production" || running.Metadata.StudioOrigin != server.URL {
		t.Errorf("metadata = %#v", running.Metadata)
	}
	if running.Token() != testBindToken {
		t.Error("card did not persist the issued token")
	}
	if err := store.Bind(context.Background(), server.URL, testSelector, func() (string, error) {
		t.Fatal("must not redeem a binding code for a running card")
		return "", nil
	}); !errors.Is(err, ErrRunning) || !strings.Contains(err.Error(), "stop the daemon") {
		t.Fatalf("rebinding a running card: %v", err)
	}
	if _, _, err := store.Check(testEnvironmentID); err != nil {
		t.Fatalf("installer could not check a running card: %v", err)
	}
	if err := running.Close(); err != nil {
		t.Fatal(err)
	}
	const replacement = "rotated-test-token"
	issuer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]string
		if json.NewDecoder(r.Body).Decode(&body) != nil || body["bindCode"] != "new-bind-code" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_, _ = w.Write(bindResponse(testEnvironmentID, "Renamed", replacement))
	}))
	defer issuer.Close()
	if err := store.Bind(context.Background(), issuer.URL, testSelector, func() (string, error) { return "invalid", nil }); !errors.Is(err, ErrBindCodeInvalid) {
		t.Fatalf("expected invalid-code error, got %v", err)
	}
	unchanged, err := store.Open("Production")
	if err != nil {
		t.Fatal(err)
	}
	if unchanged.Token() != testBindToken {
		t.Error("an unsuccessful exchange changed the token")
	}
	if err := unchanged.Close(); err != nil {
		t.Fatal(err)
	}
	if err := store.Bind(context.Background(), issuer.URL, testSelector, func() (string, error) { return "new-bind-code", nil }); err != nil {
		t.Fatal(err)
	}
	rebound, err := store.Open("Renamed")
	if err != nil {
		t.Fatal(err)
	}
	defer rebound.Close()
	if rebound.Metadata.StudioOrigin != issuer.URL || rebound.Token() != replacement || rebound.DataDir != running.DataDir {
		t.Fatal("successful rebind did not replace metadata and token in the same card")
	}
}

func TestBindRejectsUntrustedHTTPBeforeReadingCode(t *testing.T) {
	store := newTestStore(t)
	called := false
	err := store.Bind(context.Background(), "http://studio.example.test", testSelector, func() (string, error) {
		called = true
		return "should-not-be-read", nil
	})
	if err == nil || called {
		t.Fatalf("Bind() error = %v, readCode called = %v; want rejection before reading code", err, called)
	}
}

func TestBindUnauthorizedIsSanitized(t *testing.T) {
	store := newTestStore(t)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
		_, _ = w.Write([]byte("peer-secret-response"))
	}))
	defer server.Close()
	err := store.Bind(context.Background(), server.URL, testSelector, func() (string, error) { return "code", nil })
	if !errors.Is(err, ErrBindCodeInvalid) || strings.Contains(err.Error(), "peer-secret-response") {
		t.Fatalf("Bind() error = %v, want sanitized ErrBindCodeInvalid", err)
	}
	assertCardAbsent(t, store, testEnvironmentID)
}

func TestBindDoesNotFollowCrossOriginRedirect(t *testing.T) {
	var destinationRequests atomic.Int32
	destination := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		destinationRequests.Add(1)
	}))
	defer destination.Close()
	source := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Location", destination.URL+"/stolen")
		w.WriteHeader(http.StatusTemporaryRedirect)
	}))
	defer source.Close()
	store := newTestStore(t)
	err := store.Bind(context.Background(), source.URL, testSelector, func() (string, error) { return "code", nil })
	if err == nil || !strings.Contains(err.Error(), "redirects are not followed") {
		t.Fatalf("Bind() error = %v, want redirect rejection", err)
	}
	if got := destinationRequests.Load(); got != 0 {
		t.Fatalf("redirect destination received %d requests, want none", got)
	}
	assertCardAbsent(t, store, testEnvironmentID)
}

func TestBindMalformedSuccessIsSanitizedAndAtomic(t *testing.T) {
	store := newTestStore(t)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"environmentId":"` + testEnvironmentID + `","daemonToken":"peer-secret`))
	}))
	defer server.Close()
	err := store.Bind(context.Background(), server.URL, testSelector, func() (string, error) { return "code", nil })
	if err == nil || strings.Contains(err.Error(), "peer-secret") {
		t.Fatalf("Bind() error = %v, want sanitized malformed-response error", err)
	}
	assertCardAbsent(t, store, testEnvironmentID)
}

func TestBindUnderInstallLockReusesOuterLockAndStillRejectsRunningCard(t *testing.T) {
	store := newTestStore(t)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write(bindResponse(testEnvironmentID, "Worker", testBindToken))
	}))
	defer server.Close()

	root, err := store.root(true)
	if err != nil {
		t.Fatal(err)
	}
	lock, err := native.AcquireDirectoryLock(root, native.InstallLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()

	if err := store.Bind(context.Background(), server.URL, testSelector, func() (string, error) {
		t.Fatal("Bind must fail before reading code when outer install.lock is held")
		return "", nil
	}); err == nil || !strings.Contains(err.Error(), "another local environment binding is in progress") {
		t.Fatalf("Bind() under held install.lock = %v, want busy error", err)
	}

	if err := store.BindUnderInstallLock(context.Background(), server.URL, testSelector, func() (string, error) {
		return "one-time-code", nil
	}); err != nil {
		t.Fatalf("BindUnderInstallLock() error = %v", err)
	}

	running, err := store.Open(testEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	defer running.Close()
	if err := store.BindUnderInstallLock(context.Background(), server.URL, testSelector, func() (string, error) {
		t.Fatal("BindUnderInstallLock must still reject a running card")
		return "", nil
	}); !errors.Is(err, ErrRunning) {
		t.Fatalf("BindUnderInstallLock() on running card = %v, want ErrRunning", err)
	}
}

func TestBindKeepsSameEnvironmentNumberInSeparateDeployments(t *testing.T) {
	const otherDeploymentID = "123e4567-e89b-12d3-a456-426614174099"
	store := newTestStore(t)
	var binding atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		response := bindResponse(testEnvironmentID, "Worker", testBindToken)
		if binding.Add(1) == 2 {
			response = []byte(strings.Replace(string(response), testDeploymentID, otherDeploymentID, 1))
		}
		_, _ = w.Write(response)
	}))
	defer server.Close()
	for _, deployment := range []string{testDeploymentID, otherDeploymentID} {
		if err := store.Bind(context.Background(), server.URL, deployment+"."+testEnvironmentID, func() (string, error) { return "one-time-code", nil }); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, err := store.Check(testEnvironmentID); !errors.Is(err, ErrAmbiguous) {
		t.Fatalf("same-number selector: %v, want ErrAmbiguous", err)
	}
	first, err := store.Open(testDeploymentID + "." + testEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	second, err := store.Open(otherDeploymentID + "." + testEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	if first.DataDir == second.DataDir || second.Metadata.DeploymentID != otherDeploymentID {
		t.Fatal("same-number cards shared a persistent scope")
	}
}

func assertCardAbsent(t *testing.T, store Store, id string) {
	t.Helper()
	root, err := store.root(false)
	if err != nil {
		if errors.Is(err, ErrNotFound) {
			return
		}
		t.Fatalf("card storage: %v", err)
	}
	if _, err := os.Lstat(filepath.Join(root, testDeploymentID+"."+id)); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("card destination exists or could not be checked: %v", err)
	}
}

func TestBindRequiresExactSelector(t *testing.T) {
	store := newTestStore(t)
	for _, selector := range []string{testEnvironmentID, testDeploymentID, testDeploymentID + ".01", testDeploymentID + ".9223372036854775808"} {
		if err := store.Bind(context.Background(), "https://studio.example", selector, func() (string, error) {
			t.Fatal("invalid selector consumed code")
			return "", nil
		}); err == nil {
			t.Fatalf("accepted %q", selector)
		}
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write(bindResponse(testEnvironmentID, "Worker", testBindToken))
	}))
	defer server.Close()
	for _, selector := range []string{testDeploymentID + "." + testEnvironmentID2, "123e4567-e89b-12d3-a456-426614174099." + testEnvironmentID} {
		if err := store.Bind(context.Background(), server.URL, selector, func() (string, error) { return "code", nil }); err == nil {
			t.Fatalf("accepted mismatched response for %q", selector)
		}
		assertCardAbsent(t, store, testEnvironmentID)
	}
}
