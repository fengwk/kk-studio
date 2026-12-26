package transport

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"math"
	"slices"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

const (
	peerIdleTimeout       = 60 * time.Second
	peerReconnectMinDelay = 250 * time.Millisecond
	peerReconnectMaxDelay = 10 * time.Second
	peerP2PMinDelay       = 30 * time.Second
	peerP2PMaxDelay       = 5 * time.Minute
	peerCheckInterval     = 25 * time.Millisecond
)

type peerDialState struct {
	mu          sync.Mutex
	peers       map[string]*peerDialEntry
	idleTimeout time.Duration
	cleanupOnce sync.Once
}

type peerDialEntry struct {
	target PeerTarget
	key    []byte

	leases        int
	relayOnly     int
	session       *mux.Session
	route         peerRoute
	changed       chan struct{}
	cancel        context.CancelFunc
	idle          *time.Timer
	cancelUpgrade context.CancelFunc
	p2pRetryAt    time.Time
	p2pDelay      time.Duration
	err           error
}

// PeerSession acquires a reusable session to target. The returned release
// function must be called when the streams using the session are finished.
func (c *ControlConnection) PeerSession(ctx context.Context, target PeerTarget) (*mux.Session, func(), error) {
	key, err := target.key()
	if err != nil {
		return nil, nil, err
	}
	if !uuid.Canonical(target.EnvironmentID) || !uuid.Canonical(target.DaemonInstanceID) {
		return nil, nil, errors.New("invalid peer target")
	}
	if err := ctx.Err(); err != nil {
		return nil, nil, err
	}
	state := &c.peerDialState
	state.cleanupOnce.Do(func() {
		context.AfterFunc(c.ctx, func() { c.closePeerDials() })
	})
	peerID := string(key)
	state.mu.Lock()
	if err := c.ctx.Err(); err != nil {
		state.mu.Unlock()
		return nil, nil, context.Cause(c.ctx)
	}
	if state.peers == nil {
		state.peers = make(map[string]*peerDialEntry)
	}
	entry := state.peers[peerID]
	if entry == nil {
		entry = &peerDialEntry{target: target, key: append([]byte(nil), key...), changed: make(chan struct{}), p2pDelay: peerP2PMinDelay}
		state.peers[peerID] = entry
	} else if entry.target.EnvironmentID != target.EnvironmentID || entry.target.DaemonInstanceID != target.DaemonInstanceID {
		state.mu.Unlock()
		return nil, nil, errors.New("peer key identifies a different target")
	}
	entry.leases++
	relayOnly := target.P2P == nil
	release := sync.OnceFunc(func() { c.releasePeerLease(entry, relayOnly) })
	wake := entry.leases == 1
	if relayOnly {
		entry.relayOnly++
		if entry.relayOnly == 1 {
			if entry.cancelUpgrade != nil {
				entry.cancelUpgrade()
			}
			if _, route := c.currentPeer(key); route == peerP2P {
				c.releasePeer(key)
			}
			// A policy switch is not a connection failure.
			if entry.route == peerP2P {
				entry.session, entry.route = nil, ""
			}
			wake = true
		}
	} else if prev := entry.target.P2P; prev == nil || prev.DaemonUDPPort != target.P2P.DaemonUDPPort || !slices.Equal(prev.StunUrls, target.P2P.StunUrls) {
		entry.target.P2P = target.P2P
		if entry.cancelUpgrade != nil {
			entry.cancelUpgrade()
		}
		entry.p2pRetryAt = time.Time{}
		entry.p2pDelay = peerP2PMinDelay
		wake = true
	}
	if entry.idle != nil {
		entry.idle.Stop()
		entry.idle = nil
	}
	if wake {
		signalPeerEntry(entry)
	}
	state.mu.Unlock()

	for {
		if err := ctx.Err(); err != nil {
			release()
			return nil, nil, err
		}
		state.mu.Lock()
		if c.ctx.Err() != nil {
			state.mu.Unlock()
			release()
			return nil, nil, context.Cause(c.ctx)
		}
		// Only the registered route can accept new users; an old session may
		// still be draining.
		session, _ := c.currentPeer(key)
		if session == nil && entry.err != nil {
			err := entry.err
			state.mu.Unlock()
			release()
			return nil, nil, err
		}
		if entry.cancel == nil {
			workerCtx, cancel := context.WithCancel(c.ctx)
			entry.cancel = cancel
			entry.err = nil
			go c.runPeerDial(workerCtx, entry)
		}
		changed := entry.changed
		state.mu.Unlock()
		if session != nil {
			return session, release, nil
		}
		select {
		case <-ctx.Done():
		case <-c.ctx.Done():
		case <-changed:
		}
	}
}

