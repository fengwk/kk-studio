package transport

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"math"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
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

	leases     int
	session    *mux.Session
	route      peerRoute
	changed    chan struct{}
	running    bool
	generation uint64
	cancel     context.CancelFunc
	idle       *time.Timer
	p2pStop    chan struct{}
	err        error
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
	if err := c.ctx.Err(); err != nil {
		return nil, nil, context.Cause(c.ctx)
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
		entry = &peerDialEntry{target: target, key: append([]byte(nil), key...), changed: make(chan struct{})}
		state.peers[peerID] = entry
	} else if entry.target.EnvironmentID != target.EnvironmentID || entry.target.DaemonInstanceID != target.DaemonInstanceID {
		state.mu.Unlock()
		return nil, nil, errors.New("peer key identifies a different target")
	}
	entry.leases++
	if entry.idle != nil {
		entry.idle.Stop()
		entry.idle = nil
	}
	state.mu.Unlock()

	for {
		if err := ctx.Err(); err != nil {
			c.releasePeerLease(key, entry)
			return nil, nil, err
		}
		if err := c.ctx.Err(); err != nil {
			c.releasePeerLease(key, entry)
			return nil, nil, context.Cause(c.ctx)
		}

		state.mu.Lock()
		if session, route := c.currentPeer(key); session != nil {
			entry.session, entry.route = session, route
			entry.err = nil
		} else if entry.session != nil {
			// currentPeer is authoritative; an old session can remain alive briefly
			// after GOAWAY but must not be handed to a new caller.
			entry.session, entry.route = nil, ""
		}
		if entry.session != nil && !sessionClosed(entry.session) {
			session, route := entry.session, entry.route
			if !entry.running {
				c.startPeerWorkerLocked(entry)
			}
			generation := entry.generation
			p2pStop := c.startP2PUpgradeLocked(entry, session, route)
			state.mu.Unlock()
			if p2pStop != nil {
				go c.upgradePeerP2P(c.ctx, entry, session, p2pStop, generation)
			}
			return session, c.peerLease(key, entry), nil
		}
		entry.session, entry.route = nil, ""
		if entry.err != nil {
			err := entry.err
			state.mu.Unlock()
			c.releasePeerLease(key, entry)
			return nil, nil, err
		}
		if !entry.running {
			c.startPeerWorkerLocked(entry)
		}
		changed := entry.changed
		state.mu.Unlock()

		select {
		case <-ctx.Done():
			c.releasePeerLease(key, entry)
			return nil, nil, ctx.Err()
		case <-c.ctx.Done():
			c.releasePeerLease(key, entry)
			return nil, nil, context.Cause(c.ctx)
		case <-changed:
		}
	}
}

func (c *ControlConnection) startPeerWorkerLocked(entry *peerDialEntry) {
	entry.generation++
	generation := entry.generation
	workerCtx, cancel := context.WithCancel(c.ctx)
	entry.cancel = cancel
	entry.running = true
	go c.runPeerDial(workerCtx, entry, generation)
}

func (c *ControlConnection) startP2PUpgradeLocked(entry *peerDialEntry, session *mux.Session, route peerRoute) chan struct{} {
	if route != peerRelay || entry.target.P2P == nil || entry.p2pStop != nil || entry.leases == 0 {
		return nil
	}
	stop := make(chan struct{})
	entry.p2pStop = stop
	return stop
}

func sessionClosed(session *mux.Session) bool {
	select {
	case <-session.Done():
		return true
	default:
		return false
	}
}

func (c *ControlConnection) peerLease(key []byte, entry *peerDialEntry) func() {
	var once sync.Once
	return func() {
		once.Do(func() { c.releasePeerLease(key, entry) })
	}
}

