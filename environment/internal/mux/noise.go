package mux

import (
	"bytes"
	"io"

	"github.com/flynn/noise"
)

const noisePrologue = "kk-studio-mux/1"

var muxNoiseSuite = noise.NewCipherSuite(noise.DH25519, noise.CipherChaChaPoly, noise.HashSHA256)

// NoiseConfig contains the local static key and the authenticated peer static key.
type NoiseConfig struct {
	StaticKey  noise.DHKey
	PeerStatic []byte
}

// noiseHandshake performs the two-message Noise IK handshake on a record stream.
// It deliberately does not set deadlines or authenticate application payloads; those
// responsibilities belong to the connection owner.
func noiseHandshake(conn io.ReadWriteCloser, initiator bool, config NoiseConfig) (send, recv *noise.CipherState, peerStatic []byte, err error) {
	suite := &noiseHandshakeSuite{CipherSuite: muxNoiseSuite}
	return suite.handshake(conn, initiator, config)
}

func (suite *noiseHandshakeSuite) handshake(conn io.ReadWriteCloser, initiator bool, config NoiseConfig) (send, recv *noise.CipherState, peerStatic []byte, err error) {
	defer suite.clear()
	if conn == nil {
		return nil, nil, nil, noiseProtocolError("nil Noise connection")
	}
	if len(config.StaticKey.Private) != noise.DH25519.DHLen() || len(config.StaticKey.Public) != noise.DH25519.DHLen() || (initiator && len(config.PeerStatic) != noise.DH25519.DHLen()) || (!initiator && len(config.PeerStatic) != 0 && len(config.PeerStatic) != noise.DH25519.DHLen()) {
		return nil, nil, nil, noiseProtocolError("invalid Noise static key")
	}
	derivedKey, err := suite.GenerateKeypair(bytes.NewReader(config.StaticKey.Private))
	if err != nil || !bytes.Equal(derivedKey.Public, config.StaticKey.Public) {
		return nil, nil, nil, noiseProtocolError("Noise static public key does not match private key")
	}

	// Noise retains the static key slices in its HandshakeState. Copy only the
	// private key so the handshake can clear it without changing caller state.
	staticKey := noise.DHKey{
		Private: append([]byte(nil), config.StaticKey.Private...),
		Public:  config.StaticKey.Public,
	}
	suite.secrets = append(suite.secrets, staticKey.Private)
	peerStaticKey := config.PeerStatic
	if !initiator {
		peerStaticKey = nil
	}
	hs, err := noise.NewHandshakeState(noise.Config{
		CipherSuite:   suite,
		Pattern:       noise.HandshakeIK,
		Initiator:     initiator,
		Prologue:      []byte(noisePrologue),
		StaticKeypair: staticKey,
		PeerStatic:    peerStaticKey,
	})
	if err != nil {
		return nil, nil, nil, noiseProtocolError("invalid Noise handshake configuration")
	}

	if initiator {
		msg, _, _, writeErr := hs.WriteMessage(nil, nil)
		if writeErr != nil {
			return nil, nil, nil, noiseProtocolError("failed to create Noise handshake message")
		}
		if err = writeRecord(conn, msg); err != nil {
			return nil, nil, nil, err
		}
		msg, err = readRecord(conn)
		if err != nil {
			return nil, nil, nil, err
		}
		if len(msg) != 48 {
			return nil, nil, nil, noiseProtocolError("invalid responder handshake length")
		}
		payload, sendState, recvState, readErr := hs.ReadMessage(nil, msg)
		if readErr != nil || len(payload) != 0 {
			return nil, nil, nil, noiseProtocolError("invalid Noise handshake message")
		}
		return sendState, recvState, append([]byte(nil), hs.PeerStatic()...), nil
	}

	msg, err := readRecord(conn)
	if err != nil {
		return nil, nil, nil, err
	}
	if len(msg) != 96 {
		return nil, nil, nil, noiseProtocolError("invalid initiator handshake length")
	}
	payload, _, _, readErr := hs.ReadMessage(nil, msg)
	if readErr != nil {
		return nil, nil, nil, noiseProtocolError("invalid Noise handshake message: " + readErr.Error())
	}
	if len(payload) != 0 {
		return nil, nil, nil, noiseProtocolError("non-empty Noise handshake payload")
	}
	peerStatic = hs.PeerStatic()
	if len(config.PeerStatic) != 0 && !bytes.Equal(config.PeerStatic, peerStatic) {
		return nil, nil, nil, noiseProtocolError("unexpected peer static key")
	}
	msg, recvState, sendState, writeErr := hs.WriteMessage(nil, nil)
	if writeErr != nil {
		return nil, nil, nil, noiseProtocolError("failed to create Noise handshake message")
	}
	if err = writeRecord(conn, msg); err != nil {
		return nil, nil, nil, err
	}
	return sendState, recvState, append([]byte(nil), hs.PeerStatic()...), nil
}

// The suite owns the private-key and DH output buffers exposed by flynn/noise.
// The library's internal chaining and cipher keys are not exposed by this API.
type noiseHandshakeSuite struct {
	noise.CipherSuite
	secrets [][]byte
}

func (s *noiseHandshakeSuite) clear() {
	for _, secret := range s.secrets {
		clear(secret)
	}
	s.secrets = nil
}

func (s *noiseHandshakeSuite) GenerateKeypair(random io.Reader) (noise.DHKey, error) {
	key, err := s.CipherSuite.GenerateKeypair(random)
	s.secrets = append(s.secrets, key.Private)
	return key, err
}

func (s *noiseHandshakeSuite) DH(privateKey, publicKey []byte) ([]byte, error) {
	secret, err := s.CipherSuite.DH(privateKey, publicKey)
	s.secrets = append(s.secrets, secret)
	return secret, err
}

func writeRecord(conn io.Writer, msg []byte) error {
	record, err := packRecord(msg)
	if err != nil {
		return err
	}
	for len(record) > 0 {
		n, writeErr := conn.Write(record)
		if writeErr != nil {
			return writeErr
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		record = record[n:]
	}
	return nil
}

func noiseProtocolError(reason string) error {
	return &Error{Code: ProtocolError, Reason: "Noise: " + reason}
}
