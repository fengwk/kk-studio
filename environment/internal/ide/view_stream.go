package ide

import (
	"context"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

const maxAttachmentTextBytes = 64 * 1024

func (s *Service) openAttachment(ctx context.Context, command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	if command.AttachmentId == nil || !validUUID(command.GetAttachmentId()) {
		return nil, NewError("attachmentId must be a canonical lowercase UUID", "UNAVAILABLE")
	}
	if command.AttachmentText == nil {
		return nil, NewError("attachmentText is required", "UNAVAILABLE")
	}
	text := command.GetAttachmentText()
	if len(text) > maxAttachmentTextBytes || !utf8.ValidString(text) || strings.IndexByte(text, 0) >= 0 {
		return nil, NewError("attachment text is not previewable", "UNAVAILABLE")
	}
	viewID, err := s.requiredViewCommand(command, true)
	if err != nil {
		return nil, err
	}
	defer s.viewLocks.Lock(viewID)()
	view, err := s.requireBound(command, true)
	if err != nil {
		return nil, err
	}
	if !s.bridge.IsConnected(viewID, view.bindingEpoch) {
		if err := s.bridge.WaitForConnection(ctx, viewID); err != nil {
			return nil, err
		}
	}
	if !s.isCurrentOpen(view) {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	result, err := s.bridge.Request(ctx, viewID, BridgeCommand{
		Op: "openAttachment", AttachmentID: command.AttachmentId, AttachmentText: command.AttachmentText,
	}, BridgeRequestOptions{ExpectedEpoch: view.bindingEpoch})
	if err != nil {
		return nil, err
	}
	if !result.OK {
		return nil, NewError(result.MessageOr("attachment could not be opened"), result.Code)
	}
	if !s.isCurrentOpen(view) {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	return viewAck(viewID), nil
}

func (s *Service) collapseMobile(ctx context.Context, command *protocol.IdeCommand) (*protocol.IdeResult, error) {
	viewID, err := s.requiredViewCommand(command, true)
	if err != nil {
		return nil, err
	}
	defer s.viewLocks.Lock(viewID)()
	view, err := s.requireBound(command, true)
	if err != nil {
		return nil, err
	}
	if !s.bridge.IsConnected(viewID, view.bindingEpoch) {
		if err := s.bridge.WaitForConnection(ctx, viewID); err != nil {
			return nil, err
		}
	}
	if !s.isCurrentOpen(view) {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	result, err := s.bridge.Request(ctx, viewID, BridgeCommand{Op: "collapseMobile"}, BridgeRequestOptions{ExpectedEpoch: view.bindingEpoch})
	if err != nil {
		return nil, err
	}
	if !result.OK {
		return nil, NewError(result.MessageOr("mobile layout could not be applied"), result.Code)
	}
	if !s.isCurrentOpen(view) {
		return nil, NewError("view binding changed", "VIEW_GONE")
	}
	return viewAck(viewID), nil
}

func (s *Service) releaseStream(stream *activeIdeStream) {
	stream.once.Do(func() {
		stream.cancel()
		stream.release()
		s.mu.Lock()
		delete(s.activeStreams, stream)
		if view := s.views[stream.viewID]; view != nil && view.bindingEpoch == stream.epoch {
			delete(view.streams, stream)
		}
		last := len(s.activeStreams) == 0
		close(stream.done)
		s.mu.Unlock()
		if last {
			s.scheduleIdleStop()
		}
	})
}

func (s *Service) abortViewStreams(view *viewRecord) {
	s.mu.Lock()
	streams := make([]*activeIdeStream, 0, len(view.streams))
	for stream := range view.streams {
		streams = append(streams, stream)
	}
	s.mu.Unlock()
	for _, stream := range streams {
		stream.cancel()
	}
}

func (s *Service) waitViewStreams(ctx context.Context, view *viewRecord) error {
	s.abortViewStreams(view)
	s.mu.Lock()
	streams := make([]*activeIdeStream, 0, len(view.streams))
	for stream := range view.streams {
		streams = append(streams, stream)
	}
	s.mu.Unlock()
	if len(streams) == 0 {
		return nil
	}
	timer := time.NewTimer(closeOperationTimeout)
	defer timer.Stop()
	for _, stream := range streams {
		select {
		case <-stream.done:
		case <-ctx.Done():
			return ErrCancelled
		case <-timer.C:
			return NewError("ide data streams did not close before the cleanup budget", "CLEANUP_FAILED")
		}
	}
	return nil
}