func (c *ControlConnection) releasePeerLease(key []byte, entry *peerDialEntry) {
	state := &c.peerDialState
	state.mu.Lock()
	defer state.mu.Unlock()
	if entry.leases > 0 {
		entry.leases--
	}
	if entry.leases != 0 || state.peers[string(key)] != entry {
		return
	}
	entry.generation++
	if entry.cancel != nil {
		entry.cancel()
		entry.cancel = nil
		entry.running = false
	}
	stopPeerP2P(entry)
	if entry.idle != nil {
		entry.idle.Stop()
	}
	delay := state.idleTimeout
	if delay <= 0 {
		delay = peerIdleTimeout
	}
	entry.idle = time.AfterFunc(delay, func() {
		state.mu.Lock()
		defer state.mu.Unlock()
		if state.peers[string(key)] != entry || entry.leases != 0 {
			return
		}
		// The acquire path uses this same lock, so idle GOAWAY cannot remove a
		// session after a new lease has been granted.
		c.releasePeer(key)
		entry.session, entry.route = nil, ""
		delete(state.peers, string(key))
	})
}

func stopPeerP2P(entry *peerDialEntry) {
	if entry.p2pStop != nil {
		close(entry.p2pStop)
		entry.p2pStop = nil
	}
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
		entry.generation++
		if entry.cancel != nil {
			entry.cancel()
			entry.cancel = nil
		}
		if entry.idle != nil {
			entry.idle.Stop()
			entry.idle = nil
		}
		stopPeerP2P(entry)
		signalPeerEntry(entry)
	}
	clear(state.peers)
}

func (c *ControlConnection) runPeerDial(ctx context.Context, entry *peerDialEntry, generation uint64) {
	delay := peerReconnectMinDelay
	for {
		if !c.peerDialActive(entry, generation) {
			return
		}
		if session, route := c.currentPeer(entry.key); session != nil {
			if !c.adoptPeerSession(ctx, entry, generation, session, route, false) {
				if !c.peerDialActive(entry, generation) {
					return
				}
				continue
			}
			c.peerDialState.mu.Lock()
			changed := entry.changed
			c.peerDialState.mu.Unlock()
			select {
			case <-ctx.Done():
				return
			case <-session.Done():
			case <-changed:
				continue
			}
			c.peerDialState.mu.Lock()
			activeGeneration := entry.generation == generation
			if activeGeneration && entry.session == session {
				entry.session, entry.route = nil, ""
				signalPeerEntry(entry)
			}
			if activeGeneration && entry.p2pStop != nil && entry.session != session {
				stopPeerP2P(entry)
			}
			c.peerDialState.mu.Unlock()
			if !activeGeneration {
				return
			}
			continue
		}

		session, route, owned, err := c.dialRelayOrAdopt(ctx, entry, generation)
		if err != nil {
			if current, currentRoute := c.currentPeer(entry.key); current != nil {
				if !c.adoptPeerSession(ctx, entry, generation, current, currentRoute, false) {
					return
				}
				continue
			}
			if isTargetChanged(err) {
				c.peerDialState.mu.Lock()
				if entry.generation == generation && entry.leases > 0 {
					entry.err = err
					entry.running = false
					if entry.cancel != nil {
						entry.cancel()
						entry.cancel = nil
					}
					signalPeerEntry(entry)
				}
				c.peerDialState.mu.Unlock()
				return
			}
			if !waitContext(ctx, jitterPeerDelay(delay)) {
				return
			}
			delay = nextPeerDelay(delay, peerReconnectMaxDelay)
			continue
		}
		if !c.adoptPeerSession(ctx, entry, generation, session, route, owned) {
			return
		}
		delay = peerReconnectMinDelay
	}
}

func (c *ControlConnection) peerDialActive(entry *peerDialEntry, generation uint64) bool {
	c.peerDialState.mu.Lock()
	defer c.peerDialState.mu.Unlock()
	return entry.generation == generation && entry.leases > 0
}

func (c *ControlConnection) dialRelayOrAdopt(ctx context.Context, entry *peerDialEntry, generation uint64) (*mux.Session, peerRoute, bool, error) {
	type result struct {
		session *mux.Session
		err     error
	}
	dialCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	results := make(chan result)
	go func() {
		session, err := c.dialRelay(dialCtx, entry.target, entry.key)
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
			return nil, "", false, ctx.Err()
		case <-ticker.C:
			if !c.peerDialActive(entry, generation) {
				return nil, "", false, context.Canceled
			}
			if session, route := c.currentPeer(entry.key); session != nil {
				cancel()
				return session, route, false, nil
			}
		case result := <-results:
			if result.err != nil {
				return nil, "", false, result.err
			}
			if result.session == nil {
				return nil, "", false, errors.New("relay dial returned no session")
			}
			return result.session, peerRelay, true, nil
		}
	}
}

