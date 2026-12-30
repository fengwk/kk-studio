package hostmcp

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type testAuthority struct {
	mu      sync.Mutex
	status  AuthorityStatus
	changed chan struct{}
}

func newTestAuthority(ready bool) *testAuthority {
	changed := make(chan struct{})
	return &testAuthority{status: AuthorityStatus{Ready: ready, Epoch: 1, Changed: changed}, changed: changed}
}

func (a *testAuthority) get() AuthorityStatus {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.status
}

func (a *testAuthority) set(ready bool, disconnectedAt time.Time) {
	a.mu.Lock()
	a.setLocked(ready, disconnectedAt, a.status.Epoch)
	a.mu.Unlock()
}

func (a *testAuthority) setEpoch(ready bool, disconnectedAt time.Time, epoch uint64) {
	a.mu.Lock()
	a.setLocked(ready, disconnectedAt, epoch)
	a.mu.Unlock()
}

func (a *testAuthority) setLocked(ready bool, disconnectedAt time.Time, epoch uint64) {
	close(a.changed)
	a.changed = make(chan struct{})
	a.status = AuthorityStatus{Ready: ready, DisconnectedAt: disconnectedAt, Epoch: epoch, Changed: a.changed}
}

type fakeAuthorityClock struct {
	mu      sync.Mutex
	now     time.Time
	timers  []*fakeAuthorityTimer
	created chan struct{}
}

type fakeAuthorityTimer struct {
	clock    *fakeAuthorityClock
	deadline time.Time
	channel  chan time.Time
	stopped  bool
}

func newFakeAuthorityClock(now time.Time) *fakeAuthorityClock {
	return &fakeAuthorityClock{now: now, created: make(chan struct{}, 16)}
}

func (c *fakeAuthorityClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeAuthorityClock) NewTimer(delay time.Duration) authorityTimer {
	c.mu.Lock()
	defer c.mu.Unlock()
	timer := &fakeAuthorityTimer{clock: c, deadline: c.now.Add(delay), channel: make(chan time.Time, 1)}
	c.timers = append(c.timers, timer)
	c.created <- struct{}{}
	if delay <= 0 {
		timer.channel <- c.now
	}
	return timer
}

func (t *fakeAuthorityTimer) C() <-chan time.Time { return t.channel }
func (t *fakeAuthorityTimer) Stop() bool {
	t.clock.mu.Lock()
	defer t.clock.mu.Unlock()
	wasActive := !t.stopped
	t.stopped = true
	return wasActive
}

func (c *fakeAuthorityClock) advance(d time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(d)
	for _, timer := range c.timers {
		if !timer.stopped && !c.now.Before(timer.deadline) {
			timer.stopped = true
			timer.channel <- c.now
		}
	}
	c.mu.Unlock()
}

func TestHandleRequiresConfiguredAuthority(t *testing.T) {
	manager := newTestManager(t)
	t.Cleanup(manager.Close)
	if _, err := manager.Handle(context.Background(), executionipc.Request{Operation: executionipc.MCPList, Args: []string{"local"}}); !errors.Is(err, executionipc.ErrAuthorityUnavailable) {
		t.Fatalf("unguarded MCP dispatch error = %v", err)
	}
}

func TestHandleRejectsDisconnectedOrExpiredAuthority(t *testing.T) {
	manager := newTestManager(t)
	t.Cleanup(manager.Close)
	clock := newFakeAuthorityClock(time.Unix(100, 0))
	manager.clock = clock
	request := executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}}

	manager.SetAuthority(newTestAuthority(false).get)
	if _, err := manager.Handle(context.Background(), request); !errors.Is(err, executionipc.ErrAuthorityUnavailable) {
		t.Fatalf("never-READY authority error = %v", err)
	}
	expired := newTestAuthority(false)
	expired.set(false, clock.Now().Add(-executionipc.AuthorityGracePeriod))
	manager.SetAuthority(expired.get)
	if _, err := manager.Handle(context.Background(), request); !errors.Is(err, executionipc.ErrAuthorityUnavailable) {
		t.Fatalf("expired authority error = %v", err)
	}
}

func TestHandleAllowsNewCallWithinGrace(t *testing.T) {
	server := newMCPHTTPServer(t, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		return textResult("within grace"), nil
	})
	manager := newTestManager(t)
	t.Cleanup(manager.Close)
	clock := newFakeAuthorityClock(time.Unix(150, 0))
	manager.clock = clock
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	authority := newTestAuthority(false)
	authority.set(false, clock.Now().Add(-14*time.Second))
	manager.SetAuthority(authority.get)

	result, err := manager.Handle(context.Background(), executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
	if err != nil {
		t.Fatalf("call within reconnect grace error = %v", err)
	}
	if got := firstText(t, result); got != "within grace" {
		t.Fatalf("call within reconnect grace result = %q", got)
	}
}

