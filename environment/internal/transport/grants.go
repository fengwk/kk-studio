package transport

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const grantLifetime = 10 * time.Minute

type grantID struct{ subject, kind, reference string }

func identifyGrant(key *protocol.GrantKey) grantID {
	return grantID{string(key.GetSubjectKey()), key.GetStreamType(), key.GetReference()}
}

type grantEntry struct {
	grant   *protocol.Grant
	expiry  time.Time
	streams map[*mux.Stream]struct{}
}

type grantState struct {
	grantMu       sync.Mutex
	grantNow      func() time.Time
	grantSequence uint64
	grants        map[grantID]*grantEntry
	currentPeers  map[string]peerConnection
	allPeers      map[*mux.Session]string
	peersClosed   bool
}

func (c *ControlConnection) grantTime() time.Time {
	if c.grantNow != nil {
		return c.grantNow()
	}
	return time.Now()
}

func (c *ControlConnection) applyGrantUpdate(update *protocol.GrantUpdate) error {
	c.grantMu.Lock()
	if c.peersClosed || update.GetSequence() <= c.grantSequence {
		c.grantMu.Unlock()
		return errors.New("grant update sequence is not increasing on an active control connection")
	}
	c.grantSequence = update.Sequence
	now := c.grantTime()
	c.expireGrantsLocked(now)
	if c.grants == nil {
		c.grants = make(map[grantID]*grantEntry)
	}
	for _, key := range update.Revoked {
		c.revokeGrantLocked(identifyGrant(key))
	}
	for _, grant := range update.Grants {
		id := identifyGrant(grant.Key)
		entry := c.grants[id]
		if entry != nil && entry.grant.GetBindingEpoch() != grant.GetBindingEpoch() {
			c.revokeGrantLocked(id)
			entry = nil
		}
		if entry == nil {
			entry = &grantEntry{streams: make(map[*mux.Stream]struct{})}
			c.grants[id] = entry
		}
		entry.grant = proto.CloneOf(grant)
		entry.expiry = now.Add(grantLifetime)
	}
	c.grantMu.Unlock()
	for _, grant := range update.Grants {
		if grant.GetKey().GetStreamType() == "ide-data" {
			c.applyIDELeaseGrant(grant.Key.Reference, uint64(grant.BindingEpoch))
		}
	}
	return nil
}

func (c *ControlConnection) receiveGrants(ctx context.Context, update *protocol.GrantUpdate) error {
	if err := c.applyGrantUpdate(update); err != nil {
		return err
	}
	return c.SendManagement(ctx, &protocol.Envelope{
		EnvironmentId: &c.environmentID, MessageType: protocol.MessageType_GRANT_ACK,
		Payload: &protocol.Envelope_GrantAck{GrantAck: &protocol.GrantAck{Sequence: update.Sequence}},
	})
}

func (c *ControlConnection) hasConnectionGrant(key []byte) bool {
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	c.expireGrantsLocked(c.grantTime())
	return c.grants[grantID{subject: string(key)}] != nil
}

// lockedGrants is a grant snapshot guarded by grantMu during receipt reconciliation.
type lockedGrants map[grantID]*grantEntry

func (grants lockedGrants) hasStreamGrant(kind, reference string) bool {
	for id := range grants {
		if id.kind == kind && id.reference == reference {
			return true
		}
	}
	return false
}

func (c *ControlConnection) expireGrants() {
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	c.expireGrantsLocked(c.grantTime())
}

func (c *ControlConnection) expireGrantsLocked(now time.Time) {
	for id, entry := range c.grants {
		if !now.Before(entry.expiry) {
			c.revokeGrantLocked(id)
		}
	}
}

func (c *ControlConnection) revokeGrantLocked(id grantID) {
	count := 0
	revoked := false
	if entry := c.grants[id]; entry != nil {
		revoked = true
		delete(c.grants, id)
		count = len(entry.streams)
		for stream := range entry.streams {
			slog.Debug("Grant revocation reset", "direction", "send", "code", mux.Unauthorized, "streamId", stream.ID(), "streamType", stream.Type(), "reference", id.reference)
			_ = stream.Reset(mux.Unauthorized)
		}
	}
	if id.kind == "" {
		if c.currentPeers[id.subject].session != nil {
			revoked = true
		}
		delete(c.currentPeers, id.subject)
		for session, subject := range c.allPeers {
			if subject == id.subject {
				revoked = true
				count++
				_ = session.Close()
			}
		}
	}
	if revoked {
		grantType := id.kind
		if grantType == "" {
			grantType = "connection"
		}
		attrs := []any{"grantType", grantType, "count", count}
		if id.reference != "" {
			attrs = append(attrs, "reference", id.reference)
		}
		slog.Info("Grant revoked", attrs...)
	}
}

func (c *ControlConnection) watchGrantExpiry() {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-c.ctx.Done():
			return
		case <-ticker.C:
			c.expireGrants()
		}
	}
}

func (c *ControlConnection) closePeers() {
	c.grantMu.Lock()
	defer c.grantMu.Unlock()
	c.peersClosed = true
	clear(c.grants)
	clear(c.currentPeers)
	for session := range c.allPeers {
		_ = session.Close()
	}
}
