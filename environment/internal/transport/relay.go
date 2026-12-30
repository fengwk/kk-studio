package transport

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const relayPriority = 1

type peerRoute string

const (
	peerRelay peerRoute = "Relay"
	peerP2P   peerRoute = "P2P"
)

type peerConnection struct {
	session  *mux.Session
	route    peerRoute
	outbound bool
}

func (c *ControlConnection) dialRelay(ctx context.Context, target PeerTarget, key []byte) (*mux.Session, error) {
	ctx, cancel := context.WithTimeout(ctx, controlStreamTimeout)
	defer cancel()
	params, err := proto.Marshal(&protocol.RelayOpen{EnvironmentId: target.EnvironmentID, DaemonInstanceId: target.DaemonInstanceID})
	if err != nil {
		return nil, err
	}
	outer, err := c.session.OpenStream(ctx, "relay", params, relayPriority)
	if err != nil {
		return nil, err
	}
	ack, err := outer.WaitOpen(ctx)
	if err != nil || len(ack) != 0 {
		_ = outer.Reset(mux.Cancel)
		if err == nil {
			err = errors.New("nonempty relay OPEN_ACK")
		}
		return nil, err
	}
	return mux.Dial(ctx, outer, mux.Config{Noise: &mux.NoiseConfig{StaticKey: c.localKey, PeerStatic: key}})
}

func (c *ControlConnection) serveRelay(stream *mux.Stream) {
	if err := stream.Accept(nil); err != nil {
		return
	}
	c.acceptPeer(c.ctx, stream, peerRelay, nil)
}

func (c *ControlConnection) acceptPeer(ctx context.Context, carrier io.ReadWriteCloser, route peerRoute, expected []byte) {
	ctx, cancel := context.WithTimeout(ctx, controlStreamTimeout)
	defer cancel()
	cfg := mux.Config{Noise: &mux.NoiseConfig{StaticKey: c.localKey}, Authenticate: func(_ context.Context, key, payload []byte) ([]byte, error) {
		if len(payload) != 0 || expected != nil && !bytes.Equal(expected, key) || !c.hasConnectionGrant(key) {
			return nil, errors.New("peer authentication rejected")
		}
		return nil, nil
	}}
	if direct, ok := carrier.(carrierNetConn); ok {
		cfg.MaxRecordSize = direct.maxMessageSize
	}
	session, err := mux.Accept(ctx, carrier, cfg)
	if err == nil {
		c.registerPeer(session, session.PeerStatic(), route, false)
	}
}

func (c *ControlConnection) currentPeer(key []byte) (*mux.Session, peerRoute) {
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	conn := c.currentPeers[string(key)]
	if conn.session == nil || sessionDraining(conn.session) {
		return nil, ""
	}
	return conn.session, conn.route
}

func (c *ControlConnection) registerPeer(session *mux.Session, key []byte, route peerRoute, outbound bool) {
	c.peerDialState.mu.Lock()
	defer c.peerDialState.mu.Unlock()
	c.registerPeerLocked(session, key, route, outbound)
}

// Hold peerDialState.mu before grantMu so inbound and outbound selections
// observe the same lease policy as acquisitions.
func (c *ControlConnection) registerPeerLocked(session *mux.Session, key []byte, route peerRoute, outbound bool) {
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	c.expireGrantsLocked(c.grantTime())
	id := string(key)
	if c.peersClosed || (!outbound && c.grants[grantID{subject: id}] == nil) {
		_ = session.Close()
		return
	}
	if c.currentPeers == nil {
		c.currentPeers = make(map[string]peerConnection)
	}
	if c.allPeers == nil {
		c.allPeers = make(map[*mux.Session]string)
	}
	current := c.currentPeers[id]
	if current.session == session {
		return
	}
	c.allPeers[session] = id
	go c.servePeer(session, id)
	if entry := c.peerDialState.peers[id]; route == peerP2P && entry != nil && entry.relayOnly > 0 {
		_ = session.Retire()
		return
	}
	if current.session != nil && !sessionDraining(current.session) {
		if !outbound && route == peerRelay && (current.route == peerP2P || !current.outbound) {
			// The peer may need a relay before its direct route's GOAWAY arrives.
			// Serve its streams without changing our selected outbound route.
			return
		}
		preferOutbound := bytes.Compare(c.localKey.Public, key) < 0
		if current.route == peerP2P && route == peerRelay || current.route == route && (current.outbound == preferOutbound || outbound != preferOutbound) {
			_ = session.Retire()
			return
		}
		_ = current.session.Retire()
	}
	c.currentPeers[id] = peerConnection{session: session, route: route, outbound: outbound}
	if entry := c.peerDialState.peers[id]; !outbound && entry != nil {
		signalPeerEntry(entry)
	}
}

func (c *ControlConnection) releasePeer(key []byte) {
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	id := string(key)
	if peer := c.currentPeers[id]; peer.session != nil {
		delete(c.currentPeers, id)
		_ = peer.session.Retire()
	}
}

func (c *ControlConnection) servePeer(session *mux.Session, subject string) {
	defer func() {
		<-session.Done()
		c.grantMu.Lock()
		defer c.grantMu.Unlock()
		delete(c.allPeers, session)
		if c.currentPeers[subject].session == session {
			delete(c.currentPeers, subject)
		}
	}()
	for {
		stream, err := session.AcceptStream(c.ctx)
		if err != nil {
			return
		}
		c.admitPeerStream(subject, stream)
	}
}

func resetPeerStream(stream *mux.Stream, code mux.Code, reference string) {
	kind := stream.Type()
	switch kind {
	case "relay", "file", "exec", "ide-data":
	default:
		kind = "other"
	}
	attrs := []any{"direction", "send", "code", code, "streamId", stream.ID(), "streamType", kind}
	if uuid.Canonical(reference) {
		attrs = append(attrs, "reference", reference)
	}
	slog.Info("E2E Mux stream admission rejected", attrs...)
	_ = stream.Reset(code)
}

func (c *ControlConnection) admitPeerStream(subject string, stream *mux.Stream) {
	kind := stream.Type()
	if kind == "relay" {
		resetPeerStream(stream, mux.RefusedStream, "")
		return
	}
	var open protocol.EndToEndOpen
	if proto.Unmarshal(stream.Params(), &open) != nil {
		resetPeerStream(stream, mux.Unauthorized, "")
		return
	}
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	c.expireGrantsLocked(c.grantTime())
	entry := c.grants[grantID{subject, kind, open.Reference}]
	if entry == nil || entry.grant.GetBindingEpoch() != open.BindingEpoch || c.grants[grantID{subject: subject}] == nil {
		resetPeerStream(stream, mux.Unauthorized, open.Reference)
		return
	}
	if c.host == nil {
		resetPeerStream(stream, mux.RefusedStream, open.Reference)
		return
	}
	handler, enabled := c.host.PeerStream(kind)
	if !enabled {
		resetPeerStream(stream, mux.RefusedStream, open.Reference)
		return
	}
	scope := entry.grant.GetParams()
	if record := handler.Admit; record != nil && !record(open.Reference, scope) {
		resetPeerStream(stream, mux.RefusedStream, open.Reference)
		return
	}
	entry.streams[stream] = struct{}{}
	go func() {
		defer func() { c.grantMu.Lock(); delete(entry.streams, stream); c.grantMu.Unlock() }()
		handler.Serve(stream.Context(), stream, open.Reference, uint64(open.BindingEpoch), open.Params, scope)
	}()
}
