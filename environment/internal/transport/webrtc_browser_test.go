package transport

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"os"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/flynn/noise"
)

type browserWebRTCOffer struct {
	SDP    string
	Source string
}

type browserWebRTCCredentials struct {
	Target string
	Secret string
}

// TestWebRTCBrowserPeer is a subprocess fixture for the Chromium WebRTC test.
// Its stdin/stdout carry signaling only; application bytes stay on DataChannel.
func TestWebRTCBrowserPeer(t *testing.T) {
	if os.Getenv("KK_WEBRTC_BROWSER_PEER") != "1" {
		t.Skip("browser peer fixture is enabled only by its Playwright test")
	}

	staticKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	secret := make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		t.Fatal(err)
	}
	credentials := browserWebRTCCredentials{
		Target: base64.StdEncoding.EncodeToString(staticKey.Public),
		Secret: base64.StdEncoding.EncodeToString(secret),
	}
	if err := json.NewEncoder(os.Stdout).Encode(credentials); err != nil {
		t.Fatal(err)
	}

	var offer browserWebRTCOffer
	if err := json.NewDecoder(os.Stdin).Decode(&offer); err != nil {
		t.Fatal(err)
	}
	source, err := base64.StdEncoding.DecodeString(offer.Source)
	if err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	carrier, err := newWebRTCCarrierWithUDPMux(nil, 4096, slowUDPMux(t))
	if err != nil {
		t.Fatal(err)
	}
	if err := carrier.answer(ctx, offer.SDP, func(answer string) error {
		return json.NewEncoder(os.Stdout).Encode(answer)
	}); err != nil {
		_ = carrier.Close()
		t.Fatal(err)
	}

	session, err := mux.Accept(ctx, carrierNetConn{carrier}, mux.Config{
		Noise:         &mux.NoiseConfig{StaticKey: staticKey},
		MaxRecordSize: carrier.maxMessageSize,
		Authenticate: func(_ context.Context, peerStatic, payload []byte) ([]byte, error) {
			if !equalBytes(peerStatic, source) || !equalBytes(payload, secret) {
				return nil, errors.New("browser peer identity or AUTH payload mismatch")
			}
			return nil, nil
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer session.Close()

	stream, err := session.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if stream.Type() != "file" || stream.Priority() != 2 {
		t.Fatalf("unexpected stream type/priority: %q/%d", stream.Type(), stream.Priority())
	}
	if err := stream.Accept(nil); err != nil {
		t.Fatal(err)
	}
	if _, err := io.CopyN(stream, stream, 65_536); err != nil {
		t.Fatal(err)
	}
	if err := stream.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if rest, err := io.ReadAll(stream); err != nil || len(rest) != 200*1024 {
		t.Fatalf("read %d final bytes, %v", len(rest), err)
	}
	<-session.Done()
}

func equalBytes(left, right []byte) bool {
	if len(left) != len(right) {
		return false
	}
	var diff byte
	for i := range left {
		diff |= left[i] ^ right[i]
	}
	return diff == 0
}
