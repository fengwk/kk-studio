package transport

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/localagent"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/skillstore"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

// TestDaemonRegistrationInteropPeer is launched by the Java production-endpoint interop test.
func TestDaemonRegistrationInteropPeer(t *testing.T) {
	if os.Getenv("DAEMON_REGISTRATION_TEST_MODE") == "" {
		t.Skip("started by the Java daemon endpoint interop test")
	}
	environmentID, parseErr := id.Parse(os.Getenv("DAEMON_REGISTRATION_ENVIRONMENT_ID"))
	if parseErr != nil {
		t.Fatal(parseErr)
	}
	deploymentID := os.Getenv("DAEMON_REGISTRATION_DEPLOYMENT_ID")

	mode := os.Getenv("DAEMON_REGISTRATION_TEST_MODE")
	if mode == "preauth-open" {
		rejectOpenBeforeAuth(t, environmentID)
		return
	}

	peerTimeout := time.Minute
	if mode == "grant-renewal" {
		peerTimeout = 90 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), peerTimeout)
	defer cancel()
	var manager *temp.Manager
	var localTurns *localagent.Service
	var skills *skillstore.Store
	var err error
	if mode == "local-turn-reject" || mode == "local-turn-drop" {
		skills, err = skillstore.Open(t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		localTurns, err = localagent.NewService(
			ctx, noLocalLaunch{}, os.Getenv("DAEMON_REGISTRATION_JOURNAL_DIR"), "127.0.0.1:1",
			new(executionipc.Registry), nil, func() int { return 4 },
		)
		if err != nil {
			t.Fatal(err)
		}
		defer func() {
			localTurns.StopAdmission()
			localTurns.Wait()
		}()
	}
	if mode == "temp" {
		manager, err = temp.Open(t.TempDir(), deploymentID, environmentID)
		if err != nil {
			t.Fatal(err)
		}
	}
	connection, err := Dial(ctx, DialConfig{
		Applied:         config.DaemonConfig{EnvironmentID: environmentID, DeploymentID: deploymentID},
		Origin:          os.Getenv("DAEMON_REGISTRATION_STUDIO_URL"),
		InstanceID:      os.Getenv("DAEMON_REGISTRATION_INSTANCE_ID"),
		Token:           os.Getenv("DAEMON_REGISTRATION_TOKEN"),
		StudioPublicKey: os.Getenv("DAEMON_REGISTRATION_STUDIO_KEY"),
		Temp:            manager,
		Skills:          skills,
		Register: func(c *ControlConnection) []capability.Registration {
			switch mode {
			case "execution-studio", "execution-env":
				return executionInteropRegistrations(mode)
			case "grant-replay", "grant-renewal":
				return []capability.Registration{{Name: "file", Version: capability.Version("file")}}
			case "local-turn-reject", "local-turn-drop":
				c.BindLocalTurns(localTurns)
				return []capability.Registration{{
					Name: "local-agent", Version: capability.Version("local-agent"),
					Messages: []protocol.MessageType{
						protocol.MessageType_EXECUTION_CALL, protocol.MessageType_LOCAL_TURN_CONTROL,
						protocol.MessageType_LOCAL_TURN_RESULT, protocol.MessageType_IDE_COMMAND, protocol.MessageType_IDE_RESULT,
					},
					Operations: []string{"mcp.list", "mcp.call", "space.show", "thread.history", "session.export"},
					StudioStreams: map[string]capability.StudioStream{
						"agent-turn": {Priority: 1, Serve: AgentTurnHandler(localTurns)},
					},
				}, {
					Name: "file", Version: capability.Version("file"),
					PeerStreams: map[string]capability.PeerStream{
						"file": {Serve: c.ServeFilePeer, Admit: RecordFilePeerAdmission(manager)},
					},
				}}
			case "temp":
				return []capability.Registration{{
					Name: "file", Version: capability.Version("file"),
					Messages: []protocol.MessageType{
						protocol.MessageType_EXECUTION_CALL, protocol.MessageType_TEMP_PUBLICATION, protocol.MessageType_TEMP_PUBLICATION_RESULT,
						protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY,
					},
					Operations: []string{"env.cp"},
					Receipts:   []protocol.EnvOperationKey_Kind{protocol.EnvOperationKey_COPY},
					PeerStreams: map[string]capability.PeerStream{
						"file": {Serve: c.ServeFilePeer, Admit: RecordFilePeerAdmission(manager)},
					},
					Receive: map[protocol.MessageType]capability.MessageHandler{
						protocol.MessageType_TEMP_PUBLICATION_RESULT:     c.ReceiveTempPublicationResult,
						protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY: c.OperationReceiptHandler(nil, manager),
					},
				}}
			default:
				return nil
			}
		},
	})
	if mode == "reject" {
		if err == nil {
			_ = connection.Close()
			t.Fatal("registration succeeded, want rejection")
		}
		if !errors.Is(err, runtimeapi.ErrRegistrationRejected) {
			t.Fatalf("registration error = %v, want rejection", err)
		}
		writePeerFile(t, os.Getenv("DAEMON_REGISTRATION_READY_FILE"), []byte("rejected"))
		return
	}
	if err != nil {
		t.Fatalf("production Dial failed: %v", err)
	}
	defer connection.Close()

	initial, err := connection.ReceiveManagement(ctx)
	if err != nil {
		t.Fatalf("read initial server settings: %v", err)
	}
	if initial.GetMessageType() != protocol.MessageType_SETTINGS {
		t.Fatalf("initial control message = %v, want SETTINGS", initial.GetMessageType())
	}
	configuration, err := connection.ReceiveManagement(ctx)
	if err != nil || configuration.GetMessageType() != protocol.MessageType_ENVIRONMENT_CONFIG {
		t.Fatalf("expected initial ENVIRONMENT_CONFIG, got %v: %v", configuration, err)
	}
	facts := &protocol.HostInfo{
		OperatingSystem: protocol.OperatingSystem_LINUX, Architecture: protocol.Architecture_AMD64,
		TimeZone: proto.String("UTC"), UserName: proto.String("fixture"),
		HomeDirectory: proto.String("/var/empty"), TempDirectory: proto.String("/tmp"),
	}
	if err := connection.SendManagement(ctx, &protocol.Envelope{
		MessageType: protocol.MessageType_READY, EnvironmentId: initial.EnvironmentId,
		Payload: &protocol.Envelope_Ready{Ready: &protocol.Ready{
			DaemonVersion: proto.String("1.3.6"), HostInfo: facts,
			RuntimeStatus: &protocol.RuntimeSnapshot{Revision: proto.Int64(1), Status: &protocol.RuntimeBody{
				DaemonVersion: proto.String("1.3.6"),
				Configuration: &protocol.ConfigurationStatus{AppliedVersion: configuration.GetEnvironmentConfig().Version},
			}},
		}},
	}); err != nil {
		t.Fatalf("send READY: %v", err)
	}
	writePeerFile(t, os.Getenv("DAEMON_REGISTRATION_READY_FILE"), []byte("accepted"))

	if mode == "execution-studio" || mode == "execution-env" {
		checkExecutionInterop(t, ctx, connection, environmentID, mode)
		return
	}
	if localTurns != nil {
		serveRejectedLocalTurns(t, ctx, connection, mode == "local-turn-drop")
		return
	}

	modeChannel := make(chan error, 1)
	go func() {
		for {
			_, receiveErr := connection.ReceiveManagement(context.Background())
			if receiveErr != nil {
				modeChannel <- receiveErr
				return
			}
		}
	}()

	grantReported := false
	var initialGrantExpiry time.Time
	renewalReported := false
	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case receiveErr := <-modeChannel:
			if !errors.Is(receiveErr, io.EOF) {
				t.Logf("connection ended after server close: %v", receiveErr)
			}
			return
		case <-ticker.C:
			if (mode == "grant-replay" && !grantReported) ||
				(mode == "grant-renewal" && !renewalReported) {
				sequence, expiry, applied, grantErr := retainedStudioGrantState(connection)
				if grantErr != nil {
					t.Fatal(grantErr)
				}
				if applied && mode == "grant-replay" {
					appendInteropEvent(t, "GRANT")
					grantReported = true
				}
				if applied && mode == "grant-renewal" {
					if initialGrantExpiry.IsZero() && sequence >= 1 {
						initialGrantExpiry = expiry
						appendInteropEvent(t, "GRANT")
					} else if sequence >= 2 && expiry.After(initialGrantExpiry) {
						appendInteropEvent(t, "RENEWED")
						renewalReported = true
					}
				}
			}
			if _, statErr := os.Stat(os.Getenv("DAEMON_REGISTRATION_RELEASE_FILE")); statErr == nil {
				if closeErr := connection.Close(); closeErr != nil {
					t.Fatalf("close production connection: %v", closeErr)
				}
				return
			}
		case <-ctx.Done():
			t.Fatal("timed out waiting for Java endpoint lifecycle")
		}
	}
}

