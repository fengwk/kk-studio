package ide

import (
	"context"
	"sort"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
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
	targets := make([]releaseTarget, 0)
	for viewID, view := range s.views {
		if view.accessRevoking {
			// Revocation owns cleanup and still needs the bridge for recovery proof.
			continue
		}
		matchesCurrent := view.eventNode == eventNode && view.connectionID == connection
		matchesPending := view.bindingPending && view.pendingEventNode == eventNode && view.pendingConnection == connection
		if !matchesCurrent && !matchesPending || view.bindingReleased && !matchesPending {
			continue
		}
		if view.bindingPending && matchesPending {
			view.bindingReleasePending = true
		} else {
			if _, err := s.commitRevisionLocked(); err != nil {
				s.mu.Unlock()
				return nil, err
			}
			view.bindingReleased = true
		}
		target := releaseTarget{viewID: viewID, epoch: view.bindingEpoch, cancel: view.nativeCloseCancel}
		view.nativeCloseCancel = nil
		for stream := range view.streams {
			if stream.epoch == target.epoch {
				target.streams = append(target.streams, stream)
			}
		}
		targets = append(targets, target)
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
	if view == nil || view.browserSession != browserSession || view.bindingEpoch != command.GetBindingEpoch() || view.accessRevoking {
		snapshot := s.snapshotLocked()
		s.mu.Unlock()
		return successSnapshot(snapshot), nil
	}
	if _, err := s.commitRevisionLocked(); err != nil {
		s.mu.Unlock()
		return nil, err
	}
	// Fence user access and leases before waiting for any in-flight view operation.
	// Keep the internal bridge available to prove that cleanup will not lose drafts.
	view.accessRevoking = true
	s.clearExpiryLocked(view)
	if view.nativeCloseCancel != nil {
		view.nativeCloseCancel(errIDEAccessRevoked)
		view.nativeCloseCancel = nil
	}
	for stream := range view.streams {
		if stream.epoch == view.bindingEpoch {
			stream.cancel()
		}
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
	cleanup := func(cause error) (*protocol.IdeResult, error) {
		s.bridge.Revoke(viewID, epoch)
		s.emit(IdeServiceEvent{Kind: "cleanup-failed", ViewID: viewID, Message: SafeMessage(cause)})
		return nil, cause
	}
	if err := s.waitViewStreams(ctx, view); err != nil {
		return cleanup(err)
	}
	if _, err := s.snapshotRecovery(ctx, view, true); err != nil {
		return cleanup(err)
	}
	s.bridge.Revoke(viewID, epoch)
	result, err := s.finishClose(ctx, view, ManagedViewCloseExpired)
	if err != nil {
		return nil, err
	}
	return result, nil
}
