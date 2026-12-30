package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

func TestProductionExecutionOperationRegistration(t *testing.T) {
	registrations := productionRegistrations(
		config.DaemonConfig{},
		productionAssembly{},
		transport.NewExecTarget(nil),
		[]capability.Declaration{{ID: "process.exec"}},
		new(transport.ControlConnection))
	if _, err := capability.NewHost(registrations); err != nil {
		t.Fatalf("production capability declarations rejected by Host: %v", err)
	}
	byName := make(map[string]capability.Registration, len(registrations))
	for _, registration := range registrations {
		byName[registration.Name] = registration
	}
	for name, version := range map[string]int32{
		"process.exec": capability.Version("process.exec"),
		"local-agent":  capability.Version("local-agent"),
	} {
		if got := byName[name].Version; got != version {
			t.Errorf("%s advertised version = %d, want registered %d", name, got, version)
		}
	}
	studio := append(executionipc.StudioExecutionOperations(), "mcp.call", "mcp.list")
	want := map[string][]string{
		"local-agent":  studio,
		"process.exec": studio,
		"exec":         {"env.exec"},
		"file":         {"env.cp", "resource.download"},
	}
	for _, registration := range registrations {
		got, expected := slices.Clone(registration.Operations), slices.Clone(want[registration.Name])
		slices.Sort(got)
		slices.Sort(expected)
		if !slices.Equal(got, expected) {
			t.Errorf("%s execution operations = %v, want %v", registration.Name, got, expected)
		}
		delete(want, registration.Name)
	}
	if len(want) != 0 {
		t.Errorf("missing execution capability registrations: %v", want)
	}
}

// A real Studio peer first reaches READY, loses the carrier and then rejects registration.
// The runtime must not discard the rejection or wait for an old outbound body to be closed.
func TestProductionRuntimeStopsOnRegistrationRejectionAfterReady(t *testing.T) {
	const environment = e2eEnvironmentID
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	studioKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	ack, err := proto.Marshal(&protocol.RegisterAck{RouteGeneration: "223e4567-e89b-42d3-a456-426614174000", DeploymentId: e2eDeploymentID})
	if err != nil {
		t.Fatal(err)
	}
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	receipt := armTestInstall(t, dataDir)
	var attempts atomic.Int32
	peerResult := make(chan error, 1)
	studio := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempt := attempts.Add(1)
		if attempt > 2 {
			// Fail quickly if the runtime retries a permanent rejection.
			cancel()
			return
		}
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			if attempt == 1 {
				peerResult <- err
			}
			return
		}
		defer ws.CloseNow()
		session, err := mux.Accept(ctx, mux.WebSocket(ws), mux.Config{
			Noise: &mux.NoiseConfig{StaticKey: studioKey},
			Authenticate: func(context.Context, []byte, []byte) ([]byte, error) {
				if attempt == 2 {
					return nil, errors.New("credential rejected") // Sends GOAWAY(UNAUTHORIZED).
				}
				return ack, nil
			},
		})
		if attempt == 1 {
			if err == nil {
				defer session.Close()
				stop := context.AfterFunc(ctx, func() { _ = session.Close() })
				defer stop()
				err = studioWaitForDaemonReady(ctx, session, environment)
				if err == nil {
					// The Daemon confirms the install once its READY write completes. Closing
					// the carrier as soon as READY arrives would race that completion.
					err = awaitInstallReceipt(ctx, receipt)
				}
			}
			peerResult <- err
		}
	}))
	defer studio.Close()

	// Keep a response open across configuration publication, independently of Run's context.
	peer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if err := http.NewResponseController(w).Flush(); err != nil {
			t.Error(err)
			return
		}
		<-r.Context().Done()
	}))
	defer peer.Close()
	requestCtx, cancelRequest := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancelRequest()
	networks := networkStoreForTest(t, "")
	old := networks.current
	req, err := http.NewRequestWithContext(requestCtx, http.MethodGet, peer.URL, nil)
	if err != nil {
		t.Fatal(err)
	}
	resp, err := networks.RoundTrip(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	nextNetwork := networkForTest(t, "")
	initial := config.DaemonConfig{EnvironmentID: environment, DeploymentID: e2eDeploymentID, ConfigVersion: -1, DataDir: dataDir, ConfigPath: filepath.Join(dataDir, "configuration.json")}
	configuration, err := daemonruntime.NewEnvironmentConfigRuntime(daemonruntime.EnvironmentConfigOptions{
		Initial: initial,
		Prepare: func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (daemonruntime.PreparedConfiguration, error) {
			return &preparedEnvironment{config: candidate, networks: networks, network: nextNetwork}, nil
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	service, err := lsp.NewLocalService(lsp.LocalOptions{DataDir: initial.DataDir}, nil, lsp.PoolOptions{})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close()
	production := productionRuntime{studioOrigin: studio.URL, studioKey: base64.StdEncoding.EncodeToString(studioKey.Public), token: "test-registration-credential"}
	core, _, err := production.assembleRuntime(initial, productionAssembly{environmentConfig: configuration, networks: networks, lspService: service, instanceID: "323e4567-e89b-42d3-a456-426614174000"})
	if err != nil {
		t.Fatal(err)
	}
	runDone := make(chan error, 1)
	go func() { runDone <- core.Run(ctx) }()
	select {
	case err = <-runDone:
	case <-ctx.Done():
		_ = resp.Body.Close()
		<-runDone
		t.Fatal("runtime did not retire the old network on fatal exit")
	}
	select {
	case <-old.drained:
	default:
		t.Fatal("runtime exited without returning the old network lease")
	}
	if err := old.runtime.WithResponse(ctx, req, func(*http.Response) error { return nil }); err == nil || err.Error() != "outbound network is closed" {
		t.Fatalf("retired network exchange = %v", err)
	}
	select {
	case peerErr := <-peerResult:
		if peerErr != nil {
			t.Fatalf("first connection did not reach READY: %v", peerErr)
		}
	default:
		t.Fatal("Studio never received the initial READY")
	}
	if _, err := os.Stat(receipt); err != nil {
		t.Fatalf("READY did not confirm the pending installation: %v", err)
	}
	if got := attempts.Load(); !errors.Is(err, daemonruntime.ErrRegistrationRejected) || got != 2 {
		t.Fatalf("runtime exit = %v, attempts = %d; want permanent registration rejection on attempt 2", err, got)
	}
}

// Exercise the process exit code that service managers observe on permanent rejection.
func TestDaemonStartStopsWithoutFailureOnRegistrationRejection(t *testing.T) {
	binary := buildCLIForTest(t)
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	const environment = e2eSelector
	root := filepath.Join(home, ".kk-studio", "environments")
	ctx, cancel := context.WithTimeout(context.Background(), productionLifecycleTimeout)
	defer cancel()
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	var attempts atomic.Int32
	studio := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		defer ws.CloseNow()
		_, _ = mux.Accept(ctx, mux.WebSocket(ws), mux.Config{
			Noise: &mux.NoiseConfig{StaticKey: key},
			Authenticate: func(context.Context, []byte, []byte) ([]byte, error) {
				attempts.Add(1)
				return nil, errors.New("credential rejected")
			},
		})
	}))
	defer studio.Close()
	if err := installLifecycleCardAt(home, studio.URL, key.Public); err != nil {
		t.Fatal(err)
	}

	receipt := armTestInstall(t, filepath.Join(root, environment))
	command := exec.CommandContext(ctx, binary, "daemon", "start", environment, "--card-root", root)
	var stderr bytes.Buffer
	command.Stderr = &stderr
	err = command.Run()
	if got := attempts.Load(); err != nil || got != 1 {
		t.Errorf("daemon start = %v, attempts = %d; want exit 0 without retry, stderr = %q", err, got, stderr.String())
	}
	if _, err := os.Stat(receipt); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("rejected registration must not confirm an install: %v", err)
	}
	for _, want := range []string{"Studio rejected registration", "rebind the card", "upgrade kk-cli"} {
		if !strings.Contains(stderr.String(), want) {
			t.Errorf("stderr = %q; want %q", stderr.String(), want)
		}
	}
}

