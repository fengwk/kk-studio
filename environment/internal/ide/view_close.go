package ide

import (
	"context"
	"errors"
	"os"
	"strconv"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func (s *Service) closeView(ctx context.Context, command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	viewID, err := s.requiredViewCommand(command, false)
	if err != nil {
		return nil, err
	}
	if command.Discard == nil {
		return nil, NewError("discard is required", "UNAVAILABLE")
	}
	defer s.viewLocks.Lock(viewID)()
	view, err := s.requireBound(command, false)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	state, cleanupFailed := view.state, view.cleanupFailed
	directoryPersistenceFailed := view.directoryPersistenceFailed
	epoch := view.bindingEpoch
	s.mu.Unlock()
	if state == viewClosing {
		if !cleanupFailed {
			return nil, NewError("view is closing", "BUSY")
		}
		if directoryPersistenceFailed {
			if !command.GetDiscard() {
				return nil, NewError("directory state could not be persisted; confirm force close to continue", "CONTROL_UNAVAILABLE")
			}
			s.snapshotForClose(ctx, view)
		}
		return s.performClose(ctx, view, ManagedViewCloseDiscard)
	}
	mode := ManagedViewCloseNormal
	if command.GetDiscard() {
		mode = ManagedViewCloseDiscard
	}
	if mode == ManagedViewCloseDiscard && s.bridge.IsConnected(viewID, epoch) {
		s.mu.Lock()
		forceAllowed := view.forceAllowed
		s.mu.Unlock()
		if !forceAllowed {
			return nil, NewError("force close is only available when the window state is unknown", "BUSY")
		}
	}
	if mode == ManagedViewCloseNormal {
		if !s.bridge.IsConnected(viewID, epoch) {
			s.deferUnknownOutcome(view)
			return nil, NewError("IDE control channel is unavailable; confirm force close to continue", "CONTROL_UNAVAILABLE")
		}
		result, err := s.requestNativeClose(ctx, view, epoch, false)
		if err != nil || result == nil {
			return nil, err
		}
		if !result.OK {
			s.mu.Lock()
			view.forceAllowed = result.Code == "OUTCOME_UNKNOWN" || result.Code == "CONTROL_UNAVAILABLE"
			s.scheduleExpiryLocked(view, s.scheduler.Now().Add(viewLeaseDuration))
			s.mu.Unlock()
			code := result.Code
			if code == "" {
				code = "UNAVAILABLE"
			}
			return nil, NewError(result.MessageOr("IDE close outcome is unknown"), code)
		}
		if !s.isCurrent(view) {
			return nil, NewError("view binding changed", "VIEW_GONE")
		}
		forceAllowed := false
		if err := s.enterClosing(view, &forceAllowed); err != nil {
			return nil, err
		}
	} else {
		if err := s.enterClosing(view, nil); err != nil {
			return nil, err
		}
		s.snapshotForClose(ctx, view)
	}
	return s.performClose(ctx, view, mode)
}

var errNativeCloseLeaseExpired = errors.New("IDE lease expired while waiting for native close")
var errIDEAccessRevoked = errors.New("IDE binding access was revoked")

// requestNativeClose asks the connected window to close while holding its view key lock.
func (s *Service) requestNativeClose(ctx context.Context, view *viewRecord, epoch int64, discard bool) (*BridgeResult, error) {
	closeCtx, cancel := context.WithCancelCause(ctx)
	defer cancel(nil)
	s.mu.Lock()
	// A due expiry may already be queued on the view key lock. Do not start an
	// unbounded wait that its callback could no longer interrupt.
	if s.views[view.viewID] != view || view.bindingEpoch != epoch || view.bindingAccessFenced() || !discard && !view.acceptsBindingAccess(epoch) {
		s.mu.Unlock()
		return nil, NewError("IDE binding is no longer active", "STALE_BINDING")
	}
	if !discard && !s.scheduler.Now().Before(view.expiresAt) {
		s.mu.Unlock()
		return nil, NewError("IDE view lease expired", "BUSY")
	}
	view.nativeCloseCancel = cancel
	s.mu.Unlock()
	stop := context.AfterFunc(s.lifetime, func() { cancel(nil) })
	defer stop()
	result, requestErr := s.bridge.Request(closeCtx, view.viewID, BridgeCommand{Op: "closeView", Discard: discard}, BridgeRequestOptions{ExpectedEpoch: epoch})
	s.mu.Lock()
	view.nativeCloseCancel = nil
	fenced := view.bindingAccessFenced()
	expired := context.Cause(closeCtx) == errNativeCloseLeaseExpired
	if expired {
		view.forceAllowed = true
	}
	s.mu.Unlock()
	if fenced {
		return nil, NewError("IDE binding is no longer active", "STALE_BINDING")
	}
	if expired {
		// The host may still finish its dialog. Leave the due timer in charge of
		// recovery, rather than treating the interrupted wait as a new lease.
		return nil, NewError("IDE close outcome is unknown", "OUTCOME_UNKNOWN")
	}
	if discard {
		return &result, requestErr
	}
	if requestErr == nil && result.Code == "CANCELLED" {
		return &result, nil
	}
	if requestErr != nil || ctx.Err() != nil || !s.bridge.IsConnected(view.viewID, epoch) {
		s.deferUnknownOutcome(view)
		code := "OUTCOME_UNKNOWN"
		var bridgeErr *Error
		if !result.sent && (result.Code == "VIEW_GONE" || (errors.As(requestErr, &bridgeErr) && bridgeErr.Code == "UNAVAILABLE")) {
			code = "CONTROL_UNAVAILABLE"
		}
		if code == "CONTROL_UNAVAILABLE" {
			return nil, NewError("IDE control channel is unavailable; confirm force close to continue", code)
		}
		return nil, NewError("IDE close outcome is unknown", code)
	}
	return &result, nil
}

// deferUnknownOutcome keeps the view leased and allows a later forced close.
func (s *Service) deferUnknownOutcome(view *viewRecord) {
	s.mu.Lock()
	view.forceAllowed = true
	s.scheduleExpiryLocked(view, s.scheduler.Now().Add(viewLeaseDuration))
	s.mu.Unlock()
}

// enterClosing commits the revision and marks the view closing in one critical section.
// forceAllowed is only assigned when supplied, matching the two close modes' distinct intent.
func (s *Service) enterClosing(view *viewRecord, forceAllowed *bool) error {
	s.mu.Lock()
	if view.bindingAccessFenced() {
		s.mu.Unlock()
		return NewError("IDE binding is no longer active", "STALE_BINDING")
	}
	if forceAllowed != nil {
		view.forceAllowed = *forceAllowed
	}
	_, err := s.commitRevisionLocked()
	if err == nil {
		view.state = viewClosing
		view.releaseDeferred = false
	}
	s.clearExpiryLocked(view)
	s.mu.Unlock()
	return err
}

func (s *Service) performClose(ctx context.Context, view *viewRecord, mode ManagedViewCloseMode) (*protocol.IdeResult, error) {
	if err := s.waitViewStreams(ctx, view); err != nil {
		return nil, s.cleanupFailed(view, err)
	}
	return s.finishClose(ctx, view, mode)
}

func (s *Service) finishClose(ctx context.Context, view *viewRecord, mode ManagedViewCloseMode) (*protocol.IdeResult, error) {
	epoch := view.bindingEpoch
	if mode == ManagedViewCloseDiscard && s.bridge.IsConnected(view.viewID, epoch) {
		result, err := s.requestNativeClose(ctx, view, epoch, true)
		if result == nil {
			return nil, err
		}
		if err != nil || !result.OK {
			message := "ide window did not confirm close"
			if result.Message != "" {
				message = result.Message
			}
			return nil, s.cleanupFailed(view, NewError(message, "CLEANUP_FAILED"))
		}
	}
	if !s.isCurrent(view) {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	// Internal expiry/revocation can complete safe cleanup even when user access is fenced.
	s.mu.Lock()
	revoking := view.accessRevoking
	s.mu.Unlock()
	if mode != ManagedViewCloseExpired && revoking {
		return nil, NewError("IDE binding access was revoked", "STALE_BINDING")
	}
	serverMode := mode
	if mode == ManagedViewCloseNormal {
		serverMode = ManagedViewCloseDiscard
	}
	result, err := s.manager.CloseView(ctx, view.viewID, epoch, serverMode)
	if err != nil {
		return nil, s.cleanupFailed(view, err)
	}
	if result == nil || !result.Cleanup.Complete || result.State != ManagedViewClosed {
		return nil, s.cleanupFailed(view, NewError("managed view resources did not report exit", "CLEANUP_FAILED"))
	}
	s.clearExpiry(view)
	s.bridge.Revoke(view.viewID, epoch)
	s.resolver.UnbindView(view.viewID, epoch)
	if err := os.Remove(view.workspacePath); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, s.cleanupFailed(view, NewError("managed workspace could not be removed", "CLEANUP_FAILED"))
	}
	s.mu.Lock()
	if s.views[view.viewID] == view && view.bindingEpoch == epoch {
		_, err = s.commitRevisionLocked()
		if err == nil {
			delete(s.views, view.viewID)
		}
	}
	var snapshot IdeSnapshot
	if err == nil {
		snapshot = s.snapshotLocked()
	}
	s.mu.Unlock()
	if err != nil {
		return nil, err
	}
	s.scheduleIdleStop()
	return successSnapshot(snapshot), nil
}

func (s *Service) snapshotForClose(ctx context.Context, view *viewRecord) {
	complete, err := s.snapshotRecovery(ctx, view, false)
	if err != nil {
		s.emit(IdeServiceEvent{Kind: "backup-failed", ViewID: view.viewID, Message: SafeMessage(err)})
	} else if !complete {
		s.emit(IdeServiceEvent{Kind: "backup-incomplete", ViewID: view.viewID, Message: "dirty text snapshot was incomplete"})
	}
}

// Automatic cleanup requires explicit, complete proof; explicit force close is best-effort.
func (s *Service) snapshotRecovery(ctx context.Context, view *viewRecord, requireComplete bool) (bool, error) {
	if !s.bridge.IsConnected(view.viewID, view.bindingEpoch) {
		return false, NewError("recovery bridge is not connected", "UNAVAILABLE")
	}
	limit := s.recoveryQuota
	if limit > 4<<20 {
		limit = 4 << 20
	}
	signal, cancel := context.WithTimeout(ctx, closeOperationTimeout)
	defer cancel()
	result, err := s.bridge.Request(signal, view.viewID, BridgeCommand{Op: "snapshot", MaxBytes: limit}, BridgeRequestOptions{ExpectedEpoch: view.bindingEpoch})
	if err != nil {
		return false, err
	}
	if !result.OK {
		if requireComplete {
			return false, NewError("dirty text snapshot failed", "UNAVAILABLE")
		}
		return false, NewError(result.MessageOr("dirty text snapshot failed"), "UNAVAILABLE")
	}
	complete := result.Complete != nil && *result.Complete && (result.Omitted == nil || *result.Omitted == 0)
	// A view without a directory may hold drafts from unrelated files, so a force close also needs
	// a captured, provably complete set of absolute-path documents.
	if (requireComplete || view.directory == "") && (!complete || result.Documents == nil) {
		return false, NewError("dirty text snapshot was incomplete", "UNAVAILABLE")
	}
	if len(result.Documents) == 0 {
		return complete, nil
	}
	documents := make([]RecoveryDocument, len(result.Documents))
	for i, document := range result.Documents {
		documents[i] = RecoveryDocument(document)
	}
	backup := RecoveryBackup{ViewID: view.viewID, BindingEpoch: strconv.FormatInt(view.bindingEpoch, 10), Directory: view.directory, CreatedAt: s.scheduler.Now().UTC().Format(time.RFC3339Nano), Complete: complete, Documents: documents}
	s.recoveryMu.Lock()
	defer s.recoveryMu.Unlock()
	if requireComplete {
		_, err = writeDurableRecoveryBackup(s.cfg, backup, s.recoveryQuota)
	} else {
		_, err = WriteRecoveryBackup(s.cfg, backup, s.recoveryQuota)
	}
	if err != nil {
		// Recovery writers return path-free diagnostics, unlike raw filesystem errors.
		return false, NewError(err.Error(), "UNAVAILABLE")
	}
	return complete, nil
}

func (s *Service) cleanupFailed(view *viewRecord, err error) error {
	s.mu.Lock()
	if s.views[view.viewID] == view {
		if view.state != viewClosing {
			_, _ = s.commitRevisionLocked()
		}
		view.state, view.cleanupFailed = viewClosing, true
		view.releaseDeferred = false
		s.clearExpiryLocked(view)
	}
	s.mu.Unlock()
	message := SafeMessage(err)
	var ideErr *Error
	if errors.As(err, &ideErr) {
		message = ideErr.Message
	}
	s.emit(IdeServiceEvent{Kind: "cleanup-failed", ViewID: view.viewID, Message: message})
	return err
}
