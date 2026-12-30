package ide

import (
	"context"
	"sort"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func (s *Service) releaseConnection(command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	if err := s.requireDaemonInstance(command); err != nil {
		return nil, err
	}
	eventNode, err := requiredString(command.EventNodeId, "eventNodeId")
	if err != nil {
		return nil, err
	}
	eventNode, err = validateUUIDField(eventNode, "eventNodeId")
	if err != nil {
		return nil, err
	}
	connection, err := requiredString(command.ConnectionId, "connectionId")
	if err != nil {
		return nil, err
	}
	connection, err = validateUUIDField(connection, "connectionId")
	if err != nil {
		return nil, err
	}

	type releaseTarget struct {
		viewID  string
		epoch   int64
		cancel  context.CancelCauseFunc
		streams []*activeIdeStream
	}
	s.mu.Lock()
	var pending []*viewRecord
	targets := make([]releaseTarget, 0)
	for viewID, view := range s.views {
		if view.accessRevoking {
			// Revocation owns cleanup and still needs the bridge for recovery proof.
			continue
		}
		matchesCurrent := view.eventNode == eventNode && view.connectionID == connection
		matchesPending := view.bindingPending && view.pendingEventNode == eventNode && view.pendingConnection == connection
		if matchesPending {
			pending = append(pending, view)
		}
		if !matchesCurrent || view.bindingReleased {
			continue
		}
		targets = append(targets, releaseTarget{viewID: viewID, epoch: view.bindingEpoch, cancel: view.nativeCloseCancel})
	}
	if _, err := s.commitRevisionsLocked(len(targets)); err != nil {
		s.mu.Unlock()
		return nil, err
	}
	for _, view := range pending {
		view.bindingReleasePending = true
	}
	for i := range targets {
		target := &targets[i]
		view := s.views[target.viewID]
		view.bindingReleased = true
		fenceDocumentStreamsLocked(view)
		view.nativeCloseCancel = nil
		for stream := range view.streams {
			if stream.epoch == target.epoch {
				target.streams = append(target.streams, stream)
			}
		}
	}
	snapshot := s.snapshotLocked()
	s.mu.Unlock()
	sort.Slice(targets, func(i, j int) bool { return targets[i].viewID < targets[j].viewID })
	for _, target := range targets {
		if target.cancel != nil {
			target.cancel(errIDEAccessRevoked)
		}
		for _, stream := range target.streams {
			stream.cancel()
		}
		s.resolver.UnbindView(target.viewID, target.epoch)
		s.bridge.ReleaseBinding(target.viewID, target.epoch)
	}
	return successSnapshot(snapshot), nil
}

func (s *Service) revokeViewAccess(ctx context.Context, command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	if err := s.requireDaemonInstance(command); err != nil {
		return nil, err
	}
	viewID, err := requiredString(command.ViewId, "viewId")
	if err != nil {
		return nil, err
	}
	viewID, err = ValidateViewID(viewID)
	if err != nil {
		return nil, err
	}
	browserSession, err := requiredString(command.BrowserSessionId, "browserSessionId")
	if err != nil {
		return nil, err
	}
	browserSession, err = validateUUIDField(browserSession, "browserSessionId")
	if err != nil {
		return nil, err
	}
	if command.BindingEpoch == nil || command.GetBindingEpoch() <= 0 {
		return nil, NewError("bindingEpoch must be positive", "UNAVAILABLE")
	}

	s.mu.Lock()
	view := s.views[viewID]
	if view == nil || view.browserSession != browserSession ||
		(view.bindingEpoch != command.GetBindingEpoch() && view.revokedFromEpoch != command.GetBindingEpoch()) {
		snapshot := s.snapshotLocked()
		s.mu.Unlock()
		return successSnapshot(snapshot), nil
	}
	// Fence access before waiting for any in-flight operation. A later explicit
	// revocation may continue an incomplete cleanup, but cannot restore access.
	if !view.accessRevoking {
		if _, err := s.commitRevisionLocked(); err != nil {
			s.mu.Unlock()
			return nil, err
		}
		view.accessRevoking = true
		view.revokedFromEpoch = command.GetBindingEpoch()
		s.clearExpiryLocked(view)
		if view.nativeCloseCancel != nil {
			view.nativeCloseCancel(errIDEAccessRevoked)
			view.nativeCloseCancel = nil
		}
		for stream := range view.streams {
			stream.cancel()
		}
		s.resolver.UnbindView(viewID, view.bindingEpoch)
		s.bridge.ReleaseBinding(viewID, view.bindingEpoch)
	}
	s.mu.Unlock()

	defer s.viewLocks.Lock(viewID)()
	s.mu.Lock()
	// A RESUME already in native registration may settle a newer epoch, but it
	// cannot restore access. Follow that epoch on this record, not a replacement view.
	if s.views[viewID] != view {
		snapshot := s.snapshotLocked()
		s.mu.Unlock()
		return successSnapshot(snapshot), nil
	}
	if _, err := s.commitRevisionLocked(); err != nil {
		s.mu.Unlock()
		return nil, err
	}
	view.state = viewClosing
	view.cleanupFailed = true
	view.releaseDeferred = false
	epoch := view.bindingEpoch
	s.mu.Unlock()

	s.resolver.UnbindView(viewID, epoch)
	s.bridge.ReleaseBinding(viewID, epoch)
	if err := s.waitViewStreams(ctx, view); err != nil {
		return nil, s.cleanupFailed(view, err)
	}
	if !view.recoveryConfirmed && !view.nativeClosed {
		if _, err := s.snapshotRecovery(ctx, view, true); err != nil {
			return nil, s.cleanupFailed(view, err)
		}
		view.recoveryConfirmed = true
	}
	return s.finishClose(ctx, view, ManagedViewCloseExpired)
}
