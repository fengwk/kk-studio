package transport

import (
	"context"
	"crypto/rand"
	"errors"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/flynn/noise"
)

func TestP2PWebRTCNoiseAdmission(t *testing.T) {
	for _, test := range []struct {
		name    string
		granted bool
	}{
		{name: "connection grant", granted: true},
		{name: "no connection grant", granted: false},
	} {
		t.Run(test.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			initiator, err := noise.DH25519.GenerateKeypair(rand.Reader)
			if err != nil {
				t.Fatal(err)
			}
			responder, err := noise.DH25519.GenerateKeypair(rand.Reader)
			if err != nil {
				t.Fatal(err)
			}
			accepted := make(chan error, 1)
			returnAnswer := make(chan string, 1)
			carrier, err := offerWebRTCWithUDPMux(ctx, nil, func(ctx context.Context, offer string) (string, error) {
				go func() {
					remote, err := newWebRTCCarrierWithUDPMux(nil, webRTCRecordLimit, nil)
					if remote != nil {
						defer remote.Close()
					}
					if err == nil {
						err = remote.answer(ctx, offer, func(answer string) error {
							returnAnswer <- answer
							return nil
						})
					}
					var remoteSession *mux.Session
					if err == nil {
						remoteSession, err = mux.Accept(ctx, carrierNetConn{remote}, mux.Config{
							Noise: &mux.NoiseConfig{StaticKey: responder}, MaxRecordSize: remote.maxMessageSize,
							Authenticate: func(_ context.Context, peer, payload []byte) ([]byte, error) {
								if len(payload) != 0 || string(peer) != string(initiator.Public) || !test.granted {
									return nil, errors.New("connection grant missing or peer mismatch")
								}
								return nil, nil
							},
						})
					}
					accepted <- err
					if remoteSession != nil {
						<-remoteSession.Done()
						_ = remoteSession.Close()
					}
				}()
				select {
				case answer := <-returnAnswer:
					return answer, nil
				case <-ctx.Done():
					return "", ctx.Err()
				}
			}, nil)
			if err != nil {
				t.Fatalf("WebRTC signaling: %v", err)
			}
			session, dialErr := mux.Dial(ctx, carrierNetConn{carrier}, mux.Config{
				Noise: &mux.NoiseConfig{StaticKey: initiator, PeerStatic: responder.Public}, MaxRecordSize: carrier.maxMessageSize,
			})
			if test.granted {
				if dialErr != nil {
					t.Fatalf("Noise/Mux setup failed: %v", dialErr)
				}
				_ = session.Close()
				if err := <-accepted; err != nil {
					t.Fatalf("responder rejected authorized peer: %v", err)
				}
				return
			}
			var problem *mux.Error
			if !errors.As(dialErr, &problem) || problem.Code != mux.Unauthorized {
				t.Fatalf("expected unauthorized Noise AUTH, got %v", dialErr)
			}
			if acceptErr := <-accepted; !errors.As(acceptErr, &problem) || problem.Code != mux.Unauthorized {
				t.Fatalf("responder did not reject unauthorized peer: %v", acceptErr)
			}
		})
	}
}
