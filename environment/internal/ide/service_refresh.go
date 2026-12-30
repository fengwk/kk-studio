package ide

import (
	"context"
	"log/slog"
	"path/filepath"
	"strings"
	"time"
)

const (
	maxQueuedExplorerRefreshes = 256
	explorerRefreshDebounce    = 100 * time.Millisecond
	explorerRefreshTimeout     = 2 * time.Second
)

type explorerRefreshKey struct {
	viewID    string
	epoch     int64
	directory string
}

// FileChanged queues a bounded, best-effort refresh for managed views containing path.
func (s *Service) FileChanged(path string) {
	if !filepath.IsAbs(path) {
		return
	}
	path = filepath.Clean(path)
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	candidates := make([]explorerRefreshKey, 0, len(s.views))
	for viewID, view := range s.views {
		if view.state == viewOpen && pathWithin(view.directory, path) {
			candidates = append(candidates, explorerRefreshKey{viewID: viewID, epoch: view.bindingEpoch, directory: view.directory})
		}
	}
	s.mu.Unlock()
	for _, key := range candidates {
		if !s.bridge.IsConnected(key.viewID, key.epoch) {
			continue
		}
		s.mu.Lock()
		view := s.views[key.viewID]
		current := !s.closed && view != nil && view.state == viewOpen && view.bindingEpoch == key.epoch && view.directory == key.directory
		if !current {
			s.mu.Unlock()
			continue
		}
		if _, exists := s.refreshPending[key]; exists || len(s.refreshPending) >= maxQueuedExplorerRefreshes {
			s.mu.Unlock()
			continue
		}
		s.refreshPending[key] = struct{}{}
		select {
		case s.refreshQueue <- key:
		default:
			delete(s.refreshPending, key)
		}
		s.mu.Unlock()
	}
}

func pathWithin(directory, path string) bool {
	if directory == "" {
		// A view without a managed root owns no path, so no change can match it.
		return false
	}
	relative, err := filepath.Rel(directory, path)
	if err != nil || filepath.IsAbs(relative) || relative == ".." || strings.HasPrefix(relative, ".."+string(filepath.Separator)) {
		return false
	}
	return true
}

func (s *Service) runExplorerRefreshes() {
	defer s.background.Done()
	for {
		var first explorerRefreshKey
		select {
		case <-s.lifetime.Done():
			return
		case first = <-s.refreshQueue:
		}
		batch := []explorerRefreshKey{first}
		timer := time.NewTimer(explorerRefreshDebounce)
	collect:
		for {
			select {
			case <-s.lifetime.Done():
				timer.Stop()
				return
			case key := <-s.refreshQueue:
				batch = append(batch, key)
			case <-timer.C:
				break collect
			}
		}
		for _, key := range batch {
			s.mu.Lock()
			delete(s.refreshPending, key)
			view := s.views[key.viewID]
			if s.closed || view == nil || view.state != viewOpen || view.bindingEpoch != key.epoch || view.directory != key.directory {
				s.mu.Unlock()
				continue
			}
			s.mu.Unlock()
			ctx, cancel := context.WithTimeout(s.lifetime, explorerRefreshTimeout)
			result, err := s.bridge.Request(ctx, key.viewID, BridgeCommand{Op: "refreshExplorer"}, BridgeRequestOptions{
				ExpectedEpoch: key.epoch, ExpectedDirectory: key.directory,
			})
			cancel()
			if err != nil || !result.OK {
				slog.Debug("managed Explorer refresh was not confirmed", "viewId", key.viewID, "bindingEpoch", key.epoch)
			}
		}
	}
}
