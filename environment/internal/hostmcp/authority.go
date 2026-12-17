package hostmcp

import (
	"context"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

// AuthorityStatus is the minimal live authority view required by MCP dispatch. Changed must close
// on each READY/disconnect transition; DisconnectedAt is zero until the first READY connection.
type AuthorityStatus struct {
	Ready          bool
	DisconnectedAt time.Time
	Epoch          uint64
	Changed        <-chan struct{}
}

type authorityClock interface {
	Now() time.Time
	NewTimer(time.Duration) authorityTimer
}

type authorityTimer interface {
	C() <-chan time.Time
	Stop() bool
}

type realAuthorityClock struct{}

func (realAuthorityClock) Now() time.Time { return time.Now() }
func (realAuthorityClock) NewTimer(d time.Duration) authorityTimer {
	return realAuthorityTimer{Timer: time.NewTimer(d)}
}

type realAuthorityTimer struct{ *time.Timer }

func (t realAuthorityTimer) C() <-chan time.Time { return t.Timer.C }

func (m *Manager) authorityContext(parent context.Context) (context.Context, context.CancelFunc, error) {
	m.mu.Lock()
	authority := m.authority
	m.mu.Unlock()
	if authority == nil {
		return nil, nil, executionipc.ErrAuthorityUnavailable
	}
	status := authority()
	if !status.Ready && !m.withinGrace(status) {
		return nil, nil, executionipc.ErrAuthorityUnavailable
	}
	ctx, cancel := context.WithCancel(parent)
	go m.watchAuthority(ctx, cancel, status.Epoch, authority)
	return ctx, cancel, nil
}

func (m *Manager) withinGrace(status AuthorityStatus) bool {
	if status.DisconnectedAt.IsZero() {
		return false
	}
	return m.clock.Now().Before(status.DisconnectedAt.Add(executionipc.AuthorityGracePeriod))
}

// watchAuthority cancels in-flight work at expiry or when a late-observed READY has crossed an
// authority epoch, which proves the reconnect happened after the grace deadline.
func (m *Manager) watchAuthority(ctx context.Context, cancel context.CancelFunc, admittedEpoch uint64, authority func() AuthorityStatus) {
	for {
		status := authority()
		if status.Epoch != admittedEpoch {
			cancel()
			return
		}
		if status.Ready {
			select {
			case <-ctx.Done():
				return
			case <-status.Changed:
				continue
			}
		}
		if status.DisconnectedAt.IsZero() {
			cancel()
			return
		}
		remaining := status.DisconnectedAt.Add(executionipc.AuthorityGracePeriod).Sub(m.clock.Now())
		if remaining <= 0 {
			cancel()
			return
		}
		timer := m.clock.NewTimer(remaining)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-status.Changed:
			timer.Stop()
		case <-timer.C():
			latest := authority()
			if latest.Epoch != admittedEpoch || !latest.Ready && !m.withinGrace(latest) {
				cancel()
				return
			}
		}
	}
}
