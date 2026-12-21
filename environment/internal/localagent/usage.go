package localagent

import (
	"context"
	"errors"
	"path/filepath"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	skillsLockPoll = 20 * time.Millisecond
	skillsLockWait = 10 * time.Second
)

// acquireAdmissionLock serializes the final journal admission with card skill
// mutations. Capability probes and runtime launches stay outside this lock.
func (s *Service) acquireAdmissionLock(ctx context.Context) (native.DirectoryLock, error) {
	cardRoot := filepath.Dir(s.dir)
	if !filepath.IsAbs(cardRoot) {
		return nil, errors.New("local turn journal is not under an absolute card root")
	}
	deadline := time.Now().Add(skillsLockWait)
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		lock, err := native.AcquireDirectoryLock(cardRoot, native.SkillsLockFileName)
		if err == nil {
			return lock, nil
		}
		if !errors.Is(err, native.ErrDirectoryLockBusy) {
			return nil, err
		}
		if time.Now().After(deadline) {
			return nil, native.ErrDirectoryLockTimeout
		}
		timer := time.NewTimer(skillsLockPoll)
		select {
		case <-ctx.Done():
			timer.Stop()
			return nil, ctx.Err()
		case <-s.stopped:
			timer.Stop()
			return nil, errors.New("local turn service is closing")
		case <-timer.C:
		}
	}
}
