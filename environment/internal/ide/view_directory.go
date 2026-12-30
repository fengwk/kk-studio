package ide

import (
	"context"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func (s *Service) changeDirectory(ctx context.Context, command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	viewID, err := s.requiredViewCommand(command, true)
	if err != nil {
		return nil, err
	}
	defer s.viewLocks.Lock(viewID)()
	view, err := s.requireBound(command, true)
	if err != nil {
		return nil, err
	}
	directory, err := CanonicalDirectory(command.GetDirectory())
	if err != nil {
		return nil, err
	}
	if !s.bridge.IsConnected(viewID, command.GetBindingEpoch()) {
		connectionCtx, cancel := context.WithTimeout(ctx, s.bridge.commandTimeout)
		err := s.bridge.WaitForConnection(connectionCtx, viewID)
		cancel()
		if err != nil {
			return nil, err
		}
	}
	s.mu.Lock()
	bindingCurrent := s.views[viewID] == view && view.acceptsBindingAccess(command.GetBindingEpoch())
	s.mu.Unlock()
	if !bindingCurrent {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	result, err := s.bridge.Request(ctx, viewID, BridgeCommand{Op: "changeDirectory", Directory: directory}, BridgeRequestOptions{ExpectedDirectory: directory, ExpectedEpoch: command.GetBindingEpoch()})
	if err != nil {
		return nil, err
	}
	if !result.OK {
		return nil, NewError(result.MessageOr("directory change was rejected"), result.Code)
	}
	s.mu.Lock()
	// Browser access can be released after the host committed the switch.
	// Persist the confirmed directory for this view, even if the caller lost access.
	current := s.views[viewID] == view && view.state == viewOpen && view.bindingEpoch == command.GetBindingEpoch()
	s.mu.Unlock()
	if !current || result.Directory != directory {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	if err := s.writeManagedWorkspace(view.workspacePath, directory); err != nil {
		return nil, s.failDirectoryPersistence(view, "managed workspace could not be updated")
	}
	s.mu.Lock()
	if s.views[viewID] != view || view.state != viewOpen || view.bindingEpoch != command.GetBindingEpoch() {
		s.mu.Unlock()
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	_, err = s.commitRevisionLocked()
	var snapshot IdeSnapshot
	admitted := view.acceptsBindingAccess(command.GetBindingEpoch())
	if err == nil {
		view.directory = directory
		snapshot = s.snapshotLocked()
	}
	s.mu.Unlock()
	if err != nil {
		return nil, s.failDirectoryPersistence(view, "directory state could not be committed")
	}
	if !admitted {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	return successSnapshot(snapshot), nil
}

// reconcileDirectoryChange converges service metadata and the managed workspace after a late host confirmation.
func (s *Service) reconcileDirectoryChange(viewID string, epoch int64, operationID, directory string) {
	defer s.viewLocks.Lock(viewID)()
	s.mu.Lock()
	view := s.views[viewID]
	current := view != nil && view.state == viewOpen && view.bindingEpoch == epoch
	s.mu.Unlock()
	if !current || !s.bridge.IsCurrentDirectoryOperation(viewID, epoch, operationID, directory) {
		return
	}
	if err := s.writeManagedWorkspace(view.workspacePath, directory); err != nil {
		s.failDirectoryPersistence(view, "managed workspace could not be updated")
		return
	}
	if !s.bridge.IsCurrentDirectoryOperation(viewID, epoch, operationID, directory) {
		return
	}
	var commitErr error
	s.mu.Lock()
	if s.views[viewID] == view && view.bindingEpoch == epoch && view.state == viewOpen && view.directory != directory {
		_, commitErr = s.commitRevisionLocked()
		if commitErr == nil {
			view.directory = directory
		}
	}
	s.mu.Unlock()
	if commitErr != nil {
		s.failDirectoryPersistence(view, "directory state could not be committed")
	}
}

// A directory persistence failure did not close the native view or authorize discarding it.
func (s *Service) failDirectoryPersistence(view *viewRecord, message string) error {
	return s.cleanupFailed(view, NewError(message, "CLEANUP_FAILED"))
}