func TestHandleReconnectsWithinGrace(t *testing.T) {
	entered := make(chan struct{})
	release := make(chan struct{})
	server := newMCPHTTPServer(t, func(ctx context.Context, _ *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		close(entered)
		select {
		case <-release:
			return textResult("completed"), nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	})
	manager := newTestManager(t)
	t.Cleanup(manager.Close)
	clock := newFakeAuthorityClock(time.Unix(200, 0))
	manager.clock = clock
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	authority := newTestAuthority(true)
	manager.SetAuthority(authority.get)
	resultCh := make(chan json.RawMessage, 1)
	errCh := make(chan error, 1)
	go func() {
		result, err := manager.Handle(context.Background(), executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
		resultCh <- result
		errCh <- err
	}()
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("MCP handler did not start")
	}

	disconnectedAt := clock.Now()
	authority.set(false, disconnectedAt)
	select {
	case <-clock.created:
	case <-time.After(5 * time.Second):
		t.Fatal("authority watcher did not arm the reconnect deadline")
	}
	clock.advance(14 * time.Second)
	authority.set(true, time.Time{})
	close(release)

	select {
	case err := <-errCh:
		if err != nil {
			t.Fatalf("call after reconnect error = %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("MCP call did not finish after reconnect")
	}
	if got := firstText(t, <-resultCh); got != "completed" {
		t.Fatalf("call after reconnect result = %q", got)
	}
}

func TestHandleCancelsInFlightCallWhenLateReconnectCrossesEpoch(t *testing.T) {
	entered := make(chan struct{})
	canceled := make(chan struct{})
	server := newMCPHTTPServer(t, func(ctx context.Context, _ *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		close(entered)
		<-ctx.Done()
		close(canceled)
		return nil, ctx.Err()
	})
	manager := newTestManager(t)
	t.Cleanup(manager.Close)
	clock := newFakeAuthorityClock(time.Unix(400, 0))
	manager.clock = clock
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	authority := newTestAuthority(true)
	watcherBlocked := make(chan struct{})
	releaseWatcher := make(chan struct{})
	var reads atomic.Int32
	manager.SetAuthority(func() AuthorityStatus {
		if reads.Add(1) == 2 {
			close(watcherBlocked)
			<-releaseWatcher
		}
		return authority.get()
	})
	callDone := make(chan struct{})
	go func() {
		_, _ = manager.Handle(context.Background(), executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
		close(callDone)
	}()
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("MCP handler did not start")
	}
	select {
	case <-watcherBlocked:
	case <-time.After(5 * time.Second):
		t.Fatal("authority watcher did not enter delayed observation")
	}
	disconnectedAt := clock.Now()
	authority.set(false, disconnectedAt)
	clock.advance(executionipc.AuthorityGracePeriod)
	// The watcher resumes only after READY is restored in a new post-expiry epoch.
	authority.setEpoch(true, time.Time{}, 2)
	close(releaseWatcher)
	select {
	case <-canceled:
	case <-time.After(5 * time.Second):
		t.Fatal("late READY reconnect did not cancel the previous epoch's MCP call")
	}
	select {
	case <-callDone:
	case <-time.After(5 * time.Second):
		t.Fatal("canceled MCP call did not return")
	}
}

func TestHandleCancelsInFlightCallAtDeadline(t *testing.T) {
	entered := make(chan struct{})
	canceled := make(chan struct{})
	server := newMCPHTTPServer(t, func(ctx context.Context, _ *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		close(entered)
		<-ctx.Done()
		close(canceled)
		return nil, ctx.Err()
	})
	manager := newTestManager(t)
	t.Cleanup(manager.Close)
	clock := newFakeAuthorityClock(time.Unix(300, 0))
	manager.clock = clock
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	authority := newTestAuthority(true)
	manager.SetAuthority(authority.get)
	resultCh := make(chan json.RawMessage, 1)
	go func() {
		result, _ := manager.Handle(context.Background(), executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
		resultCh <- result
	}()
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("MCP handler did not start")
	}

	disconnectedAt := clock.Now()
	authority.set(false, disconnectedAt)
	select {
	case <-clock.created:
	case <-time.After(5 * time.Second):
		t.Fatal("authority watcher did not arm the reconnect deadline")
	}
	clock.advance(executionipc.AuthorityGracePeriod)
	select {
	case <-canceled:
	case <-time.After(5 * time.Second):
		t.Fatal("in-flight MCP handler was not canceled at the deadline")
	}
	select {
	case <-resultCh:
	case <-time.After(5 * time.Second):
		t.Fatal("canceled MCP call did not return")
	}
}
