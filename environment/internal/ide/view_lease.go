package ide

import (
	"context"
	"time"
)

func (s *Service) expiryDueLocked(view *viewRecord, epoch int64, generation uint64) bool {
	return !s.closed && s.views[view.viewID] == view && !view.accessRevoking && view.bindingEpoch == epoch && view.expiryGeneration == generation &&
		view.state == viewOpen && !view.bindingPending && !s.scheduler.Now().Before(view.expiresAt)
}

func (s *Service) expireView(view *viewRecord, epoch int64, generation uint64) {
	s.mu.Lock()
	if !s.expiryDueLocked(view, epoch, generation) {
		s.mu.Unlock()
		return
	}
	fenceDocumentStreamsLocked(view)
	// The native close owns the view key lock; end its wait before taking that lock.
	if view.nativeCloseCancel != nil {
		view.nativeCloseCancel(errNativeCloseLeaseExpired)
	}
	s.mu.Unlock()

	defer s.viewLocks.Lock(view.viewID)()
	s.mu.Lock()
	if !s.expiryDueLocked(view, epoch, generation) {
		s.mu.Unlock()
		return
	}
	s.clearExpiryLocked(view)
	if _, err := s.commitRevisionLocked(); err != nil {
		s.mu.Unlock()
		return
	}
	view.state = viewClosing
	view.releaseDeferred = false
	s.operations.Add(1)
	s.mu.Unlock()
	defer s.operations.Done()

	// CLOSING fences new streams. Drain this binding before asking its host for proof.
	ctx, cancel := context.WithTimeout(s.lifetime, closeOperationTimeout)
	err := s.waitViewStreams(ctx, view)
	cancel()
	recoveryFailed := false
	if err == nil {
		_, err = s.snapshotRecovery(s.lifetime, view, true)
		recoveryFailed = err != nil
	}
	if err != nil {
		s.mu.Lock()
		if !s.closed && s.views[view.viewID] == view && !view.cleanupFailed && !view.accessRevoking {
			if _, commitErr := s.commitRevisionLocked(); commitErr == nil {
				view.state = viewOpen
				view.releaseDeferred = recoveryFailed
				s.scheduleExpiryLocked(view, s.scheduler.Now().Add(viewLeaseDuration))
			}
		}
		s.mu.Unlock()
		s.emit(IdeServiceEvent{Kind: "expiry-deferred", ViewID: view.viewID, Message: SafeMessage(err)})
		return
	}
	s.mu.Lock()
	current := !s.closed && s.views[view.viewID] == view && !view.cleanupFailed
	s.mu.Unlock()
	if current {
		view.recoveryConfirmed = true
		ctx, cancel := context.WithTimeout(s.lifetime, closeOperationTimeout)
		defer cancel()
		_, _ = s.finishClose(ctx, view, ManagedViewCloseExpired)
	}
}

// ApplyLease renews the view lease when an authorized ide-data grant matches its binding.
func (s *Service) ApplyLease(viewID string, epoch uint64) {
	if viewID == "" || epoch == 0 || epoch > uint64(^uint64(0)>>1) {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return
	}
	view := s.views[viewID]
	if !view.acceptsBindingAccess(int64(epoch)) {
		return
	}
	if view.releaseDeferred {
		if _, err := s.commitRevisionLocked(); err == nil {
			view.releaseDeferred = false
		}
	}
	view.lastProofAt, view.hasProof = s.scheduler.Now(), true
	s.scheduleExpiryLocked(view, time.Time{})
}

func (s *Service) scheduleExpiryLocked(view *viewRecord, notBefore time.Time) {
	s.clearExpiryLocked(view)
	if view.state != viewOpen || view.bindingPending || view.accessRevoking || s.closed {
		return
	}
	base := view.createdAt
	if view.hasProof {
		base = view.lastProofAt
	}
	view.bindingExpiresAt = base.Add(viewLeaseDuration)
	expires := view.bindingExpiresAt
	if notBefore.After(expires) {
		expires = notBefore
	}
	view.expiresAt = expires
	delay := expires.Sub(s.scheduler.Now())
	if delay < 0 {
		delay = 0
	}
	epoch, generation := view.bindingEpoch, view.expiryGeneration
	view.expiryTimer = s.scheduler.AfterFunc(delay, func() { s.expireView(view, epoch, generation) })
	// Deferred cleanup does not extend binding authority.
	if expires.After(view.bindingExpiresAt) {
		remaining := view.bindingExpiresAt.Sub(s.scheduler.Now())
		if remaining <= 0 {
			fenceDocumentStreamsLocked(view)
		} else {
			view.documentExpiryTimer = s.scheduler.AfterFunc(remaining, func() {
				s.mu.Lock()
				defer s.mu.Unlock()
				if s.views[view.viewID] == view && view.expiryGeneration == generation {
					fenceDocumentStreamsLocked(view)
				}
			})
		}
	}
}

func (s *Service) clearExpiry(view *viewRecord) {
	s.mu.Lock()
	s.clearExpiryLocked(view)
	s.mu.Unlock()
}

func (s *Service) clearExpiryLocked(view *viewRecord) {
	view.expiryGeneration++
	if view.expiryTimer != nil {
		view.expiryTimer.Stop()
		view.expiryTimer = nil
	}
	if view.documentExpiryTimer != nil {
		view.documentExpiryTimer.Stop()
		view.documentExpiryTimer = nil
	}
}
