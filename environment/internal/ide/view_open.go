package ide

import (
	"context"
	"os"
	"path/filepath"
	"strconv"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func (s *Service) openCommand(ctx context.Context, command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	if err := s.requireDaemonInstance(command); err != nil {
		return nil, err
	}
	parsed, err := s.parseOpen(command)
	if err != nil {
		return nil, err
	}
	shape := openShape(parsed)
	defer s.claimLocks.Lock(parsed.claimID)()
	if reply, err := s.replayClaim(parsed.claimID, shape); err != nil || reply != nil {
		return reply, err
	}
	defer s.viewLocks.Lock(parsed.viewID)()
	if reply, err := s.replayClaim(parsed.claimID, shape); err != nil || reply != nil {
		return reply, err
	}
	s.mu.Lock()
	existing := s.views[parsed.viewID]
	if parsed.mode == protocol.IdeOpenMode_RESUME {
		if existing == nil {
			s.mu.Unlock()
			return nil, NewError("view is gone", "VIEW_GONE")
		}
		s.mu.Unlock()
		return s.resumeView(ctx, parsed, existing)
	}
	if existing != nil {
		browserSession := existing.browserSession
		s.mu.Unlock()
		if browserSession != parsed.browserSession {
			return nil, NewError("view is owned by another browser session", "VIEW_OWNED_BY_OTHER_SESSION")
		}
		return nil, NewError("view already exists for this session", "STALE_BINDING")
	}
	if len(s.views)+len(s.reservations) >= s.maxViews {
		s.mu.Unlock()
		if err := s.awaitReady(ctx); err != nil {
			return nil, err
		}
		s.mu.Lock()
		if len(s.views)+len(s.reservations) >= s.maxViews {
			s.mu.Unlock()
			return nil, NewError("IDE view limit reached", "IDE_CAPACITY_EXCEEDED")
		}
	}
	s.reservations[parsed.viewID] = struct{}{}
	s.cancelIdleLocked()
	crashAtStart := s.crashEpoch
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.reservations, parsed.viewID)
		s.mu.Unlock()
		s.scheduleIdleStop()
	}()
	if err := s.awaitReady(ctx); err != nil {
		return nil, err
	}
	if err := s.convergeAfterCrash(ctx); err != nil {
		return nil, err
	}
	// A caller-selected CREATE id must not turn a later snapshot into a replacement
	// for a retired view's backup. The per-view lock fences any publication here.
	for _, prior := range []bool{false, true} {
		record, err := readRecoveryBackup(s.cfg, parsed.viewID, s.recoveryQuota, prior)
		if err != nil || record != nil && (record.ActorID != 0 || parsed.actorID != 0) {
			return nil, NewError("a new view id is required", "STALE_BINDING")
		}
	}
	return s.createView(ctx, parsed, shape, crashAtStart)
}

// createView resolves the workspace, starts the session and registers the new view.
func (s *Service) createView(ctx context.Context, parsed parsedOpen, shape string, crashAtStart uint64) (*protocol.IdeResult, error) {
	directory, workspacePath, epoch, err := s.prepareOpenWorkspace(parsed)
	if err != nil {
		return nil, err
	}
	session, err := s.manager.EnsureStarted(ctx)
	if err != nil {
		_ = os.Remove(workspacePath)
		return nil, err
	}
	s.recordGeneration(session.Generation)
	if err := s.registerOpenView(ctx, parsed, epoch, directory, workspacePath, crashAtStart, session); err != nil {
		return nil, err
	}
	view := &viewRecord{
		viewID: parsed.viewID, browserSession: parsed.browserSession, eventNode: parsed.eventNode,
		connectionID: parsed.connectionID, claimID: parsed.claimID, actorID: parsed.actorID, chatSpaceID: parsed.chatSpaceID, bindingEpoch: epoch,
		directory: directory, workspacePath: workspacePath, state: viewOpen,
		createdAt: s.scheduler.Now(), streams: make(map[*activeIdeStream]struct{}), sessionGeneration: session.Generation,
	}
	s.mu.Lock()
	// watchExit clears the session before its callback can advance crashEpoch.
	if s.crashEpoch != crashAtStart || currentGeneration(s.manager) != session.Generation {
		s.mu.Unlock()
		return nil, s.failOpenRegistration(ctx, parsed, epoch, directory, workspacePath, crashAtStart, session, nil)
	}
	s.bridge.Assign(view.viewID, epoch, directory)
	s.resolver.BindView(view.viewID, epoch, session.Port, session.Cookie)
	_, _ = s.commitRevisionLocked()
	s.views[view.viewID] = view
	s.scheduleExpiryLocked(view, time.Time{})
	s.rememberClaimLocked(parsed.claimID, claimRecord{shape: shape, viewID: view.viewID, epoch: epoch})
	reply := openReply(view, s.snapshotLocked())
	s.mu.Unlock()
	return reply, nil
}