// sessionDraining reports that session no longer opens streams. Either side may have
// retired it while its earlier streams are still running.
func sessionDraining(session *mux.Session) bool {
	select {
	case <-session.Draining():
		return true
	default:
		return false
	}
}

func (c *ControlConnection) releasePeerLease(entry *peerDialEntry, relayOnly bool) {
	key := entry.key
	state := &c.peerDialState
	state.mu.Lock()
	defer state.mu.Unlock()
	entry.leases--
	if relayOnly {
		entry.relayOnly--
		if entry.relayOnly == 0 && entry.leases > 0 {
			signalPeerEntry(entry)
		}
	}
	if entry.leases != 0 || state.peers[string(key)] != entry {
		return
	}
	// A short gap between users does not reset the cached connection's
	// handshake or backoff. A stricter policy still cancels a pending upgrade.
	signalPeerEntry(entry)
	if entry.idle != nil {
		entry.idle.Stop()
	}
	delay := state.idleTimeout
	if delay <= 0 {
		delay = peerIdleTimeout
	}
	var idle *time.Timer
	idle = time.AfterFunc(delay, func() {
		state.mu.Lock()
		defer state.mu.Unlock()
		if state.peers[string(key)] != entry || entry.leases != 0 || entry.idle != idle {
			return
		}
		if entry.cancel != nil {
			entry.cancel()
		}
		c.releasePeer(key)
		delete(state.peers, string(key))
	})
	entry.idle = idle
}

func signalPeerEntry(entry *peerDialEntry) {
	close(entry.changed)
	entry.changed = make(chan struct{})
}

func (c *ControlConnection) closePeerDials() {
	state := &c.peerDialState
	state.mu.Lock()
	defer state.mu.Unlock()
	for _, entry := range state.peers {
		if entry.cancel != nil {
			entry.cancel()
		}
		if entry.idle != nil {
			entry.idle.Stop()
		}
		signalPeerEntry(entry)
	}
	clear(state.peers)
}

func (c *ControlConnection) runPeerDial(ctx context.Context, entry *peerDialEntry) {
	state := &c.peerDialState
	relayDelay := peerReconnectMinDelay
	var relayRetryAt time.Time
	for {
		state.mu.Lock()
		if ctx.Err() != nil {
			state.mu.Unlock()
			return
		}
		session, route := c.currentPeer(entry.key)
		if entry.session != session {
			if session == nil {
				relayRetryAt = time.Now().Add(jitterPeerDelay(peerReconnectMinDelay))
				if entry.route == peerP2P {
					entry.p2pRetryAt = time.Now().Add(jitterPeerDelay(peerP2PMinDelay))
				}
			}
			entry.session, entry.route = session, route
			signalPeerEntry(entry)
		}

		var retryAt time.Time
		switch {
		case session != nil:
			relayDelay = peerReconnectMinDelay
			if route == peerRelay && entry.target.P2P != nil && entry.leases > 0 && entry.relayOnly == 0 && entry.cancelUpgrade == nil {
				if time.Now().Before(entry.p2pRetryAt) {
					retryAt = entry.p2pRetryAt
				} else {
					upgradeCtx, cancel := context.WithCancel(ctx)
					entry.cancelUpgrade = cancel
					go c.upgradePeerP2P(upgradeCtx, entry, entry.target)
				}
			}
		case entry.cancelUpgrade != nil && entry.relayOnly == 0 || entry.leases == 0:
			// The answerer can retire the relay before the offerer publishes
			// the direct session. Wait for that attempt, not another relay OPEN.
		case time.Now().Before(relayRetryAt):
			retryAt = relayRetryAt
		default:
			target := entry.target
			state.mu.Unlock()
			candidate, err := c.dialRelayOrAdopt(ctx, target, entry.key)
			state.mu.Lock()
			if ctx.Err() != nil {
				state.mu.Unlock()
				if candidate != nil {
					_ = candidate.Close()
				}
				return
			}
			current, _ := c.currentPeer(entry.key)
			if candidate != nil {
				if current != nil {
					_ = candidate.Close()
				} else {
					c.registerPeerLocked(candidate, entry.key, peerRelay, true)
				}
			} else if current == nil && err != nil {
				if isTargetChanged(err) {
					entry.err = err
					entry.cancel()
					entry.cancel = nil
					signalPeerEntry(entry)
					state.mu.Unlock()
					return
				}
				relayRetryAt = time.Now().Add(jitterPeerDelay(relayDelay))
				relayDelay = nextPeerDelay(relayDelay, peerReconnectMaxDelay)
			}
			state.mu.Unlock()
			continue
		}
		changed := entry.changed
		state.mu.Unlock()
		waitPeerChange(ctx, changed, session, retryAt)
	}
}

