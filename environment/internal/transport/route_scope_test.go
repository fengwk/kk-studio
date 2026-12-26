package transport

import (
	"context"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestRelayOnlyLeaseDrainsDirectAndPinsMixedOperations(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		c, key := pair.initiator, pair.target.localKey.Public
		direct, other := grantTestMuxPair(t, t.Context(), c.localKey, pair.target.localKey)
		pair.target.registerPeer(other, c.localKey.Public, peerP2P, false)
		c.registerPeer(direct, key, peerP2P, true)
		running := pair.open(t, direct)
		ctx, cancel := context.WithTimeout(t.Context(), time.Minute)
		defer cancel()
		relay, release, err := c.PeerSession(ctx, pair.peer)
		if err != nil {
			t.Fatal(err)
		}
		defer release()
		if relay == direct || !sessionDraining(direct) {
			t.Fatal("relay-only lease reused direct or failed to drain it")
		}
		requireEnd(t, pair.open(t, relay))
		allowed := pair.peer
		allowed.P2P = &PeerNetwork{DaemonUDPPort: 12345}
		second := make(chan func(), 1)
		go func() {
			session, finish, err := c.PeerSession(ctx, pair.peer)
			if err != nil || session != relay {
				t.Errorf("parallel restricted lease = %p, %v; want shared relay", session, err)
			}
			second <- finish
		}()
		mixed, done, err := c.PeerSession(ctx, allowed)
		if err != nil {
			t.Fatal(err)
		}
		defer done()
		connectionGrantUpdate(t, c, 1, []*protocol.Grant{{Key: &protocol.GrantKey{SubjectKey: key}}}, nil)
		incoming, remote := grantTestMuxPair(t, ctx, pair.target.localKey, c.localKey)
		defer incoming.Close()
		c.registerPeer(remote, key, peerP2P, false)
		synctest.Wait()
		if current, route := c.currentPeer(key); current != relay || mixed != relay || route != peerRelay || !sessionDraining(remote) {
			t.Fatal("inbound direct displaced shared relay")
		}
		requireEcho(t, running, "still running")
		requireEnd(t, running)
		finish := <-second
		if finish == nil {
			t.Fatal("missing second lease")
		}
		defer finish()
		release()
		release()
		synctest.Wait()
		entry := c.peerDialState.peers[string(key)]
		if !entry.p2pRetryAt.IsZero() || entry.cancelUpgrade != nil {
			t.Fatal("attempted upgrade with a restricted lease")
		}
		finish()
		synctest.Wait()
		if entry.p2pRetryAt.IsZero() {
			t.Fatal("remaining permitted operation did not attempt upgrade")
		}
	})
}

// Relay admission may beat the previous direct route's GOAWAY to the target.
func TestRelayOnlyIncomingRelayBeforeDirectRetirement(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		local, remote := pair.initiator.localKey, pair.target.localKey
		direct, first := grantTestMuxPair(t, t.Context(), local, remote)
		defer direct.Close()
		pair.target.registerPeer(first, local.Public, peerP2P, false)
		running := pair.open(t, direct)

		relay, second := grantTestMuxPair(t, t.Context(), local, remote)
		defer relay.Close()
		pair.target.registerPeer(second, local.Public, peerRelay, false)
		synctest.Wait()
		if current, _ := pair.target.currentPeer(local.Public); current != first {
			t.Fatal("incoming relay replaced the direct route before retirement")
		}
		requireEnd(t, pair.open(t, relay))
		if err := direct.Retire(); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()
		requireEnd(t, pair.open(t, relay))
		requireEcho(t, running, "still running")
		requireEnd(t, running)
	})
}

func TestRelayOnlyInvalidatesLateUpgrade(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		c, key := pair.initiator, pair.target.localKey.Public
		allowed := pair.peer
		allowed.P2P = &PeerNetwork{}
		relay, done, err := c.PeerSession(t.Context(), allowed)
		if err != nil {
			t.Fatal(err)
		}
		defer done()
		synctest.Wait()
		// Hold a completed handshake just before publication, during retry backoff.
		entry := c.peerDialState.peers[string(key)]
		upgrade, cancel := context.WithCancel(t.Context())
		defer cancel()
		entry.cancelUpgrade = cancel
		late, remote := grantTestMuxPair(t, t.Context(), c.localKey, pair.target.localKey)
		defer remote.Close()
		_, release, err := c.PeerSession(t.Context(), pair.peer)
		if err != nil {
			t.Fatal(err)
		}
		release()
		c.finishPeerUpgrade(upgrade, entry, late, nil)
		if current, route := c.currentPeer(key); current != relay || route != peerRelay || !sessionDraining(late) {
			t.Fatal("late upgrade replaced the relay after restriction ended")
		}
	})
}

func TestRelayOnlyCopyCannotReselectDirect(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		local, remote := grantTestKey(t), grantTestKey(t)
		c := &ControlConnection{ctx: ctx, localKey: local}
		relay, target := grantTestMuxPair(t, ctx, local, remote)
		defer target.Close()
		defer relay.Close()
		opener := c.CopyStreamOpener(relay, PeerTarget{})
		direct, peer := grantTestMuxPair(t, ctx, local, remote)
		defer peer.Close()
		defer direct.Close()
		c.registerPeer(direct, remote.Public, peerP2P, true)
		if err := relay.Retire(); err != nil {
			t.Fatal(err)
		}
		if stream, err := opener.OpenStream(ctx, "file", nil, 2); stream != nil || err == nil {
			t.Fatal("copy bypassed retired relay via direct OPEN")
		}
	})
}

func TestRelayOnlyThenAllowedRefreshesNetwork(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pair := newRetirePair(t)
		c := pair.initiator
		_, release, err := c.PeerSession(t.Context(), pair.peer)
		if err != nil {
			t.Fatal(err)
		}
		release()
		for _, port := range []uint32{12345, 12346} {
			pair.peer.P2P = &PeerNetwork{DaemonUDPPort: port}
			_, done, err := c.PeerSession(t.Context(), pair.peer)
			if err != nil {
				t.Fatal(err)
			}
			synctest.Wait()
			entry := c.peerDialState.peers[string(pair.target.localKey.Public)]
			if entry.target.P2P == nil || entry.target.P2P.DaemonUDPPort != port || entry.p2pRetryAt.IsZero() {
				t.Fatal("upgrade did not use current network")
			}
			done()
		}
	})
}
