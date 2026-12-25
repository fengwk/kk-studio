package transport

import (
	"context"
	"crypto/rand"
	"errors"
	"io"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/flynn/noise"
	"github.com/pion/ice/v4"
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

// A direct route retires while its last stream still has data queued for a slow peer.
func TestRetiredDirectRouteDeliversItsTailOverSlowLink(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	carrier, remote := webRTCPair(t, ctx, slowUDPMux(t))
	accepted := make(chan *mux.Session, 1)
	go func() {
		session, err := mux.Accept(ctx, carrierNetConn{remote}, mux.Config{MaxRecordSize: remote.maxMessageSize})
		if err != nil {
			t.Error(err)
		}
		accepted <- session
	}()
	sender, err := mux.Dial(ctx, carrierNetConn{carrier}, mux.Config{MaxRecordSize: carrier.maxMessageSize})
	if err != nil {
		t.Fatal(err)
	}
	receiver := <-accepted
	out, err := sender.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	in, err := receiver.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(in.Accept(nil), in.CloseWrite()); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadAll(out); err != nil {
		t.Fatal(err)
	}

	const tail = 200 * 1024
	if err := sender.Retire(); err != nil {
		t.Fatal(err)
	}
	if _, err := out.Write(make([]byte, tail)); err != nil {
		t.Fatal(err)
	}
	if err := out.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if got, err := io.ReadAll(in); err != nil || len(got) != tail {
		t.Fatalf("read %d of %d final bytes, %v", len(got), tail, err)
	}
	<-receiver.Done()
	if err := receiver.Err(); err != io.EOF {
		t.Fatalf("receiver ended with %v, want io.EOF", err)
	}
	<-carrier.closed
	<-remote.closed
}

// A record nobody reads any more must not keep the channel from closing.
func TestWebRTCCloseWriteDropsUnreadInput(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	carrier, remote := webRTCPair(t, ctx, nil)
	if _, err := remote.Write([]byte{0, 3, 1, 2, 3}); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(carrier, make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	if err := carrier.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadAll(remote); err != nil {
		t.Fatalf("remote read = %v, want io.EOF", err)
	}
	select {
	case <-carrier.Context().Done():
	case <-ctx.Done():
		t.Fatal("channel stayed open")
	}
}

func webRTCPair(t *testing.T, ctx context.Context, answerer ice.UDPMux) (offered, answered *webRTCCarrier) {
	t.Helper()
	remote := make(chan *webRTCCarrier, 1)
	offered, err := offerWebRTCWithUDPMux(ctx, nil, func(ctx context.Context, offer string) (string, error) {
		answer := make(chan string, 1)
		go func() {
			carrier, err := answerWebRTCWithUDPMux(ctx, nil, offer, func(sdp string) error {
				answer <- sdp
				return nil
			}, answerer)
			if err != nil {
				t.Error(err)
			}
			remote <- carrier
		}()
		select {
		case sdp := <-answer:
			return sdp, nil
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = offered.Close() })
	if answered = <-remote; answered == nil {
		t.Fatal("no answering carrier")
	}
	t.Cleanup(func() { _ = answered.Close() })
	return offered, answered
}

// slowUDPMux receives about 100 KB/s, so queued records need seconds to arrive.
func slowUDPMux(t *testing.T) ice.UDPMux {
	t.Helper()
	conn, err := net.ListenPacket("udp4", "0.0.0.0:0")
	if err != nil {
		t.Fatal(err)
	}
	link := &slowLink{PacketConn: conn, packets: make(chan slowPacket, 1<<14)}
	received := make(chan struct{})
	go func() {
		defer close(received)
		link.receive()
	}()
	udpMux := ice.NewUDPMuxDefault(ice.UDPMuxParams{UDPConn: link})
	t.Cleanup(func() {
		_ = udpMux.Close()
		<-received
	})
	return udpMux
}

type slowPacket struct {
	data []byte
	from net.Addr
}

type slowLink struct {
	net.PacketConn
	packets chan slowPacket
}

func (l *slowLink) receive() {
	defer close(l.packets)
	for {
		data := make([]byte, 1<<11)
		n, from, err := l.PacketConn.ReadFrom(data)
		if err != nil {
			return
		}
		l.packets <- slowPacket{data[:n], from}
	}
}

func (l *slowLink) ReadFrom(p []byte) (int, net.Addr, error) {
	packet, ok := <-l.packets
	if !ok {
		return 0, nil, net.ErrClosed
	}
	time.Sleep(time.Duration(len(packet.data)) * 10 * time.Microsecond)
	return copy(p, packet.data), packet.from, nil
}
