package transport

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
)

// TestRelayCrossLanguageFileProbe is launched as a standalone test binary by the
// Java relay integration test. The Go source uses OpenRelay while the target uses
// serveRelay; Java Studio sits between their two plaintext outer Mux sessions.
// Target-only mode runs the Temp wire contract with synthetic trusted grants.
func TestRelayCrossLanguageFileProbe(t *testing.T) {
	sourceAddress := os.Getenv("KK_RELAY_SOURCE_ADDR")
	targetOnly := os.Getenv("KK_RELAY_TARGET_ONLY") == "1"
	if sourceAddress == "" && !targetOnly {
		t.Skip("launched only by RelayBridgeCrossLanguageTest")
	}

	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	targetKey := relayTestKey(t)
	const environmentID = "123e4567-e89b-42d3-a456-426614174000"
	const instanceID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	const generation = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()

	serveFile := echoRelayFile
	if targetOnly {
		serveFile = tempRelayFixture(t, environmentID)
	}
	targetDone := make(chan error, 1)
	go func() {
		conn, acceptErr := listener.Accept()
		if acceptErr != nil {
			targetDone <- acceptErr
			return
		}
		defer conn.Close()
		target, acceptErr := mux.Accept(ctx, conn, mux.Config{})
		if acceptErr != nil {
			targetDone <- acceptErr
			return
		}
		defer target.Close()
		stream, acceptErr := target.AcceptStream(ctx)
		if acceptErr != nil {
			targetDone <- acceptErr
			return
		}
		serveRelay(ctx, stream, targetKey, environmentID, instanceID, generation, serveFile)
		targetDone <- nil
	}()

	sourceKey, err := processNoiseKey()
	if err != nil {
		t.Fatal(err)
	}
	fmt.Printf("READY|%s|%s|%s|%s|%s|%s\n",
		listener.Addr().String(),
		base64.RawURLEncoding.EncodeToString(targetKey.Public),
		base64.RawURLEncoding.EncodeToString(sourceKey.Public),
		environmentID, instanceID, generation)
	if targetOnly {
		select {
		case err := <-targetDone:
			if err != nil {
				t.Fatalf("target relay handler failed: %v", err)
			}
		case <-ctx.Done():
			t.Fatal("timed out waiting for target relay handler")
		}
		return
	}

	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", sourceAddress)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	source, err := mux.Dial(ctx, conn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer source.Close()

	secret := relayTestSecret(t)
	digest := sha256.Sum256(secret)
	inner, err := (&ControlConnection{
		session: source, environmentID: environmentID, instanceID: instanceID,
		generation: generation, localKey: sourceKey,
	}).OpenRelay(ctx, RelayTicket{
		TicketRef:           base64.RawURLEncoding.EncodeToString(digest[:]),
		Ticket:              base64.RawURLEncoding.EncodeToString(secret),
		TargetEnvironmentID: environmentID, TargetInstanceID: instanceID,
		TargetGeneration: generation,
		TargetPublicKey:  base64.RawURLEncoding.EncodeToString(targetKey.Public),
	}, "FILE")
	if err != nil {
		t.Fatalf("production OpenRelay failed: %v", err)
	}
	defer inner.Close()

	file, err := inner.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := file.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	want := []byte("studio-java-go-file-probe")
	if _, err := file.Write(want); err != nil {
		t.Fatal(err)
	}
	if err := file.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len(want))
	if _, err := io.ReadFull(file, got); err != nil {
		t.Fatalf("read FILE echo: %v", err)
	}
	if !bytes.Equal(got, want) {
		t.Fatalf("FILE echo = %q, want %q", got, want)
	}
	if err := inner.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-targetDone:
		if err != nil {
			t.Fatalf("target relay handler failed: %v", err)
		}
	case <-ctx.Done():
		t.Fatal("timed out waiting for target relay handler")
	}
}

func tempRelayFixture(t *testing.T, environmentID string) func(context.Context, *mux.Stream, relayRequest) {
	t.Helper()
	manager, err := temp.Open(t.TempDir(), environmentID)
	if err != nil {
		t.Fatal(err)
	}
	grant := tempFileGrant{cwd: t.TempDir(), operationID: "77777777-7777-4777-8777-777777777777",
		key: fmt.Sprintf("%x", sha256.Sum256([]byte("browser relay interop scope")))}
	return func(ctx context.Context, stream *mux.Stream, _ relayRequest) {
		var open tempFileOpen
		if decodeTempFileOpen(stream.Params(), &open) && open.Mode == "read" {
			publication, _, _, err := manager.LookupUpload(grant.key)
			if err != nil {
				_ = stream.Reset(mux.Unauthorized)
				return
			}
			serveTempFile(ctx, stream, manager, tempFileGrant{entryID: publication.EntryID}, nil)
			return
		}
		serveTempFile(ctx, stream, manager, grant, func(_ context.Context, publication temp.Receipt, _, _ string) (string, error) {
			if publication.Size == 0 {
				return "", errors.New("interop fixture expects a non-empty attachment")
			}
			return "66666666-6666-4666-8666-666666666666", nil
		})
	}
}
