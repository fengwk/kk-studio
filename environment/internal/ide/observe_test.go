package ide

import "github.com/fengwk/kk-studio/environment/internal/protocol"

func (s *Service) ActiveStreamCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.activeStreams)
}

func (s *Service) GetViewState(viewID string) *protocol.IdeViewSummary {
	if _, err := ValidateViewID(viewID); err != nil {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	view := s.views[viewID]
	if view == nil {
		return nil
	}
	return viewSummary(view)
}