// The installer arms this receipt only after the previous instance has stopped.
func armTestInstall(t *testing.T, dir string) string {
	t.Helper()
	work := filepath.Join(dir, ".work")
	if err := os.Mkdir(work, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(work, "awaiting-ready"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	return filepath.Join(work, "ready")
}

func awaitInstallReceipt(ctx context.Context, receipt string) error {
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for {
		if _, err := os.Stat(receipt); !errors.Is(err, os.ErrNotExist) {
			return err
		}
		select {
		case <-ctx.Done():
			return fmt.Errorf("READY did not confirm the pending installation: %w", ctx.Err())
		case <-ticker.C:
		}
	}
}

func studioWaitForDaemonReady(ctx context.Context, session *mux.Session, environment int64) error {
	control, err := session.AcceptStream(ctx)
	if err != nil {
		return err
	}
	if err := control.Accept(nil); err != nil {
		return err
	}
	for _, envelope := range []*protocol.Envelope{
		{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: &environment, Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}},
		{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: &environment, Payload: &protocol.Envelope_EnvironmentConfig{
			EnvironmentConfig: &protocol.EnvironmentConfig{Version: proto.Int64(0), Config: &protocol.DaemonConfiguration{}},
		}},
	} {
		payload, err := protocol.MarshalEnvelope(envelope)
		if err != nil {
			return err
		}
		if err := protocol.WriteFrame(control, payload); err != nil {
			return err
		}
	}
	payload, err := protocol.ReadFrame(control)
	if err != nil {
		return err
	}
	envelope, err := protocol.UnmarshalEnvelope(payload)
	if err != nil {
		return err
	}
	if envelope.GetMessageType() != protocol.MessageType_READY {
		return fmt.Errorf("got %s, want READY", envelope.GetMessageType())
	}
	return nil
}