// A nil result without error means an inbound session arrived while dialing.
func (c *ControlConnection) dialRelayOrAdopt(ctx context.Context, target PeerTarget, key []byte) (*mux.Session, error) {
	type result struct {
		session *mux.Session
		err     error
	}
	dialCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	results := make(chan result)
	go func() {
		session, err := c.dialRelay(dialCtx, target, key)
		select {
		case results <- result{session, err}:
		case <-dialCtx.Done():
			if session != nil {
				_ = session.Close()
			}
		}
	}()
	ticker := time.NewTicker(peerCheckInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-ticker.C:
			if session, _ := c.currentPeer(key); session != nil {
				return nil, nil
			}
		case result := <-results:
			return result.session, result.err
		}
	}
}

func isTargetChanged(err error) bool {
	var muxErr *mux.Error
	return errors.As(err, &muxErr) && muxErr.Code == mux.RefusedStream && muxErr.Reason == "TARGET_CHANGED"
}

func (c *ControlConnection) upgradePeerP2P(ctx context.Context, entry *peerDialEntry, target PeerTarget) {
	p2p, err := c.dialP2P(ctx, target)
	c.finishPeerUpgrade(ctx, entry, p2p, err)
}

func (c *ControlConnection) finishPeerUpgrade(ctx context.Context, entry *peerDialEntry, p2p *mux.Session, err error) {
	state := &c.peerDialState
	state.mu.Lock()
	defer state.mu.Unlock()
	defer entry.cancelUpgrade()
	entry.cancelUpgrade = nil
	defer signalPeerEntry(entry)
	if ctx.Err() != nil {
		if p2p != nil {
			_ = p2p.Close()
		}
		return
	}
	if err == nil && p2p != nil {
		c.registerPeerLocked(p2p, entry.key, peerP2P, true)
	}
	if session, route := c.currentPeer(entry.key); route == peerP2P {
		entry.session, entry.route = session, route
		entry.p2pDelay = peerP2PMinDelay
	} else {
		entry.p2pRetryAt = time.Now().Add(jitterPeerDelay(entry.p2pDelay))
		entry.p2pDelay = nextPeerDelay(entry.p2pDelay, peerP2PMaxDelay)
	}
}

func waitPeerChange(ctx context.Context, changed <-chan struct{}, session *mux.Session, retryAt time.Time) {
	var draining <-chan struct{}
	if session != nil {
		draining = session.Draining()
	}
	var retry <-chan time.Time
	if !retryAt.IsZero() {
		timer := time.NewTimer(time.Until(retryAt))
		defer timer.Stop()
		retry = timer.C
	}
	select {
	case <-ctx.Done():
	case <-changed:
	case <-draining:
	case <-retry:
	}
}

func nextPeerDelay(delay, maximum time.Duration) time.Duration {
	if delay >= maximum/2 {
		return maximum
	}
	return delay * 2
}

// jitterPeerDelay varies retry intervals by up to twenty percent.
func jitterPeerDelay(delay time.Duration) time.Duration {
	if delay <= 0 {
		return 0
	}
	var raw [8]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return delay
	}
	fraction := float64(binary.LittleEndian.Uint64(raw[:])) / float64(math.MaxUint64)
	return time.Duration(float64(delay) * (0.8 + 0.4*fraction))
}
