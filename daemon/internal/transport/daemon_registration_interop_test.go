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
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

// TestDaemonRegistrationInteropPeer is launched by the Java production-endpoint interop test.
func TestDaemonRegistrationInteropPeer(t *testing.T) {
	if os.Getenv("DAEMON_REGISTRATION_TEST_MODE") == "" {
		t.Skip("started by the Java daemon endpoint interop test")
	}

	mode := os.Getenv("DAEMON_REGISTRATION_TEST_MODE")
	if mode == "preauth-open" {
		rejectOpenBeforeAuth(t)
		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	var manager *temp.Manager
	if mode == "temp" {
		var err error
		manager, err = temp.Open(t.TempDir(), os.Getenv("DAEMON_REGISTRATION_ENVIRONMENT_ID"))
		if err != nil {
			t.Fatal(err)
		}
	}
	connection, err := Dial(ctx, DialConfig{
		Applied:         config.DaemonConfig{EnvironmentID: os.Getenv("DAEMON_REGISTRATION_ENVIRONMENT_ID")},
		Origin:          os.Getenv("DAEMON_REGISTRATION_STUDIO_URL"),
		InstanceID:      os.Getenv("DAEMON_REGISTRATION_INSTANCE_ID"),
		Token:           os.Getenv("DAEMON_REGISTRATION_TOKEN"),
		StudioPublicKey: os.Getenv("DAEMON_REGISTRATION_STUDIO_KEY"),
		Temp:            manager,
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

	initial, err := connection.Receive(ctx)
	if err != nil {
		t.Fatalf("read initial server settings: %v", err)
	}
	if initial.GetMessageType() != protocol.MessageType_SETTINGS {
		t.Fatalf("initial control message = %v, want SETTINGS", initial.GetMessageType())
	}
	configuration, err := connection.Receive(ctx)
	if err != nil || configuration.GetMessageType() != protocol.MessageType_ENVIRONMENT_CONFIG {
		t.Fatalf("expected initial ENVIRONMENT_CONFIG, got %v: %v", configuration, err)
	}
	facts := &protocol.HostInfo{
		OperatingSystem: protocol.OperatingSystem_LINUX, Architecture: protocol.Architecture_AMD64,
		TimeZone: proto.String("UTC"), UserName: proto.String("fixture"),
		HomeDirectory: proto.String("/var/empty"), TempDirectory: proto.String("/tmp"),
	}
	if err := connection.Send(ctx, &protocol.Envelope{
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

	modeChannel := make(chan error, 1)
	go func() {
		for {
			_, receiveErr := connection.Receive(context.Background())
			if receiveErr != nil {
				modeChannel <- receiveErr
				return
			}
		}
	}()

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

func rejectOpenBeforeAuth(t *testing.T) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	wsURL, err := daemonWebSocketURL(
		os.Getenv("DAEMON_REGISTRATION_STUDIO_URL"),
		os.Getenv("DAEMON_REGISTRATION_ENVIRONMENT_ID"),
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
