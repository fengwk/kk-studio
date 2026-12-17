package transport

import (
	"bytes"
	"encoding/base64"
	"net"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestPeerTargetKey(t *testing.T) {
	want := bytes.Repeat([]byte{0x5a}, 32)
	target := PeerTarget{PublicKey: base64.RawURLEncoding.EncodeToString(want)}
	got, err := target.key()
	if err != nil || !bytes.Equal(got, want) {
		t.Fatalf("key() = %x, %v; want %x", got, err, want)
	}
	for _, invalid := range []string{"", "%%%", base64.RawURLEncoding.EncodeToString(want[:31]),
		base64.URLEncoding.EncodeToString(want), base64.RawURLEncoding.EncodeToString(append(want, 0))} {
		target.PublicKey = invalid
		if _, err := target.key(); err == nil {
			t.Errorf("key() accepted invalid public key %q", invalid)
		}
	}
}

func TestReserveP2PPortSharesUDPConn(t *testing.T) {
	probe, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	port := probe.LocalAddr().(*net.UDPAddr).Port
	if err := probe.Close(); err != nil {
		t.Fatal(err)
	}

	connection := &ControlConnection{}
	defer connection.closeP2P()
	first, err := connection.reserveP2PPort(uint32(port))
	if err != nil {
		t.Fatal(err)
	}
	second, err := connection.reserveP2PPort(uint32(port))
	if err != nil {
		t.Fatal(err)
	}
	if first != second {
		t.Fatal("fixed P2P port created multiple UDP muxes")
	}
}

func TestHandleP2PSignalValidatesAndDispatchesAnswers(t *testing.T) {
	environmentID := "00000000-0000-4000-8000-000000000001"
	waiter := make(chan *protocol.P2PSignal, 1)
	c := &ControlConnection{environmentID: environmentID}
	c.p2pState.answers = map[string]chan *protocol.P2PSignal{"00000000-0000-4000-8000-000000000002": waiter}
	answer := &protocol.P2PSignal{
		SignalId:    "00000000-0000-4000-8000-000000000002",
		Description: &protocol.P2PSignal_Answer{Answer: "answer-sdp"},
	}
	c.handleP2PSignal(answer)
	select {
	case got := <-waiter:
		if got.GetAnswer() != "answer-sdp" {
			t.Fatalf("unexpected answer: %q", got.GetAnswer())
		}
	default:
		t.Fatal("valid answer was not delivered to its waiter")
	}
	if _, exists := c.p2pState.answers[answer.GetSignalId()]; exists {
		t.Fatal("consumed answer waiter remains registered")
	}

	invalidID := "00000000-0000-4000-8000-000000000003"
	c.p2pState.answers[invalidID] = make(chan *protocol.P2PSignal, 1)
	invalid := &protocol.P2PSignal{
		SignalId: invalidID, Description: &protocol.P2PSignal_Answer{Answer: ""},
	}
	c.handleP2PSignal(invalid)
	if _, exists := c.p2pState.answers[invalidID]; !exists {
		t.Fatal("invalid signal consumed a waiter")
	}
}
