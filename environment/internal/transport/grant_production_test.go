package transport

import (
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/flynn/noise"
	"google.golang.org/protobuf/proto"
)

const productionIDEViewID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

func TestProductionGrantUpdateAckPrecedesCapabilitiesAndAppliesIDELease(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	entries := []*protocol.CapabilityDescriptor{{Name: "ide", Version: 1, RuntimeBuild: proto.String("fixture.1")}}
	connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries)
	}})
	applied := make(chan struct {
		view  string
		epoch uint64
	}, 1)
	connection.SetIDELeaseHandler(func(view string, epoch uint64) {
		applied <- struct {
			view  string
			epoch uint64
		}{view, epoch}
	})
	management := make(chan error, 1)
	go func() {
		_, err := connection.ReceiveManagement(ctx)
		management <- err
	}()

	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	if ready := readTestEnvelope(t, control); ready.GetMessageType() != protocol.MessageType_READY {
		t.Fatalf("management got %v, want READY", ready.GetMessageType())
	}

	peerKey, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	update := &protocol.GrantUpdate{Sequence: 1, Grants: []*protocol.Grant{
		{Key: &protocol.GrantKey{SubjectKey: peerKey.Public}},
		{Key: &protocol.GrantKey{SubjectKey: peerKey.Public, StreamType: "ide-data", Reference: productionIDEViewID}, BindingEpoch: 42},
	}}
	writeTestEnvelope(t, control, &protocol.Envelope{
		EnvironmentId: proto.String(productionEnvironmentID), MessageType: protocol.MessageType_GRANT_UPDATE,
		Payload: &protocol.Envelope_GrantUpdate{GrantUpdate: update},
	})
	select {
	case got := <-applied:
		if got.view != productionIDEViewID || got.epoch != 42 {
			t.Fatalf("IDE lease callback = %+v", got)
		}
	case <-ctx.Done():
		t.Fatal("IDE grant was not applied before acknowledgement")
	}
	ack := readTestEnvelope(t, control)
	if ack.GetMessageType() != protocol.MessageType_GRANT_ACK || ack.GetEnvironmentId() != productionEnvironmentID || ack.GetGrantAck().GetSequence() != update.Sequence {
		t.Fatalf("grant acknowledgement = %v, want sequence %d", ack, update.Sequence)
	}
	connection.grantMu.Lock()
	granted := connection.grants[grantID{subject: string(peerKey.Public), kind: "ide-data", reference: productionIDEViewID}] != nil
	connection.grantMu.Unlock()
	if !granted {
		t.Fatal("grant acknowledgement preceded the IDE grant becoming active")
	}
	if connection.CapabilityEnabled("ide") {
		t.Fatal("IDE capability enabled before capability negotiation")
	}

	capabilities := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, capabilities, []string{"ide"}, false)
	select {
	case <-connection.Negotiated():
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if !connection.CapabilityEnabled("ide") {
		t.Fatal("IDE capability was not enabled after Applied")
	}
	select {
	case err := <-management:
		t.Fatalf("management receive stopped after grant update: %v", err)
	default:
	}
}