// Any attempt to call a native host in these scenarios fails the test.
type noLocalLaunch struct{ localagent.LocalRuntimeHost }

func (noLocalLaunch) Probe(_ context.Context, runtime string) (localagent.ProbeResult, error) {
	return localagent.ProbeResult{Runtime: runtime, Installed: true, Supported: true, Version: "2.2.7"}, nil
}

func serveRejectedLocalTurns(t *testing.T, ctx context.Context, connection *ControlConnection, dropStart bool) {
	t.Helper()
	defer connection.Close()
	type received struct {
		envelope *protocol.Envelope
		err      error
	}
	incoming := make(chan received, 1)
	go func() {
		for {
			envelope, err := connection.ReceiveBusiness(ctx)
			select {
			case incoming <- received{envelope: envelope, err: err}:
			case <-ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()

	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case item := <-incoming:
			if item.err != nil {
				return
			}
			envelope := item.envelope
			if envelope.GetMessageType() == protocol.MessageType_IDE_COMMAND &&
				envelope.GetIdeCommand().GetAction() == protocol.IdeAction_LIST_VIEWS {
				// Studio reviews IDE access on READY. This host has an initial, empty view snapshot.
				if err := connection.SendBusiness(ctx, &protocol.Envelope{
					MessageType:   protocol.MessageType_IDE_RESULT,
					EnvironmentId: proto.Int64(connection.environmentID),
					InvocationId:  envelope.InvocationId,
					Payload: &protocol.Envelope_IdeResult{IdeResult: &protocol.IdeResult{
						Ok: proto.Bool(true), Revision: proto.Int64(0),
					}},
				}); err != nil {
					t.Fatalf("send empty IDE snapshot: %v", err)
				}
				continue
			}
			if envelope.GetMessageType() != protocol.MessageType_LOCAL_TURN_CONTROL {
				t.Fatalf("unexpected control message %v", envelope.GetMessageType())
			}
			control := envelope.GetLocalTurnControl()
			if control.GetStart() != nil {
				appendInteropEvent(t, "START")
				if dropStart {
					// Drop before admission, leaving only the Studio's durable offer.
					continue
				}
			}
			if control.GetAttach().GetSealIfUnstarted() {
				appendInteropEvent(t, "SEAL")
			}
			if err := connection.DispatchLocalTurn(
				control,
				func(admit func(bool) *protocol.LocalTurnResult) *protocol.LocalTurnResult {
					return admit(false)
				},
			); err != nil {
				t.Fatalf("dispatch local-turn control: %v", err)
			}
		case <-ticker.C:
			if _, err := os.Stat(os.Getenv("DAEMON_REGISTRATION_RELEASE_FILE")); err == nil {
				return
			}
		case <-ctx.Done():
			t.Fatal("timed out waiting for local-turn rejection fixture release")
		}
	}
}

func retainedStudioGrantState(connection *ControlConnection) (uint64, time.Time, bool, error) {
	connection.grantMu.Lock()
	defer connection.grantMu.Unlock()
	var subjectKey string
	var streamGrant *grantEntry
	for id, grant := range connection.grants {
		if id.kind == "file" && id.reference == "5cbf38c5-6a86-4ba3-9d3f-1234567890ab" {
			subjectKey = id.subject
			streamGrant = grant
			break
		}
	}
	if streamGrant == nil {
		return connection.grantSequence, time.Time{}, false, nil
	}
	if len(subjectKey) != 32 {
		return 0, time.Time{}, false, errors.New("retained Studio grant has an invalid Noise subject")
	}
	if connection.grants[grantID{subject: subjectKey}] == nil {
		return 0, time.Time{}, false, errors.New("retained Studio file grant lacks its implied connection grant")
	}
	return connection.grantSequence, streamGrant.expiry, true, nil
}

func appendInteropEvent(t *testing.T, event string) {
	t.Helper()
	file, err := os.OpenFile(os.Getenv("DAEMON_REGISTRATION_EVENTS_FILE"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := file.WriteString(event + "\n"); err != nil {
		_ = file.Close()
		t.Fatal(err)
	}
	if err := file.Close(); err != nil {
		t.Fatal(err)
	}
}

func rejectOpenBeforeAuth(t *testing.T, environmentID int64) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	wsURL, err := daemonWebSocketURL(
		os.Getenv("DAEMON_REGISTRATION_STUDIO_URL"),
		environmentID,
	)
	if err != nil {
		t.Fatal(err)
	}
	conn, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{
		CompressionMode: websocket.CompressionDisabled,
	})
	if err != nil {
		t.Fatalf("WebSocket dial failed: %v", err)
	}
	defer conn.CloseNow()

	pinned, err := base64.StdEncoding.Strict().DecodeString(os.Getenv("DAEMON_REGISTRATION_STUDIO_KEY"))
	if err != nil || len(pinned) != 32 {
		t.Fatal("invalid pinned Studio key")
	}
	staticKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	handshake, err := noise.NewHandshakeState(noise.Config{
		CipherSuite:   noise.NewCipherSuite(noise.DH25519, noise.CipherChaChaPoly, noise.HashSHA256),
		Pattern:       noise.HandshakeIK,
		Initiator:     true,
		Prologue:      []byte("kk-studio-mux/1"),
		StaticKeypair: staticKey,
		PeerStatic:    pinned,
	})
	if err != nil {
		t.Fatal(err)
	}
	message, _, _, err := handshake.WriteMessage(nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := writeNoiseRecord(ctx, conn, message); err != nil {
		t.Fatal(err)
	}
	response, err := readNoiseRecord(ctx, conn)
	if err != nil {
		t.Fatalf("read Noise response: %v", err)
	}
	if len(response) != 48 {
		t.Fatalf("responder handshake length = %d, want 48", len(response))
	}
	payload, send, receive, err := handshake.ReadMessage(nil, response)
	if err != nil || len(payload) != 0 || !bytes.Equal(handshake.PeerStatic(), pinned) {
		t.Fatalf("invalid Noise response (payload %d): %v", len(payload), err)
	}

	open, err := mux.EncodeFrame(mux.Frame{
		Type: mux.Open, StreamID: 1, Payload: []byte{7, 'c', 'o', 'n', 't', 'r', 'o', 'l'},
	})
	if err != nil {
		t.Fatal(err)
	}
	protected, err := send.Encrypt(nil, nil, open)
	if err != nil {
		t.Fatal(err)
	}
	if err := writeNoiseRecord(ctx, conn, protected); err != nil {
		t.Fatal(err)
	}

	response, err = readNoiseRecord(ctx, conn)
	if err == nil {
		plain, decryptErr := receive.Decrypt(nil, nil, response)
		if decryptErr != nil {
			t.Fatalf("decrypt rejection: %v", decryptErr)
		}
		frame, decodeErr := mux.DecodeFrame(plain)
		if decodeErr != nil {
			t.Fatalf("decode rejection: %v", decodeErr)
		}
		if frame.Type != mux.GoAway || len(frame.Payload) < 8 ||
			mux.Code(binary.BigEndian.Uint32(frame.Payload[4:8])) != mux.ProtocolError {
			t.Fatalf("rejection frame = %#v, want GOAWAY(PROTOCOL_ERROR)", frame)
		}
	} else if ctx.Err() != nil {
		t.Fatalf("timed out waiting for pre-AUTH rejection: %v", err)
	}
	writePeerFile(t, os.Getenv("DAEMON_REGISTRATION_READY_FILE"), []byte("rejected"))
}

func writeNoiseRecord(ctx context.Context, conn *websocket.Conn, message []byte) error {
	if len(message) == 0 || len(message) > 65535 {
		return errors.New("invalid Noise record size")
	}
	record := make([]byte, 2+len(message))
	binary.BigEndian.PutUint16(record[:2], uint16(len(message)))
	copy(record[2:], message)
	return conn.Write(ctx, websocket.MessageBinary, record)
}

func readNoiseRecord(ctx context.Context, conn *websocket.Conn) ([]byte, error) {
	typ, reader, err := conn.Reader(ctx)
	if err != nil {
		return nil, err
	}
	if typ != websocket.MessageBinary {
		return nil, errors.New("Noise record must be a binary WebSocket message")
	}
	record, err := io.ReadAll(reader)
	if err != nil {
		return nil, err
	}
	if len(record) < 3 || int(binary.BigEndian.Uint16(record[:2])) != len(record)-2 {
		return nil, errors.New("invalid length-prefixed Noise record")
	}
	return record[2:], nil
}

func writePeerFile(t *testing.T, name string, data []byte) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(name), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(name, data, 0600); err != nil {
		t.Fatal(err)
	}
}