// prepareOpenWorkspace writes and resolves the managed workspace file under a fresh epoch. A view
// created without a directory keeps an empty folder list; no host home is substituted.
func (s *Service) prepareOpenWorkspace(parsed parsedOpen) (string, string, int64, error) {
	directory := ""
	if parsed.hasDirectory {
		canonical, err := CanonicalDirectory(parsed.directory)
		if err != nil {
			return "", "", 0, err
		}
		directory = canonical
	}
	writtenPath := filepath.Join(s.paths.ViewsDir, parsed.viewID+".code-workspace")
	if err := s.writeManagedWorkspace(writtenPath, directory); err != nil {
		return "", "", 0, NewError("managed workspace could not be written", "UNAVAILABLE")
	}
	workspacePath, err := filepath.EvalSymlinks(writtenPath)
	if err != nil {
		_ = os.Remove(writtenPath)
		return "", "", 0, NewError("managed workspace could not be resolved", "UNAVAILABLE")
	}
	s.mu.Lock()
	epoch, err := s.commitRevisionLocked()
	s.mu.Unlock()
	if err != nil {
		_ = os.Remove(workspacePath)
		return "", "", 0, err
	}
	return directory, workspacePath, epoch, nil
}

// A crash may have completed before session selection. After this check the
// manager fences registration to the selected generation.
func (s *Service) registerAtCrashEpoch(ctx context.Context, crashAtStart uint64, session *CodeServerSession, viewID string, epoch int64, workspacePath string) (*ManagedViewInspection, error) {
	if s.currentCrashEpoch() != crashAtStart {
		return nil, NewError("code-server generation changed during view registration", "BUSY")
	}
	return s.manager.RegisterView(ctx, session.Generation, viewID, epoch, workspacePath)
}

// registerOpenView rejects a drifted registration and decides how to retain the failed view.
func (s *Service) registerOpenView(ctx context.Context, parsed parsedOpen, epoch int64, directory, workspacePath string, crashAtStart uint64, session *CodeServerSession) error {
	registered, registerErr := s.registerAtCrashEpoch(ctx, crashAtStart, session, parsed.viewID, epoch, workspacePath)
	if registerErr == nil && s.registrationConfirmed(registered, epoch, workspacePath, crashAtStart, session) {
		return nil
	}
	return s.failOpenRegistration(ctx, parsed, epoch, directory, workspacePath, crashAtStart, session, registerErr)
}

func (s *Service) failOpenRegistration(ctx context.Context, parsed parsedOpen, epoch int64, directory, workspacePath string, crashAtStart uint64, session *CodeServerSession, reason error) error {
	if s.currentCrashEpoch() != crashAtStart || currentGeneration(s.manager) != session.Generation {
		reason = NewError("code-server generation changed during view registration", "BUSY")
	} else if reason == nil {
		reason = NewError("managed view registration drifted", "CLEANUP_FAILED")
	}
	cleanupFailed := true
	if s.currentCrashEpoch() == crashAtStart && currentGeneration(s.manager) == session.Generation {
		cleanupCtx, cancel := s.cleanupContext(ctx)
		closed, closeErr := s.manager.CloseView(cleanupCtx, parsed.viewID, epoch, ManagedViewCloseDiscard)
		cancel()
		cleanupFailed = closeErr != nil || closed == nil || closed.State != ManagedViewClosed || !closed.Cleanup.Complete
	}
	s.mu.Lock()
	crashed := s.crashEpoch != crashAtStart
	if crashed {
		// Recovery supersedes the old process's cleanup result, even if it finished first.
		cleanupFailed = s.crashRecovery != nil || s.crashUnconverged
	}
	if cleanupFailed {
		view := &viewRecord{viewID: parsed.viewID, browserSession: parsed.browserSession, actorID: parsed.actorID, chatSpaceID: parsed.chatSpaceID, eventNode: parsed.eventNode, connectionID: parsed.connectionID, claimID: parsed.claimID, bindingEpoch: epoch, directory: directory, workspacePath: workspacePath, state: viewClosing, cleanupFailed: true, createdAt: s.scheduler.Now(), streams: make(map[*activeIdeStream]struct{}), sessionGeneration: session.Generation}
		_, _ = s.commitRevisionLocked()
		s.views[view.viewID] = view
		s.mu.Unlock()
		s.emit(IdeServiceEvent{Kind: "cleanup-failed", ViewID: view.viewID, Message: "failed view registration could not be cleaned up"})
	} else {
		s.mu.Unlock()
		// As in releaseInvalidatedViewsLocked, keep the descriptor for draft recovery.
		if !crashed {
			_ = os.Remove(workspacePath)
		}
	}
	return reason
}