func (c *ControlConnection) adoptPeerSession(ctx context.Context, entry *peerDialEntry, generation uint64, candidate *mux.Session, route peerRoute, owned bool) bool {
	state := &c.peerDialState
	state.mu.Lock()
	defer state.mu.Unlock()
	if entry.generation != generation || entry.leases == 0 || ctx.Err() != nil {
		if owned && candidate != nil {
			_ = candidate.Close()
		}
		return false
	}
	if current, currentRoute := c.currentPeer(entry.key); current != nil {
		if owned && candidate != nil && candidate != current {
			_ = candidate.Close()
		}
		candidate, route = current, currentRoute
	} else if candidate != nil && owned {
		candidate = c.registerPeer(candidate, entry.key, route, true)
		if candidate == nil {
			return false
		}
		if current, currentRoute := c.currentPeer(entry.key); current != nil {
			candidate, route = current, currentRoute
		}
	} else if candidate != nil {
		return false
	}
	if candidate == nil {
		return false
	}
	changed := entry.session != candidate || entry.route != route
	entry.session, entry.route = candidate, route
	entry.err = nil
	stop := c.startP2PUpgradeLocked(entry, candidate, route)
	if changed {
		signalPeerEntry(entry)
	}
	if stop != nil {
		go c.upgradePeerP2P(ctx, entry, candidate, stop, generation)
	}
	return true
}

func isTargetChanged(err error) bool {
	var muxErr *mux.Error
	return errors.As(err, &muxErr) && muxErr.Code == mux.RefusedStream && muxErr.Reason == "TARGET_CHANGED"
}

func (c *ControlConnection) upgradePeerP2P(ctx context.Context, entry *peerDialEntry, relay *mux.Session, stop <-chan struct{}, generation uint64) {
	delay := peerP2PMinDelay
	for {
		c.peerDialState.mu.Lock()
		needed := entry.generation == generation && entry.leases > 0 && entry.session == relay && entry.route == peerRelay
		c.peerDialState.mu.Unlock()
		current, route := c.currentPeer(entry.key)
		if !needed || current != relay || route != peerRelay {
			return
		}
		attemptCtx, cancelAttempt := contextWithStop(ctx, stop)
		p2p, err := c.dialP2P(attemptCtx, entry.target)
		if err == nil && p2p != nil {
			state := &c.peerDialState
			state.mu.Lock()
			if entry.generation != generation || entry.leases == 0 || entry.session != relay || attemptCtx.Err() != nil {
				state.mu.Unlock()
				cancelAttempt()
				_ = p2p.Close()
				return
			}
			winner := c.registerPeer(p2p, entry.key, peerP2P, true)
			current, route := c.currentPeer(entry.key)
			if winner == p2p && current == p2p && route == peerP2P {
				entry.session, entry.route = p2p, peerP2P
				signalPeerEntry(entry)
				state.mu.Unlock()
				cancelAttempt()
				return
			}
			state.mu.Unlock()
		}
		cancelAttempt()
		if !waitContextOrStop(ctx, stop, jitterPeerDelay(delay)) {
			return
		}
		delay = nextPeerDelay(delay, peerP2PMaxDelay)
	}
}

func contextWithStop(parent context.Context, stop <-chan struct{}) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithCancel(parent)
	go func() {
		select {
		case <-stop:
			cancel()
		case <-ctx.Done():
		}
	}()
	return ctx, cancel
}

func waitContext(ctx context.Context, delay time.Duration) bool {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func waitContextOrStop(ctx context.Context, stop <-chan struct{}, delay time.Duration) bool {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-stop:
		return false
	case <-timer.C:
		return true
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
