package runtime

import "time"

// AuthorityStatus describes whether the current control session has reached READY. When not ready,
// DisconnectedAt is the instant a previously READY connection was lost; zero means authority has
// never been established. Changed is closed whenever either fact changes.
type AuthorityStatus struct {
	Ready          bool
	DisconnectedAt time.Time
	Epoch          uint64
	Changed        <-chan struct{}
}

// AuthorityStatus reports control authority without exposing the connection itself.
func (r *Runtime) AuthorityStatus() AuthorityStatus {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return AuthorityStatus{Ready: r.authorityReady && r.connection != nil, DisconnectedAt: r.authorityDisconnected, Epoch: r.authorityEpoch, Changed: r.authorityChanged}
}

// signalAuthorityChangedLocked wakes observers of authority transitions. r.mu must be held.
func (r *Runtime) signalAuthorityChangedLocked() {
	close(r.authorityChanged)
	r.authorityChanged = make(chan struct{})
}
