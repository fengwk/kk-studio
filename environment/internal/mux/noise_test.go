package mux

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"io"
	"net"
	"os"
	"testing"
	"time"

	"github.com/flynn/noise"
)

type kkProfileFixture struct {
	ProtocolName              string   `json:"protocol_name"`
	Prologue                  string   `json:"prologue"`
	InitiatorStaticPrivate    string   `json:"initiator_static_private"`
	InitiatorStaticPublic     string   `json:"initiator_static_public"`
	InitiatorEphemeralPrivate string   `json:"initiator_ephemeral_private"`
	ResponderStaticPrivate    string   `json:"responder_static_private"`
	ResponderStaticPublic     string   `json:"responder_static_public"`
	ResponderEphemeralPrivate string   `json:"responder_ephemeral_private"`
	HandshakeHash             string   `json:"handshake_hash"`
	HandshakeMessages         []string `json:"handshake_messages"`
	Frames                    []struct {
		Type       string `json:"type"`
		Payload    string `json:"payload"`
		Plaintext  string `json:"plaintext"`
		Ciphertext string `json:"ciphertext"`
	} `json:"frames"`
}

type cacophonyFixture struct {
	Vectors []struct {
		ProtocolName     string `json:"protocol_name"`
		InitPrologue     string `json:"init_prologue"`
		InitStatic       string `json:"init_static"`
		InitEphemeral    string `json:"init_ephemeral"`
		InitRemoteStatic string `json:"init_remote_static"`
		RespPrologue     string `json:"resp_prologue"`
		RespStatic       string `json:"resp_static"`
		RespEphemeral    string `json:"resp_ephemeral"`
		HandshakeHash    string `json:"handshake_hash"`
		Messages         []struct {
			Payload    string `json:"payload"`
			Ciphertext string `json:"ciphertext"`
		} `json:"messages"`
	} `json:"vectors"`
}