// registrationConfirmed reports whether the manager accepted this epoch, workspace and generation.
func (s *Service) registrationConfirmed(registered *ManagedViewInspection, epoch int64, workspacePath string, crashAtStart uint64, session *CodeServerSession) bool {
	return registered != nil && registered.State == ManagedViewOpen && registered.BindingEpoch == strconv.FormatInt(epoch, 10) && registered.WorkspacePath == workspacePath && s.currentCrashEpoch() == crashAtStart && currentGeneration(s.manager) == session.Generation
}

// resumeBinding carries the epoch pair and workspace fixed at the start of one resume attempt.
type resumeBinding struct {
	view          *viewRecord
	command       parsedOpen
	session       *CodeServerSession
	oldEpoch      int64
	newEpoch      int64
	crashAtStart  uint64
	workspacePath string
	directory     string
}

func (s *Service) resumeView(ctx context.Context, command parsedOpen, view *viewRecord) (*protocol.IdeResult, error) {
	currentDirectory, err := s.admitsResume(command, view)
	if err != nil {
		return nil, err
	}
	// The view lock prevents a new directory command, but a late host confirmation can
	// cross from bridge pending into a callback waiting for this same lock.
	if !s.bridge.directorySettled(view.viewID, command.expectedEpoch, currentDirectory) {
		return nil, NewError("directory change has not settled", "BUSY")
	}
	if command.hasDirectory {
		directory, err := CanonicalDirectory(command.directory)
		if err != nil {
			return nil, err
		}
		if directory != currentDirectory {
			return nil, NewError("resume must not change the workspace directory", "VIEW_IN_USE")
		}
	}
	if err := s.awaitReady(ctx); err != nil {
		return nil, err
	}
	binding, err := s.beginResume(command, view)
	if err != nil {
		return nil, err
	}
	s.abortViewStreams(view)
	registered, registerErr := s.registerAtCrashEpoch(ctx, binding.crashAtStart, binding.session, view.viewID, binding.newEpoch, binding.workspacePath)
	if registerErr == nil && s.registrationConfirmed(registered, binding.newEpoch, binding.workspacePath, binding.crashAtStart, binding.session) {
		if reply, err := s.commitResumedBinding(binding, true); reply != nil || err != nil {
			return reply, err
		}
	}
	registerErr = s.resumeFailure(registerErr, binding)
	return s.reconcileResume(ctx, binding, registerErr)
}

// bindingBlocksResume reports whether a different physical connection still holds the binding.
// The caller must hold s.mu.
func (s *Service) bindingBlocksResume(command parsedOpen, view *viewRecord) bool {
	return !view.bindingReleased && (view.eventNode != command.eventNode || view.connectionID != command.connectionID) &&
		s.scheduler.Now().Before(view.bindingExpiresAt)
}

