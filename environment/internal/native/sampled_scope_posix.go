//go:build linux || darwin

package native

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"time"
)

const detachedSampleInterval = 200 * time.Millisecond

// sampledScope belongs to the native helper, so observations remain available
// when either the command exits or the Daemon's owner pipe closes. The helper
// itself is the still-live leader of the original session and process group.
type sampledScope struct {
	sid      int
	snapshot func() ([]sessionMember, error)
	known    map[int]string // PID -> start identity; never use a PID by itself as an anchor
}

func (s *sampledScope) members(_ int) ([]sessionMember, error) {
	all, err := s.snapshot()
	if err != nil {
		return nil, err
	}
	children := make(map[int][]sessionMember)
	owned := make([]sessionMember, 0, len(s.known)+1)
	helperPresent := false
	for _, p := range all {
		helperPresent = helperPresent || p.PID == s.sid && p.Session == s.sid
		children[p.Parent] = append(children[p.Parent], p)
		// Original process groups remain in the original session. Previously
		// observed processes also remain owned after reparenting or setsid.
		if p.Session == s.sid || (p.Identity != "" && s.known[p.PID] == p.Identity) {
			owned = append(owned, p)
		}
	}
	if !helperPresent {
		return nil, errors.New("process scope snapshot is missing the session leader")
	}
	seen := make(map[int]string, len(owned))
	for i := 0; i < len(owned); i++ {
		p := owned[i]
		if p.Identity == "" {
			return nil, errors.New("process scope member identity is unknown")
		}
		if _, exists := seen[p.PID]; exists {
			continue
		}
		seen[p.PID] = p.Identity
		// A zombie is already stopped and cannot create new descendants.
		if p.isLive() {
			owned = append(owned, children[p.PID]...)
		}
	}
	s.known = seen
	members := make([]sessionMember, 0, len(seen))
	for _, p := range all {
		if _, ok := seen[p.PID]; ok {
			members = append(members, p)
		}
	}
	return members, nil
}

func (s *sampledScope) converge(ctx context.Context, grace time.Duration, api posixConvergenceAPI) error {
	api.members = s.members
	api.allowDetached = true
	return convergeSessionFencedWithAPI(ctx, s.sid, grace, s.sid, nil, api)
}

func helperWaitTrackedCommand(command *exec.Cmd, ownerClosed <-chan struct{}) (error, error) {
	scope := sampledScope{sid: os.Getpid(), snapshot: allProcessMembers}
	ticker := time.NewTicker(detachedSampleInterval)
	defer ticker.Stop()
	commandDone := make(chan error, 1)
	go func() { commandDone <- command.Wait() }()
	return scope.wait(commandDone, ownerClosed, ticker.C, func() error {
		return scope.converge(context.Background(), helperGracePeriod, nativePOSIXConvergenceAPI())
	})
}

func (s *sampledScope) wait(commandDone <-chan error, ownerClosed <-chan struct{}, ticks <-chan time.Time, converge func() error) (waitErr, cleanupErr error) {
	for {
		if _, err := s.members(s.sid); err != nil {
			// A failed observation is not proof of absence; still try to reap
			// the original scope and every previously recorded descendant.
			return nil, errors.Join(err, converge())
		}
		select {
		case waitErr := <-commandDone:
			return waitErr, converge()
		case <-ownerClosed:
			if err := converge(); err != nil {
				return nil, err
			}
			return <-commandDone, nil
		case <-ticks:
		}
	}
}
