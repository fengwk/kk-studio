package transport

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/flynn/noise"
)

func TestRelayNestedNoiseFileProbe(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	sourceKey, targetKey := relayTestKey(t), relayTestKey(t)
	secret := relayTestSecret(t)
	request := relayTestRequest(sourceKey.Public, targetKey.Public, secret)
	left, right := net.Pipe()
	outer, studio := relayTestOuter(t, ctx, left, right)
	defer outer.Close()
	defer studio.Close()
	go acceptRelayForTest(ctx, studio, targetKey, request)
	params, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	outerRelay, err := outer.OpenStream(ctx, "relay", params, relayPriority)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := outerRelay.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	inner, err := mux.Dial(ctx, outerRelay, mux.Config{
		Noise: &mux.NoiseConfig{StaticKey: sourceKey, PeerStatic: targetKey.Public}, AuthPayload: secret,
	})
	if err != nil {
		t.Fatalf("inner Noise AUTH failed: %v", err)
	}
	defer inner.Close()
	// A FILE grant may never open an exec stream, even on an authenticated inner session.
	exec, err := inner.OpenStream(ctx, "exec", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := exec.WaitOpen(ctx); err == nil {
		t.Fatal("FILE ticket accepted an exec stream")
	}
	file, err := inner.OpenStream(ctx, "file", nil, 2)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := file.WaitOpen(ctx); err != nil {
		t.Fatal(err)
	}
	want := []byte("relay-file-probe")
	if _, err := file.Write(want); err != nil {
		t.Fatal(err)
	}
	if err := file.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	got, err := io.ReadAll(file)
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != string(want) {
		t.Fatalf("file echo = %q, want %q", got, want)
	}
	if err := inner.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestRelayNestedNoiseRejectsWrongCredentialAndPeer(t *testing.T) {
	for _, test := range []struct {
		name        string
		wrongSecret bool
		wrongPeer   bool
	}{
		{name: "wrong secret", wrongSecret: true},
		{name: "wrong peer", wrongPeer: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			sourceKey, targetKey := relayTestKey(t), relayTestKey(t)
			presentedKey := sourceKey
			if test.wrongPeer {
				presentedKey = relayTestKey(t)
			}
			secret := relayTestSecret(t)
			request := relayTestRequest(sourceKey.Public, targetKey.Public, secret)
			left, right := net.Pipe()
			outer, studio := relayTestOuter(t, ctx, left, right)
			defer outer.Close()
			defer studio.Close()
			go acceptRelayForTest(ctx, studio, targetKey, request)
			params, err := json.Marshal(request)
			if err != nil {
				t.Fatal(err)
			}
			outerRelay, err := outer.OpenStream(ctx, "relay", params, relayPriority)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := outerRelay.WaitOpen(ctx); err != nil {
				t.Fatal(err)
			}
			credential := secret
			if test.wrongSecret {
				credential = relayTestSecret(t)
			}
			inner, err := mux.Dial(ctx, outerRelay, mux.Config{
				Noise: &mux.NoiseConfig{StaticKey: presentedKey, PeerStatic: targetKey.Public}, AuthPayload: credential,
			})
			if err == nil {
				_ = inner.Close()
				t.Fatal("accepted incorrect relay AUTH identity or secret")
			}
		})
	}
}

func TestRelayRejectsInvalidTicketAndIdentity(t *testing.T) {
	if validTicketRef("bad") {
		t.Fatal("accepted malformed ticket reference")
	}
	ref := base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	if consumeRelayTicketScopedAt(ref, time.Now().Add(-time.Second).UnixMilli(), false, time.Now()) {
		t.Fatal("reserved expired ticket")
	}
	if _, err := decodeRelayKey(base64.RawURLEncoding.EncodeToString(make([]byte, 31))); err == nil {
		t.Fatal("accepted short relay public key")
	}
}

func TestRelayRejectsStaleTargetGenerationBeforeAck(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	source, target := relayTestKey(t), relayTestKey(t)
	request := relayTestRequest(source.Public, target.Public, relayTestSecret(t))
	left, right := net.Pipe()
	outer, studio := relayTestOuter(t, ctx, left, right)
	defer outer.Close()
	defer studio.Close()
	go acceptRelayForTest(ctx, studio, target, request)
	request.Target.Generation = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
	params, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	stream, err := outer.OpenStream(ctx, "relay", params, relayPriority)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := stream.WaitOpen(ctx); err == nil || ctx.Err() != nil {
		t.Fatalf("stale generation was not promptly rejected: %v", err)
	}
}

func TestScopedRelayTicketAllowsSkewAndKeepsReplayLifetime(t *testing.T) {
	now := time.Now()
	expired := now.Add(-5 * time.Second).UnixMilli()
	if relayTicketTimeValid(expired, false, now) || !relayTicketTimeValid(expired, true, now) {
		t.Fatal("scoped AUTH expiry did not apply the approved skew exclusively")
	}
	secret := relayTestSecret(t)
	digest := sha256.Sum256(secret)
	ref := base64.RawURLEncoding.EncodeToString(digest[:])
	if !consumeRelayTicketScopedAt(ref, expired, true, now) {
		t.Fatal("scoped replay cache rejected ticket inside skew")
	}
	if consumeRelayTicketScopedAt(ref, expired, true, now) {
		t.Fatal("scoped replay cache accepted duplicate AUTH")
	}
	unscopedDigest := sha256.Sum256([]byte("unscoped"))
	if consumeRelayTicketScopedAt(base64.RawURLEncoding.EncodeToString(unscopedDigest[:]), expired, false, now) {
		t.Fatal("unscoped ticket received the scoped expiry allowance")
	}
}

func TestRelayTicketReplayIsRejected(t *testing.T) {
	secret := relayTestSecret(t)
	digest := sha256.Sum256(secret)
	ref := base64.RawURLEncoding.EncodeToString(digest[:])
	expires := time.Now().Add(time.Minute).UnixMilli()
	if !consumeRelayTicketScopedAt(ref, expires, false, time.Now()) {
		t.Fatal("first ticket reservation failed")
	}
	if consumeRelayTicketScopedAt(ref, expires, false, time.Now()) {
		t.Fatal("accepted repeated trusted relay OPEN")
	}
}

// The peer supplies Studio's RST reason on a real outer Mux, then checks
// the replacement pin and secret with a real inner Noise handshake.
func TestOpenRelayRelocation(t *testing.T) {
	for _, tc := range []struct {
		name      string
		operation string
		code      mux.Code
		reason    string
		opens     int
		success   bool
		ackFirst  bool
	}{
		{"exec relocates", "EXEC", mux.RefusedStream, "TARGET_RELOCATED", 2, true, false},
		{"copy refuses twice", "FILE", mux.RefusedStream, "TARGET_RELOCATED", 2, false, false},
		{"different refusal", "EXEC", mux.RefusedStream, "relay target unavailable", 1, false, false},
		{"different code", "FILE", mux.Unauthorized, "TARGET_RELOCATED", 1, false, false},
		{"same refusal after ACK", "EXEC", mux.RefusedStream, "TARGET_RELOCATED", 1, false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			left, right := net.Pipe()
			client, err := mux.Dial(ctx, left, mux.Config{})
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			studio, err := mux.Accept(ctx, reasonCarrier{right, tc.reason}, mux.Config{})
			if err != nil {
				t.Fatal(err)
			}
			defer studio.Close()
			sourceKey, err := processNoiseKey()
			if err != nil {
				t.Fatal(err)
			}
			oldKey, newKey := relayTestKey(t), relayTestKey(t)
			oldSecret, newSecret := relayTestSecret(t), relayTestSecret(t)
			oldRequest := relayTestRequest(sourceKey.Public, oldKey.Public, oldSecret)
			newRequest := relayTestRequest(sourceKey.Public, newKey.Public, newSecret)
			newRequest.Target.Generation = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
			toTicket := func(request relayRequest, secret []byte) RelayTicket {
				return RelayTicket{Ticket: base64.RawURLEncoding.EncodeToString(secret), TicketRef: request.TicketRef,
					TargetEnvironmentID: request.Target.EnvironmentID, TargetInstanceID: request.Target.InstanceID,
					TargetGeneration: request.Target.Generation, TargetPublicKey: request.Target.PublicKey}
			}
			seen := make(chan string, tc.opens+1)
			go func() {
				for i := 0; i <= tc.opens; i++ {
					stream, err := studio.AcceptStream(ctx)
					if err != nil {
						return
					}
					var open relayOpen
					if json.Unmarshal(stream.Params(), &open) != nil {
						_ = stream.Reset(mux.ProtocolError)
						return
					}
					seen <- open.TicketRef
					if i == 1 && tc.success {
						if err := stream.Accept(nil); err != nil {
							return
						}
						inner, err := mux.Accept(ctx, stream, mux.Config{Noise: &mux.NoiseConfig{StaticKey: newKey},
							Authenticate: func(_ context.Context, peer, secret []byte) ([]byte, error) {
								if !digestMatches(newRequest.TicketRef, secret) || base64.RawURLEncoding.EncodeToString(peer) != newRequest.SourceKey {
									return nil, errors.New("unexpected relay authentication")
								}
								return nil, nil
							}})
						if err == nil {
							<-inner.Done()
						}
						return
					}
					if tc.ackFirst {
						if err := stream.Accept(nil); err != nil {
							return
						}
						// Wait for the inner Noise handshake, proving the source observed ACK.
						if _, err := io.ReadFull(stream, make([]byte, 1)); err != nil {
							return
						}
					}
					_ = stream.Reset(tc.code)
				}
			}()
			resigns := 0
			connection := &ControlConnection{session: client}
			inner, err := connection.OpenRelay(ctx, toTicket(oldRequest, oldSecret), tc.operation, func(_ context.Context, ref string) (RelayTicket, error) {
				resigns++
				if ref != oldRequest.TicketRef {
					t.Fatalf("unexpected relocation reference %q", ref)
				}
				return toTicket(newRequest, newSecret), nil
			})
			if inner != nil {
				defer inner.Close()
			}
			if (err == nil) != tc.success || ctx.Err() != nil || resigns != tc.opens-1 || len(seen) != tc.opens {
				t.Fatalf("relay open = %v; OPEN count %d, re-sign count %d", err, len(seen), resigns)
			}
			if <-seen != oldRequest.TicketRef || tc.opens == 2 && <-seen != newRequest.TicketRef {
				t.Fatal("relay reused the old ticket on the replacement carrier")
			}
		})
	}
}

