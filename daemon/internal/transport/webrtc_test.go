package transport

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/flynn/noise"
)

// Exercise real ICE/SCTP in one host, then run the existing Noise/Mux file echo
// and ticket consumption on top. Failure cases must fail at AUTH, not at ICE.
func TestWebRTCNoiseFileProbe(t *testing.T) {
	for _, name := range []string{"success", "wrong ticket", "expired ticket"} {
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			source, target := relayTestKey(t), relayTestKey(t)
			secret := relayTestSecret(t)
			expiry := time.Now().Add(time.Minute)
			if name == "expired ticket" {
				expiry = time.Now().Add(-time.Second)
			}
			auth := webRTCTestAuth(source.Public, target, secret, expiry)
			if name == "wrong ticket" {
				secret = relayTestSecret(t)
			}

			sdp := make(chan string, 1)
			answered := make(chan error, 1)
			carrier, err := offerWebRTC(ctx, nil, func(ctx context.Context, offer string) (string, error) {
				go func() {
					peer, err := newWebRTCCarrier(nil, 4096)
					if err == nil {
						defer peer.Close()
						err = peer.answer(ctx, offer, func(answer string) error {
							sdp <- answer
							return nil
						})
					}
					if err == nil {
						err = webRTCTestServe(ctx, peer, auth)
					}
					answered <- err
				}()
				select {
				case answer := <-sdp:
					return answer, nil
				case <-ctx.Done():
					return "", ctx.Err()
				}
			})
			if err != nil {
				t.Fatalf("WebRTC offer: %v", err)
			}
			defer carrier.Close()
			if carrier.maxMessageSize != 4096 {
				t.Fatalf("expected 4096-byte SCTP limit, got %d", carrier.maxMessageSize)
			}
			session, err := mux.Dial(ctx, carrier, mux.Config{
				Noise: &mux.NoiseConfig{StaticKey: source, PeerStatic: target.Public}, AuthPayload: secret,
				MaxRecordSize: carrier.maxMessageSize,
			})
			if name != "success" {
				var problem *mux.Error
				if !errors.As(err, &problem) || problem.Code != mux.Unauthorized {
					t.Fatalf("Noise AUTH should be unauthorized: %v", err)
				}
				if err := <-answered; !errors.As(err, &problem) || problem.Code != mux.Unauthorized {
					t.Fatalf("responder did not reject AUTH: %v", err)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			defer session.Close()
			file, err := session.OpenStream(ctx, "file", nil, 2)
			if err == nil {
				_, err = file.WaitOpen(ctx)
			}
			if err != nil {
				t.Fatal(err)
			}
			want := bytes.Repeat([]byte("rtc-file"), 8192)
			stop := context.AfterFunc(ctx, func() { _ = session.Close() })
			defer stop()
			if _, err := file.Write(want); err != nil {
				t.Fatal(err)
			}
			if err := file.CloseWrite(); err != nil {
				t.Fatal(err)
			}
			got, err := io.ReadAll(file)
			if err != nil || !bytes.Equal(got, want) {
				t.Fatalf("file echo: got %d bytes; error %v", len(got), err)
			}
			if err := session.Close(); err != nil {
				t.Fatal(err)
			}
			if err := <-answered; err != nil {
				t.Fatal(err)
			}
		})
	}
}

func webRTCTestAuth(source []byte, target noise.DHKey, secret []byte, expiry time.Time) mux.Config {
	request := relayTestRequest(source, target.Public, secret)
	return mux.Config{
		Noise: &mux.NoiseConfig{StaticKey: target},
		Authenticate: func(_ context.Context, peer, payload []byte) ([]byte, error) {
			if !bytes.Equal(peer, source) || len(payload) != 32 || !digestMatches(request.TicketRef, payload) ||
				!consumeRelayTicketScopedAt(request.TicketRef, expiry.UnixMilli(), false, time.Now()) {
				return nil, errors.New("test ticket authentication rejected")
			}
			return nil, nil
		},
	}
}

func webRTCTestServe(ctx context.Context, carrier *webRTCCarrier, auth mux.Config) error {
	auth.MaxRecordSize = carrier.maxMessageSize
	session, err := mux.Accept(ctx, carrier, auth)
	if err != nil {
		return err
	}
	defer session.Close()
	file, err := session.AcceptStream(ctx)
	if err != nil {
		return err
	}
	if file.Type() != "file" {
		return errors.New("expected file probe")
	}
	echoRelayFile(ctx, file, relayRequest{})
	// The browser/test client closes after observing FIN. Closing sooner can
	// discard SCTP packets still buffered below Mux.
	select {
	case <-session.Done():
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Opt-in stdio fixture for Playwright; the advertised SCTP limit deliberately
// requires the browser to split DATA at a size smaller than its default.
func TestWebRTCBrowserPeer(t *testing.T) {
	if os.Getenv("KK_WEBRTC_BROWSER_PEER") != "1" {
		t.Skip("only run by the Chromium WebRTC spec")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	target, secret := relayTestKey(t), relayTestSecret(t)
	enc, dec := json.NewEncoder(os.Stdout), json.NewDecoder(os.Stdin)
	if err := enc.Encode(struct{ Target, Secret []byte }{target.Public, secret}); err != nil {
		t.Fatal(err)
	}
	var offer struct {
		SDP    string
		Source []byte
	}
	if err := dec.Decode(&offer); err != nil {
		t.Fatal(err)
	}
	carrier, err := newWebRTCCarrier(nil, 4096)
	if err != nil {
		t.Fatal(err)
	}
	defer carrier.Close()
	if err := carrier.answer(ctx, offer.SDP, func(answer string) error { return enc.Encode(answer) }); err != nil {
		t.Fatal(err)
	}
	if err := webRTCTestServe(ctx, carrier, webRTCTestAuth(offer.Source, target, secret, time.Now().Add(time.Minute))); err != nil {
		t.Fatal(err)
	}
}