func TestNoiseCacophonyGolden(t *testing.T) {
	data, err := os.ReadFile("../../../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture cacophonyFixture
	if err := json.Unmarshal(data, &fixture); err != nil {
		t.Fatal(err)
	}
	if len(fixture.Vectors) != 1 {
		t.Fatalf("fixture has %d vectors, want one", len(fixture.Vectors))
	}
	v := fixture.Vectors[0]
	if v.ProtocolName != "Noise_IK_25519_ChaChaPoly_SHA256" {
		t.Fatalf("unexpected protocol %q", v.ProtocolName)
	}
	initStatic := vectorKey(t, v.InitStatic)
	respStatic := vectorKey(t, v.RespStatic)
	checkHex(t, "responder static public key", respStatic.Public, v.InitRemoteStatic)
	initEphemeral := vectorKey(t, v.InitEphemeral)
	respEphemeral := vectorKey(t, v.RespEphemeral)
	initHS := newVectorHandshake(t, true, v.InitPrologue, initStatic, respStatic.Public, initEphemeral)
	msg1, _, _, err := initHS.WriteMessage(nil, vectorBytes(t, v.Messages[0].Payload))
	if err != nil {
		t.Fatal(err)
	}
	checkHex(t, "initiator handshake message", msg1, v.Messages[0].Ciphertext)

	respHS := newVectorHandshake(t, false, v.RespPrologue, respStatic, nil, respEphemeral)
	payload, _, _, err := respHS.ReadMessage(nil, msg1)
	if err != nil {
		t.Fatal(err)
	}
	checkHex(t, "initiator payload", payload, v.Messages[0].Payload)
	msg2, respRecv, respSend, err := respHS.WriteMessage(nil, vectorBytes(t, v.Messages[1].Payload))
	if err != nil {
		t.Fatal(err)
	}
	checkHex(t, "responder handshake message", msg2, v.Messages[1].Ciphertext)
	payload, initSend, initRecv, err := initHS.ReadMessage(nil, msg2)
	if err != nil {
		t.Fatal(err)
	}
	checkHex(t, "responder payload", payload, v.Messages[1].Payload)
	checkHex(t, "handshake hash", initHS.ChannelBinding(), v.HandshakeHash)
	checkHex(t, "responder handshake hash", respHS.ChannelBinding(), v.HandshakeHash)

	for i := 2; i < len(v.Messages); i++ {
		payload := vectorBytes(t, v.Messages[i].Payload)
		var ciphertext, plain []byte
		if i%2 == 0 {
			ciphertext, err = initSend.Encrypt(nil, nil, payload)
			if err == nil {
				plain, err = respRecv.Decrypt(nil, nil, ciphertext)
			}
		} else {
			ciphertext, err = respSend.Encrypt(nil, nil, payload)
			if err == nil {
				plain, err = initRecv.Decrypt(nil, nil, ciphertext)
			}
		}
		if err != nil {
			t.Fatal(err)
		}
		checkHex(t, "transport ciphertext", ciphertext, v.Messages[i].Ciphertext)
		checkHex(t, "transport plaintext", plain, v.Messages[i].Payload)
	}
}

func TestNoiseKKProfileGolden(t *testing.T) {
	actual := generateKKProfileFixture(t)
	data, err := os.ReadFile("../../../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-kk-profile.json")
	if err != nil {
		t.Fatal(err)
	}
	var expected kkProfileFixture
	if err := json.Unmarshal(data, &expected); err != nil {
		t.Fatal(err)
	}
	actualJSON, err := json.Marshal(actual)
	if err != nil {
		t.Fatal(err)
	}
	expectedJSON, err := json.Marshal(expected)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(actualJSON, expectedJSON) {
		t.Fatalf("Noise profile vector mismatch:\nactual:   %s\nexpected: %s", actualJSON, expectedJSON)
	}
}

func generateKKProfileFixture(t *testing.T) kkProfileFixture {
	t.Helper()
	initStatic := deterministicKey(t, 0x11)
	initEphemeral := deterministicKey(t, 0x22)
	respStatic := deterministicKey(t, 0x33)
	respEphemeral := deterministicKey(t, 0x44)
	initHS := newVectorHandshake(t, true, hex.EncodeToString([]byte(noisePrologue)), initStatic, respStatic.Public, initEphemeral)
	msg1, _, _, err := initHS.WriteMessage(nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	respHS := newVectorHandshake(t, false, hex.EncodeToString([]byte(noisePrologue)), respStatic, nil, respEphemeral)
	if payload, _, _, err := respHS.ReadMessage(nil, msg1); err != nil || len(payload) != 0 {
		t.Fatalf("read initiator handshake payload: %x, %v", payload, err)
	}
	msg2, respRecv, _, err := respHS.WriteMessage(nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	payload, initSend, _, err := initHS.ReadMessage(nil, msg2)
	if err != nil || len(payload) != 0 {
		t.Fatalf("read responder handshake payload: %x, %v", payload, err)
	}
	fixture := kkProfileFixture{
		ProtocolName:              "Noise_IK_25519_ChaChaPoly_SHA256",
		Prologue:                  hex.EncodeToString([]byte(noisePrologue)),
		InitiatorStaticPrivate:    hex.EncodeToString(initStatic.Private),
		InitiatorStaticPublic:     hex.EncodeToString(initStatic.Public),
		InitiatorEphemeralPrivate: hex.EncodeToString(initEphemeral.Private),
		ResponderStaticPrivate:    hex.EncodeToString(respStatic.Private),
		ResponderStaticPublic:     hex.EncodeToString(respStatic.Public),
		ResponderEphemeralPrivate: hex.EncodeToString(respEphemeral.Private),
		HandshakeHash:             hex.EncodeToString(initHS.ChannelBinding()),
		HandshakeMessages:         []string{hex.EncodeToString(msg1), hex.EncodeToString(msg2)},
	}
	frames := []struct {
		name  string
		frame Frame
	}{
		{"AUTH", Frame{Type: Auth, Payload: []byte(`{"token":"golden-ticket","client":"kk-studio"}`)}},
		{"DATA", Frame{Type: Data, StreamID: 1, Priority: 1, Payload: []byte("noise profile deterministic DATA")}},
	}
	for _, item := range frames {
		plaintext, err := EncodeFrame(item.frame)
		if err != nil {
			t.Fatal(err)
		}
		ciphertext, err := initSend.Encrypt(nil, nil, plaintext)
		if err != nil {
			t.Fatal(err)
		}
		decrypted, err := respRecv.Decrypt(nil, nil, ciphertext)
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(decrypted, plaintext) {
			t.Fatalf("decrypted frame = %x, want %x", decrypted, plaintext)
		}
		fixture.Frames = append(fixture.Frames, struct {
			Type       string `json:"type"`
			Payload    string `json:"payload"`
			Plaintext  string `json:"plaintext"`
			Ciphertext string `json:"ciphertext"`
		}{item.name, hex.EncodeToString(item.frame.Payload), hex.EncodeToString(plaintext), hex.EncodeToString(ciphertext)})
	}
	return fixture
}

func deterministicKey(t *testing.T, value byte) noise.DHKey {
	t.Helper()
	key, err := noise.DH25519.GenerateKeypair(bytes.NewReader(bytes.Repeat([]byte{value}, 32)))
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func TestNoiseHandshakeRejectsHandshakePayload(t *testing.T) {
	initStatic := deterministicKey(t, 0x51)
	respStatic := deterministicKey(t, 0x62)
	initEphemeral := deterministicKey(t, 0x73)
	initHS := newVectorHandshake(t, true, hex.EncodeToString([]byte(noisePrologue)), initStatic, respStatic.Public, initEphemeral)
	message, _, _, err := initHS.WriteMessage(nil, []byte("payload is forbidden"))
	if err != nil {
		t.Fatal(err)
	}
	record, err := packRecord(message)
	if err != nil {
		t.Fatal(err)
	}
	conn := &noiseTestConn{reader: bytes.NewReader(record)}
	_, _, _, err = noiseHandshake(conn, false, NoiseConfig{StaticKey: respStatic, PeerStatic: initStatic.Public})
	protocolErr, ok := err.(*Error)
	if !ok || protocolErr.Code != ProtocolError {
		t.Fatalf("error = %v, want PROTOCOL_ERROR", err)
	}
}

type noiseTestConn struct {
	reader *bytes.Reader
	writes bytes.Buffer
}

func (c *noiseTestConn) Read(p []byte) (int, error)  { return c.reader.Read(p) }
func (c *noiseTestConn) Write(p []byte) (int, error) { return c.writes.Write(p) }
func (c *noiseTestConn) Close() error                { return nil }

// Retain aliases to the real suite's outputs without changing cryptographic behavior.
type observedNoiseSuite struct {
	noise.CipherSuite
	outputs [][]byte
}

func (s *observedNoiseSuite) GenerateKeypair(random io.Reader) (noise.DHKey, error) {
	key, err := s.CipherSuite.GenerateKeypair(random)
	s.outputs = append(s.outputs, key.Private)
	return key, err
}

func (s *observedNoiseSuite) DH(privateKey, publicKey []byte) ([]byte, error) {
	secret, err := s.CipherSuite.DH(privateKey, publicKey)
	s.outputs = append(s.outputs, secret)
	return secret, err
}

func assertNoiseHandshakeSecretsCleared(t *testing.T, observed *observedNoiseSuite, want int) {
	t.Helper()
	if len(observed.outputs) != want {
		t.Fatalf("tracked %d Noise secret buffers, want %d", len(observed.outputs), want)
	}
	for i, secret := range observed.outputs {
		if len(secret) == 0 {
			t.Fatalf("tracked secret %d is empty", i)
		}
		if !bytes.Equal(secret, make([]byte, len(secret))) {
			t.Fatalf("tracked secret %d was not zeroed", i)
		}
	}
}

// Exercise the production suite hooks through a real IK exchange and verify every owned DH output is wiped.
func TestNoiseHandshakeRoundTrip(t *testing.T) {
	initKey, err := noise.DH25519.GenerateKeypair(bytes.NewReader(bytes.Repeat([]byte{0x31}, 32)))
	if err != nil {
		t.Fatal(err)
	}
	respKey, err := noise.DH25519.GenerateKeypair(bytes.NewReader(bytes.Repeat([]byte{0x72}, 32)))
	if err != nil {
		t.Fatal(err)
	}
	initPrivate := append([]byte(nil), initKey.Private...)
	respPrivate := append([]byte(nil), respKey.Private...)
	initObserved := &observedNoiseSuite{CipherSuite: muxNoiseSuite}
	respObserved := &observedNoiseSuite{CipherSuite: muxNoiseSuite}
	client, server := net.Pipe()
	_ = client.SetDeadline(time.Now().Add(3 * time.Second))
	_ = server.SetDeadline(time.Now().Add(3 * time.Second))
	defer client.Close()
	defer server.Close()
	results := make(chan struct {
		send, recv *noise.CipherState
		peer       []byte
		err        error
	}, 1)
	go func() {
		suite := &noiseHandshakeSuite{CipherSuite: respObserved}
		send, recv, peer, err := suite.handshake(server, false, NoiseConfig{StaticKey: respKey, PeerStatic: initKey.Public})
		results <- struct {
			send, recv *noise.CipherState
			peer       []byte
			err        error
		}{send, recv, peer, err}
	}()
	suite := &noiseHandshakeSuite{CipherSuite: initObserved}
	clientSend, clientRecv, peerStatic, err := suite.handshake(client, true, NoiseConfig{StaticKey: initKey, PeerStatic: respKey.Public})
	serverResult := <-results
	if err != nil {
		t.Fatalf("initiator handshake: %v; responder: %v", err, serverResult.err)
	}
	if serverResult.err != nil {
		t.Fatal(serverResult.err)
	}
	if !bytes.Equal(initKey.Private, initPrivate) || !bytes.Equal(respKey.Private, respPrivate) {
		t.Fatal("handshake changed caller-owned static private key")
	}
	assertNoiseHandshakeSecretsCleared(t, initObserved, 6)
	assertNoiseHandshakeSecretsCleared(t, respObserved, 6)
	if !bytes.Equal(peerStatic, respKey.Public) || !bytes.Equal(serverResult.peer, initKey.Public) {
		t.Fatal("handshake returned incorrect peer static key")
	}
	ciphertext, err := clientSend.Encrypt(nil, nil, []byte("AUTH payload"))
	if err != nil {
		t.Fatal(err)
	}
	plain, err := serverResult.recv.Decrypt(nil, nil, ciphertext)
	if err != nil || string(plain) != "AUTH payload" {
		t.Fatalf("server decrypt = %q, %v", plain, err)
	}
	ciphertext, err = serverResult.send.Encrypt(nil, nil, []byte("DATA payload"))
	if err != nil {
		t.Fatal(err)
	}
	plain, err = clientRecv.Decrypt(nil, nil, ciphertext)
	if err != nil || string(plain) != "DATA payload" {
		t.Fatalf("client decrypt = %q, %v", plain, err)
	}
}

func newVectorHandshake(t *testing.T, initiator bool, prologueHex string, static noise.DHKey, peerStatic []byte, ephemeral noise.DHKey) *noise.HandshakeState {
	t.Helper()
	hs, err := noise.NewHandshakeState(noise.Config{
		CipherSuite:   muxNoiseSuite,
		Pattern:       noise.HandshakeIK,
		Initiator:     initiator,
		Prologue:      vectorBytes(t, prologueHex),
		StaticKeypair: static,
		PeerStatic:    peerStatic,
		Random:        bytes.NewReader(ephemeral.Private),
	})
	if err != nil {
		t.Fatal(err)
	}
	return hs
}

func vectorKey(t *testing.T, privateHex string) noise.DHKey {
	t.Helper()
	priv := vectorBytes(t, privateHex)
	pub, err := noise.DH25519.GenerateKeypair(bytes.NewReader(priv))
	if err != nil {
		t.Fatal(err)
	}
	return noise.DHKey{Private: priv, Public: pub.Public}
}

func vectorBytes(t *testing.T, value string) []byte {
	t.Helper()
	data, err := hex.DecodeString(value)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func checkHex(t *testing.T, name string, got []byte, expectedHex string) {
	t.Helper()
	if !bytes.Equal(got, vectorBytes(t, expectedHex)) {
		t.Fatalf("%s mismatch: got %x, want %s", name, got, expectedHex)
	}
}