// Adds a reason to real plaintext RST frames without changing stream state.
type reasonCarrier struct {
	net.Conn
	reason string
}

func (c reasonCarrier) Write(record []byte) (int, error) {
	frame, err := mux.DecodeFrame(record[2:])
	if err != nil || frame.Type != mux.Rst {
		return c.Conn.Write(record)
	}
	frame.Payload = append(frame.Payload, c.reason...)
	encoded, err := mux.EncodeFrame(frame)
	if err != nil {
		return 0, err
	}
	_, err = c.Conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(encoded))), encoded...))
	return len(record), err
}

func echoRelayFile(_ context.Context, stream *mux.Stream, _ relayRequest) {
	if stream.Priority() != 2 || len(stream.Params()) != 0 || stream.Accept(nil) != nil {
		_ = stream.Reset(mux.RefusedStream)
		return
	}
	if _, err := io.Copy(stream, stream); err != nil {
		_ = stream.Reset(mux.InternalError)
		return
	}
	_ = stream.CloseWrite()
}

func relayTestKey(t *testing.T) noise.DHKey {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func relayTestSecret(t *testing.T) []byte {
	t.Helper()
	secret := make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		t.Fatal(err)
	}
	return secret
}

func relayTestRequest(source, target []byte, secret []byte) relayRequest {
	digest := sha256.Sum256(secret)
	return relayRequest{
		TicketRef: base64.RawURLEncoding.EncodeToString(digest[:]),
		SourceKey: base64.RawURLEncoding.EncodeToString(source),
		Target: relayTarget{
			EnvironmentID: "123e4567-e89b-42d3-a456-426614174000",
			InstanceID:    "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
			Generation:    "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
			PublicKey:     base64.RawURLEncoding.EncodeToString(target),
		},
		Operation: "FILE", ExpiresAt: time.Now().Add(time.Minute).UnixMilli(),
	}
}

func relayTestOuter(t *testing.T, ctx context.Context, left, right net.Conn) (*mux.Session, *mux.Session) {
	t.Helper()
	outer, err := mux.Dial(ctx, left, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	studio, err := mux.Accept(ctx, right, mux.Config{})
	if err != nil {
		_ = outer.Close()
		t.Fatal(err)
	}
	return outer, studio
}

func acceptRelayForTest(ctx context.Context, studio *mux.Session, key noise.DHKey, request relayRequest) {
	stream, err := studio.AcceptStream(ctx)
	if err == nil {
		serveRelay(ctx, stream, key, request.Target.EnvironmentID, request.Target.InstanceID, request.Target.Generation, echoRelayFile, nil)
	}
}
