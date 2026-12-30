package ide

import (
	"errors"
	"os"
)

// GuardWorkspaceDeletion excludes new view reservations until release. Even a zero-folder
// view may edit arbitrary files, so require a quiet card, including persisted orphan state.
func (s *Service) GuardWorkspaceDeletion() (func(), bool) {
	s.mu.Lock()
	if !s.workspaceIdle() {
		s.mu.Unlock()
		return nil, false
	}
	return s.mu.Unlock, true
}

func (s *Service) workspaceIdle() bool {
	if s.closed || len(s.views) != 0 || len(s.reservations) != 0 || s.documents == nil || s.crashUnconverged {
		return false
	}
	dirty, err := s.documents.store.ListDirty()
	if err != nil || len(dirty) != 0 {
		return false
	}
	for _, dir := range []string{s.paths.ViewsDir, recoveryDirectory(s.cfg)} {
		info, err := os.Lstat(dir)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil || !info.IsDir() {
			return false
		}
		entries, err := os.ReadDir(dir)
		if err != nil || len(entries) != 0 {
			return false
		}
	}
	return true
}
