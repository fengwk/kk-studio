//go:build linux || darwin

package native

import (
	"context"
	"errors"
	"fmt"
	"syscall"
	"time"
)

func convergeSession(ctx context.Context, sid int, grace time.Duration) error {
	return convergeSessionExcept(ctx, sid, grace, 0)
}

func convergeSessionExcept(ctx context.Context, sid int, grace time.Duration, excludedPID int) error {
	return convergeSessionWithAPI(ctx, sid, grace, excludedPID, nativePOSIXConvergenceAPI())
}

type posixConvergenceAPI struct {
	members       func(int) ([]sessionMember, error)
	allowDetached bool // the members reader fences sampled descendants by start identity
	kill          func(int, syscall.Signal) error
	now           func() time.Time
	wait          func(context.Context, time.Duration) error
}

func nativePOSIXConvergenceAPI() posixConvergenceAPI {
	return posixConvergenceAPI{
		members: sessionMembers,
		kill:    syscall.Kill,
		now:     time.Now,
		wait: func(ctx context.Context, interval time.Duration) error {
			timer := time.NewTimer(interval)
			defer timer.Stop()
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-timer.C:
				return nil
			}
		},
	}
}

func scopeConvergenceBudget(grace time.Duration) time.Duration {
	if grace < 0 {
		grace = 0
	}
	budget := grace + posixForceKillBudget
	if budget < scopeConvergeBudget {
		return scopeConvergeBudget
	}
	return budget
}

func convergeSessionWithAPI(ctx context.Context, sid int, grace time.Duration, excludedPID int, api posixConvergenceAPI) error {
	deadline := api.now().Add(scopeConvergenceBudget(grace))
	started := api.now()
	finalCheck := false
	for {
		members, err := api.members(sid)
		if err != nil {
			return err
		}
		active := selectScopeMembers(members, excludedPID)
		if len(active) == 0 {
			return nil
		}
		if finalCheck {
			return errors.New("process scope did not converge within its deadline")
		}
		active, err = parentsBeforeChildren(active)
		if err != nil {
			return err
		}
		signal := syscall.SIGTERM
		if api.now().Sub(started) >= grace {
			signal = syscall.SIGKILL
		}
		if err := signalScopeMembers(sid, active, signal, api); err != nil {
			return err
		}
		remaining := deadline.Sub(api.now())
		if remaining <= 0 {
			return errors.New("process scope did not converge within its deadline")
		}
		interval, deadlineWait := scopeConvergenceInterval(remaining)
		if err := api.wait(ctx, interval); err != nil {
			return err
		}
		finalCheck = deadlineWait
	}
}

func selectScopeMembers(members []sessionMember, excludedPID int) []sessionMember {
	active := make([]sessionMember, 0, len(members))
	for _, member := range members {
		if member.PID == excludedPID {
			continue
		}
		if member.isLive() {
			active = append(active, member)
		}
	}
	return active
}

func signalScopeMembers(sid int, members []sessionMember, signal syscall.Signal, api posixConvergenceAPI) error {
	for _, member := range members {
		if member.Identity == "" {
			return errors.New("process scope member identity is unknown")
		}
		current, err := api.members(sid)
		if err != nil {
			return err
		}
		verified := false
		for _, item := range current {
			if item.PID == member.PID && item.Identity == member.Identity && (item.Session == sid || api.allowDetached) {
				verified = true
				break
			}
		}
		if !verified {
			continue
		}
		if err := api.kill(member.PID, signal); err != nil && !errors.Is(err, syscall.ESRCH) {
			return fmt.Errorf("cannot signal process scope member: %w", err)
		}
	}
	return nil
}

func scopeConvergenceInterval(remaining time.Duration) (time.Duration, bool) {
	interval := scopePollInterval
	deadlineWait := remaining <= interval
	if deadlineWait {
		interval = remaining
	}
	return interval, deadlineWait
}