func TestProductionIDEDataOpenPassesBasePeerAdmission(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	upgrades := make(chan productionIDEUpgrade, 1)
	hijacked := make(chan net.Conn, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upgrades <- productionIDEUpgrade{
			method: r.Method, path: r.URL.Path, query: r.URL.Query(),
			connection: r.Header.Get("Connection"), upgrade: r.Header.Get("Upgrade"),
		}
		conn, rw, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		hijacked <- conn
		accept := sha1.Sum([]byte(r.Header.Get("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
		_, _ = fmt.Fprintf(rw, "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: %s\r\n\r\n", base64.StdEncoding.EncodeToString(accept[:]))
		_ = rw.Flush()
	}))
	defer upstream.Close()
	port := upstream.Listener.Addr().(*net.TCPAddr).Port
	resolver := viewResolverFunc(func(_ context.Context, request ViewRequest) (ViewUpstream, error) {
		return ViewUpstream{
			Host: "127.0.0.1", Port: port,
			Path:   "/__kk/ide/view/" + request.ViewID + "/42" + request.Path,
			Cookie: "code-server-session=fixture",
		}, nil
	})
	entries := []*protocol.CapabilityDescriptor{{Name: "ide", Version: 1, RuntimeBuild: proto.String("fixture.1")}}
	connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
		return registrationsForCapabilities(entries, capability.Registration{
			Name: "ide", Version: 1, RuntimeBuild: "fixture.1",
			PeerStreams: map[string]capability.PeerStream{
				"ide-data": {Serve: IDEDataPeerHandler(resolver)},
			},
		})
	}})
	callback := make(chan struct {
		view  string
		epoch uint64
	}, 1)
	connection.SetIDELeaseHandler(func(view string, epoch uint64) {
		callback <- struct {
			view  string
			epoch uint64
		}{view, epoch}
	})
	go func() { _, _ = connection.ReceiveManagement(ctx) }()
	if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
		t.Fatal(err)
	}
	if got := readTestEnvelope(t, control); got.GetMessageType() != protocol.MessageType_READY {
		t.Fatalf("control got %v, want READY", got.GetMessageType())
	}

	subject, err := noise.DH25519.GenerateKeypair(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	update := &protocol.GrantUpdate{Sequence: 1, Grants: []*protocol.Grant{
		{Key: &protocol.GrantKey{SubjectKey: subject.Public}},
		{Key: &protocol.GrantKey{SubjectKey: subject.Public, StreamType: "ide-data", Reference: productionIDEViewID}, BindingEpoch: 42},
	}}
	writeTestEnvelope(t, control, &protocol.Envelope{
		EnvironmentId: proto.String(productionEnvironmentID), MessageType: protocol.MessageType_GRANT_UPDATE,
		Payload: &protocol.Envelope_GrantUpdate{GrantUpdate: update},
	})
	select {
	case got := <-callback:
		if got.view != productionIDEViewID || got.epoch != 42 {
			t.Fatalf("IDE grant callback = %+v", got)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if got := readTestEnvelope(t, control); got.GetMessageType() != protocol.MessageType_GRANT_ACK || got.GetGrantAck().GetSequence() != update.Sequence {
		t.Fatalf("GRANT_UPDATE response = %v", got)
	}

	capabilities := openCatalog(t, ctx, studio, entries)
	selectCapabilities(t, capabilities, []string{"ide"}, false)
	select {
	case <-connection.Negotiated():
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if !connection.CapabilityEnabled("ide") {
		t.Fatal("IDE capability was not enabled after Applied")
	}

	outer, err := studio.OpenStream(ctx, "relay", nil, relayPriority)
	if err != nil {
		t.Fatal(err)
	}
	if ack, err := outer.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("relay OPEN_ACK = %x, %v", ack, err)
	}
	peer, err := mux.Dial(ctx, outer, mux.Config{Noise: &mux.NoiseConfig{StaticKey: subject, PeerStatic: connection.localKey.Public}})
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	params, err := proto.Marshal(&protocol.EndToEndOpen{
		Reference: productionIDEViewID, BindingEpoch: 42, Params: ideDataParams(ideDataToken, false),
	})
	if err != nil {
		t.Fatal(err)
	}
	stream, err := peer.OpenStream(ctx, "ide-data", params, 1)
	if err != nil {
		t.Fatal(err)
	}
	if ack, err := stream.WaitOpen(ctx); err != nil || len(ack) != 0 {
		t.Fatalf("admitted IDE OPEN_ACK = %x, %v", ack, err)
	}

	select {
	case got := <-upgrades:
		if got.method != http.MethodGet || got.path != "/__kk/ide/view/"+productionIDEViewID+"/42/" ||
			got.query.Get("reconnectionToken") != ideDataToken || got.query.Get("reconnection") != "false" ||
			got.query.Get("skipWebSocketFrames") != "true" || got.upgrade != "websocket" || got.connection != "Upgrade" {
			t.Fatalf("IDE upstream upgrade = %+v", got)
		}
	case <-ctx.Done():
		t.Fatal("IDE OPEN did not reach the resolved local upstream")
	}
	select {
	case conn := <-hijacked:
		defer conn.Close()
	case <-ctx.Done():
		t.Fatal("local IDE upstream did not complete its upgrade")
	}
}

type productionIDEUpgrade struct {
	method     string
	path       string
	query      url.Values
	connection string
	upgrade    string
}
