package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/lsp"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

// A real Studio peer first reaches READY, loses the carrier and then rejects registration.
// The production connection factory must not discard the rejection after earlier success.
func TestProductionRuntimeStopsOnRegistrationRejectionAfterReady(t *testing.T) {
	const environment = "123e4567-e89b-42d3-a456-426614174000"
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	studioKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	ack, err := proto.Marshal(&protocol.RegisterAck{RouteGeneration: environment})
	if err != nil {
		t.Fatal(err)
	}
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
			}
			peerResult <- err
		}
	}))
	defer studio.Close()

	dataDir := t.TempDir()
	initial := config.DaemonConfig{EnvironmentID: environment, ConfigVersion: -1, DataDir: dataDir, ConfigPath: filepath.Join(dataDir, "configuration.json")}
	configuration, err := daemonruntime.NewEnvironmentConfigRuntime(daemonruntime.EnvironmentConfigOptions{
		Initial: initial,
		Prepare: func(_ context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (daemonruntime.PreparedConfiguration, error) {
			return &preparedEnvironment{config: candidate}, nil
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer configuration.Close()
	facade := lsp.NewFacade(nil, lsp.PoolOptions{})
	defer facade.Close()
	production := productionRuntime{studioOrigin: studio.URL, studioKey: base64.StdEncoding.EncodeToString(studioKey.Public), token: "test-registration-credential"}
	core, _, err := production.assembleRuntime(initial, productionAssembly{environmentConfig: configuration, lspFacade: facade, instanceID: environment})
	if err != nil {
		t.Fatal(err)
	}
	err = core.Run(ctx)
	select {
	case peerErr := <-peerResult:
		if peerErr != nil {
			t.Fatalf("first connection did not reach READY: %v", peerErr)
		}
	default:
		t.Fatal("Studio never received the initial READY")
	}
	if got := attempts.Load(); !errors.Is(err, daemonruntime.ErrRegistrationRejected) || got != 2 {
		t.Fatalf("runtime exit = %v, attempts = %d; want permanent registration rejection on attempt 2", err, got)
	}
}

func studioWaitForDaemonReady(ctx context.Context, session *mux.Session, environment string) error {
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