// admitsResume reports the current directory when the view may accept a new binding.
func (s *Service) admitsResume(command parsedOpen, view *viewRecord) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if view.state != viewOpen || view.accessRevoking {
		return "", NewError("view is closing", "BUSY")
	}
	if view.cleanupFailed {
		return "", NewError("view cleanup is incomplete", "CLEANUP_FAILED")
	}
	if view.browserSession != command.browserSession {
		return "", NewError("view is owned by another browser session", "VIEW_OWNED_BY_OTHER_SESSION")
	}
	if view.bindingEpoch != command.expectedEpoch {
		return "", NewError("view binding changed", "STALE_BINDING")
	}
	if view.actorID != command.actorID || view.chatSpaceID != command.chatSpaceID {
		return "", NewError("view scope changed", "VIEW_OWNED_BY_OTHER_SESSION")
	}
	if s.bindingBlocksResume(command, view) {
		return "", NewError("current IDE binding is still active", "VIEW_IN_USE")
	}
	return view.directory, nil
}

// beginResume takes the epoch pair and marks the binding pending until it is settled.
func (s *Service) beginResume(command parsedOpen, view *viewRecord) (resumeBinding, error) {
	s.mu.Lock()
	if s.views[view.viewID] != view || view.state != viewOpen || view.bindingPending || view.accessRevoking || view.bindingEpoch != command.expectedEpoch {
		s.mu.Unlock()
		return resumeBinding{}, NewError("view binding changed", "STALE_BINDING")
	}
	if s.bindingBlocksResume(command, view) {
		s.mu.Unlock()
		return resumeBinding{}, NewError("current IDE binding is still active", "VIEW_IN_USE")
	}
	binding := resumeBinding{view: view, command: command, oldEpoch: view.bindingEpoch, crashAtStart: s.crashEpoch}
	view.bindingPending = true
	view.pendingEventNode = command.eventNode
	view.pendingConnection = command.connectionID
	view.bindingReleasePending = false
	s.clearExpiryLocked(view)
	newEpoch, err := s.commitRevisionLocked()
	if err != nil {
		view.bindingPending = false
		s.scheduleExpiryLocked(view, s.scheduler.Now().Add(viewLeaseDuration))
		s.mu.Unlock()
		return resumeBinding{}, err
	}
	fenceDocumentStreamsLocked(view)
	binding.newEpoch = newEpoch
	binding.workspacePath, binding.directory = view.workspacePath, view.directory
	s.mu.Unlock()
	session := s.manager.Session()
	if session == nil {
		s.mu.Lock()
		view.bindingPending = false
		view.pendingEventNode, view.pendingConnection = "", ""
		view.bindingReleasePending = false
		s.scheduleExpiryLocked(view, time.Time{})
		s.mu.Unlock()
		return resumeBinding{}, NewError("code-server is not running", "UNAVAILABLE")
	}
	s.recordGeneration(session.Generation)
	binding.session = session
	return binding, nil
}

// resumeFailure settles the error reported when the direct registration was not confirmed.
func (s *Service) resumeFailure(registerErr error, binding resumeBinding) error {
	if registerErr == nil {
		registerErr = NewError("managed view did not accept the new binding epoch", "CLEANUP_FAILED")
	}
	if s.currentCrashEpoch() != binding.crashAtStart || currentGeneration(s.manager) != binding.session.Generation {
		return NewError("code-server generation changed during resume", "BUSY")
	}
	return registerErr
}

// reconcileResume settles a lost management response from the native registry alone.
func (s *Service) reconcileResume(ctx context.Context, binding resumeBinding, registerErr error) (*protocol.IdeResult, error) {
	reconcileCtx, cancel := s.cleanupContext(ctx)
	nativeViews, listErr := s.manager.ListViews(reconcileCtx)
	cancel()
	if listErr != nil || s.currentCrashEpoch() != binding.crashAtStart || currentGeneration(s.manager) != binding.session.Generation {
		return nil, s.markResumeUnverified(binding.view, registerErr)
	}
	for _, nativeView := range nativeViews {
		if nativeView.ViewID != binding.view.viewID || nativeView.State != ManagedViewOpen || nativeView.WorkspacePath != binding.workspacePath {
			continue
		}
		if nativeView.BindingEpoch == strconv.FormatInt(binding.newEpoch, 10) {
			if reply, err := s.commitResumedBinding(binding, false); reply != nil || err != nil {
				return reply, err
			}
		}
		if nativeView.BindingEpoch == strconv.FormatInt(binding.oldEpoch, 10) {
			s.mu.Lock()
			view := binding.view
			view.bindingPending = false
			view.pendingEventNode, view.pendingConnection = "", ""
			view.bindingReleasePending = false
			s.scheduleExpiryLocked(view, time.Time{})
			s.mu.Unlock()
			return nil, registerErr
		}
	}
	return nil, s.markResumeUnverified(binding.view, registerErr)
}

// resumedBindingCurrent reports whether the pending binding still owns the same view and crash epoch.
// The caller holds s.mu.
func (s *Service) resumedBindingCurrent(view *viewRecord, oldEpoch int64, crashAtStart uint64) bool {
	return s.views[view.viewID] == view && view.state == viewOpen && view.bindingPending && view.bindingEpoch == oldEpoch && s.crashEpoch == crashAtStart
}

// commitResumedBinding installs the new epoch under the same liveness checks as the caller.
// assignDirectory is false for the reconciliation path, which leaves the directory untouched.
func (s *Service) commitResumedBinding(binding resumeBinding, assignDirectory bool) (*protocol.IdeResult, error) {
	command, view, session := binding.command, binding.view, binding.session
	newEpoch, oldEpoch, crashAtStart := binding.newEpoch, binding.oldEpoch, binding.crashAtStart
	directory := binding.directory
	s.mu.Lock()
	current := s.resumedBindingCurrent(view, oldEpoch, crashAtStart)
	s.mu.Unlock()
	if !current {
		return nil, nil
	}

	// Publish the new native binding before changing the snapshot-visible identity. While this
	// work is in flight, the old epoch remains fenced by bindingPending and snapshots stay stable.
	s.bridge.Assign(view.viewID, newEpoch, directory)
	s.resolver.BindView(view.viewID, newEpoch, session.Port, session.Cookie)

	s.mu.Lock()
	current = s.resumedBindingCurrent(view, oldEpoch, crashAtStart)
	var err error
	if current {
		_, err = s.commitRevisionLocked()
		if err == nil {
			view.bindingEpoch = newEpoch
			view.bindingReleased = view.bindingReleasePending && view.pendingEventNode == command.eventNode && view.pendingConnection == command.connectionID
			view.bindingReleasePending = false
			view.eventNode = command.eventNode
			view.connectionID = command.connectionID
			view.claimID = command.claimID
			view.cleanupFailed = false
			view.releaseDeferred = false
			view.forceAllowed = false
			view.hasProof = false
			view.createdAt = s.scheduler.Now()
			view.sessionGeneration = session.Generation
			if assignDirectory {
				view.directory = directory
			}
			view.bindingPending = false
			view.pendingEventNode, view.pendingConnection = "", ""
			s.scheduleExpiryLocked(view, time.Time{})
			if !view.accessRevoking {
				s.rememberClaimLocked(command.claimID, claimRecord{shape: openShape(command), viewID: view.viewID, epoch: newEpoch})
			}
		}
	}
	var reply *protocol.IdeResult
	revoked := current && err == nil && view.accessRevoking
	if current && err == nil && !revoked {
		reply = openReply(view, s.snapshotLocked())
	}
	released := current && err == nil && view.bindingReleased
	s.mu.Unlock()
	if !current || err != nil || released || revoked {
		s.resolver.UnbindView(view.viewID, newEpoch)
	}
	if !current || err != nil {
		s.bridge.Revoke(view.viewID, newEpoch)
	} else if released || revoked {
		s.bridge.ReleaseBinding(view.viewID, newEpoch)
	}
	if revoked {
		return nil, NewError("IDE binding access was revoked", "STALE_BINDING")
	}
	return reply, nil
}

// markResumeUnverified retains the view as a cleanup failure that needs an explicit close.
func (s *Service) markResumeUnverified(view *viewRecord, registerErr error) error {
	s.mu.Lock()
	if view.state != viewClosing || !view.cleanupFailed {
		_, _ = s.commitRevisionLocked()
		view.state, view.cleanupFailed, view.forceAllowed = viewClosing, true, true
		view.releaseDeferred = false
		s.clearExpiryLocked(view)
	}
	view.bindingPending = false
	view.pendingEventNode, view.pendingConnection = "", ""
	s.mu.Unlock()
	s.emit(IdeServiceEvent{Kind: "cleanup-failed", ViewID: view.viewID, Message: "resume binding outcome could not be verified"})
	return registerErr
}
