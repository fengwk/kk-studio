package ide

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

// Verifies malformed open commands are rejected before process or view registration work.
func TestValidateBeforeReserve(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	result := service.HandleCommand(context.Background(), &protocol.IdeCommand{
		Action: protocol.IdeAction_OPEN_VIEW, BrowserSessionId: stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
		EventNodeId: stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"), ConnectionId: stringPointer("cccccccc-cccc-4ccc-8ccc-cccccccccccc"),
		ClaimId: stringPointer("dddddddd-dddd-4ddd-8ddd-dddddddddddd"), Mode: protocol.IdeOpenMode_CREATE,
		ExpectedBindingEpoch: int64Pointer(0), ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	})
	if result.GetOk() || result.GetMessage() != "viewId is required" || manager.startCalls != 0 || manager.registerCalls != 0 {
		t.Fatalf("result = %v, starts = %d, registrations = %d", result, manager.startCalls, manager.registerCalls)
	}
}

// Verifies service construction validates daemon identity and installs the PTY tracker boundary.
func TestServiceConstructionAndPTYTracker(t *testing.T) {
	if _, err := NewService(config.DaemonConfig{}, nil, nil, ServiceOptions{DaemonInstanceID: "BAD"}); err == nil {
		t.Fatal("invalid daemon identity accepted")
	}
	defaultService, err := NewService(fakeIDEConfig(t.TempDir()), &fakeSupervisor{}, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999"})
	if err != nil {
		t.Fatal(err)
	}
	if defaultService.maxViews != defaultMaxViews || defaultService.recoveryQuota != defaultRecoveryQuota || defaultService.scheduler == nil {
		t.Fatalf("default service configuration: %#v", defaultService)
	}
	if err := defaultService.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	tracker := &fakeDescendantTracker{}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, tracker, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	const hostID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	stream, cancelStream := openTestBridgeStream(t, bridge, opened.GetViewId(), opened.GetWorkspacePath(), hostID)
	defer cancelStream()
	defer stream.Body.Close()
	body, err := json.Marshal(map[string]any{"viewId": opened.GetViewId(), "bindingEpoch": strconv.FormatInt(opened.GetBindingEpoch(), 10), "hostId": hostID, "pid": 123})
	if err != nil {
		t.Fatal(err)
	}
	if status := postBridge(t, bridge, "/bridge/pty", body); status != http.StatusNoContent || tracker.calls != 1 || tracker.pid != 123 || tracker.rootPID != manager.Session().PID {
		t.Fatalf("PTY status=%d tracker=%+v session=%+v", status, tracker, manager.Session())
	}
	if err := manager.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}
	if status := postBridge(t, bridge, "/bridge/pty", body); status != http.StatusInternalServerError {
		t.Fatalf("PTY was accepted without a live process supervisor, status=%d", status)
	}
}

// Verifies concurrent manager stops share one operation and cancelled waiters do not cancel it.
func TestConcurrentManagerStopWaiterCancellation(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{stopGate: make(chan struct{})}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	firstResult := make(chan error, 1)
	go func() { firstResult <- service.stopManager(context.Background()) }()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		manager.mu.Lock()
		started := manager.stopCalls == 1
		manager.mu.Unlock()
		if started {
			break
		}
		time.Sleep(time.Millisecond)
	}
	manager.mu.Lock()
	started := manager.stopCalls == 1
	manager.mu.Unlock()
	if !started {
		t.Fatal("manager stop did not start")
	}
	waitCtx, cancel := context.WithCancel(context.Background())
	cancel()
	if err := service.stopManager(waitCtx); !errors.Is(err, ErrCancelled) {
		t.Fatalf("cancelled waiter error=%v", err)
	}
	close(manager.stopGate)
	if err := <-firstResult; err != nil {
		t.Fatalf("shared manager stop error=%v", err)
	}
	manager.mu.Lock()
	stopCalls := manager.stopCalls
	manager.mu.Unlock()
	if stopCalls != 1 {
		t.Fatalf("manager stops=%d", stopCalls)
	}
}

// Verifies service shutdown aborts active streams and repeated close is convergent.
func TestServiceCloseCancelsStreams(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	if err := service.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		upstream.Release()
		t.Fatal("service shutdown did not cancel stream")
	}
	upstream.Release()
	if err := service.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
	if service.ActiveStreamCount() != 0 || manager.closeCalls != 0 {
		t.Fatalf("streams=%d managed view closes=%d", service.ActiveStreamCount(), manager.closeCalls)
	}
	if result := service.HandleCommand(context.Background(), &protocol.IdeCommand{Action: protocol.IdeAction_LIST_VIEWS}); result.GetCode() != "UNAVAILABLE" {
		t.Fatalf("command after close=%v", result)
	}
	if _, _, err := service.RestoreBackup(context.Background(), opened.GetViewId()); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("restore after close=%v", err)
	}
	if err := service.StopForUpdate(context.Background()); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("update after close=%v", err)
	}
}

// Verifies stream route validation and restore absence do not allocate work or leak service details.
func TestResolveRouteAndRestoreMissing(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	request := transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "//outside"}
	if _, err := service.ResolveView(context.Background(), request); err == nil || service.ActiveStreamCount() != 0 {
		t.Fatalf("unsafe route err=%v streams=%d", err, service.ActiveStreamCount())
	}
	if _, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: 2, Mode: "http", Method: "GET", Path: "/"}); err == nil {
		t.Fatal("stale binding resolved")
	}
	transportRequest := transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: 0, Mode: "http", Method: "GET", Path: "/"}
	if _, err := service.ResolveView(context.Background(), transportRequest); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("invalid epoch error=%v", err)
	}
	transportRequest.BindingEpoch = opened.GetBindingEpoch()
	resolved, err := service.ResolveView(context.Background(), transportRequest)
	if err != nil || resolved.Host != "127.0.0.1" || resolved.Port == 0 {
		t.Fatalf("transport resolve=%+v err=%v", resolved, err)
	}
	resolved.Release()
	if restored, skipped, err := service.RestoreBackup(context.Background(), "22222222-2222-4222-8222-222222222222"); err != nil || restored != 0 || skipped != 0 {
		t.Fatalf("missing restore=(%d,%d) err=%v", restored, skipped, err)
	}
	if _, _, err := service.RestoreBackup(context.Background(), "invalid"); err == nil {
		t.Fatal("invalid recovery view accepted")
	}
	if err := service.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := service.ResolveView(context.Background(), request); err == nil || err.Error() != "IDE service is closed" {
		t.Fatalf("closed resolver error=%v", err)
	}
}

// Verifies every binding identity and daemon fence is enforced before an open-view command.
func TestRequiredViewCommandValidation(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, &fakeDescendantTracker{}, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	cases := []struct {
		name   string
		mutate func(*protocol.IdeCommand)
		want   string
	}{
		{name: "daemon omitted", mutate: func(c *protocol.IdeCommand) { c.ExpectedDaemonInstanceId = nil }, want: "VIEW_GONE"},
		{name: "view omitted", mutate: func(c *protocol.IdeCommand) { c.ViewId = nil }, want: "UNAVAILABLE"},
		{name: "invalid view", mutate: func(c *protocol.IdeCommand) { c.ViewId = stringPointer("bad") }, want: "UNAVAILABLE"},
		{name: "browser omitted", mutate: func(c *protocol.IdeCommand) { c.BrowserSessionId = nil }, want: "UNAVAILABLE"},
		{name: "invalid browser", mutate: func(c *protocol.IdeCommand) { c.BrowserSessionId = stringPointer("BAD") }, want: "UNAVAILABLE"},
		{name: "epoch omitted", mutate: func(c *protocol.IdeCommand) { c.BindingEpoch = nil }, want: "UNAVAILABLE"},
		{name: "epoch nonpositive", mutate: func(c *protocol.IdeCommand) { c.BindingEpoch = int64Pointer(0) }, want: "UNAVAILABLE"},
		{name: "view missing", mutate: func(c *protocol.IdeCommand) { c.ViewId = stringPointer("22222222-2222-4222-8222-222222222222") }, want: "VIEW_GONE"},
		{name: "foreign owner", mutate: func(c *protocol.IdeCommand) {
			c.BrowserSessionId = stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
		}, want: "VIEW_OWNED_BY_OTHER_SESSION"},
		{name: "stale epoch", mutate: func(c *protocol.IdeCommand) { c.BindingEpoch = int64Pointer(opened.GetBindingEpoch() + 1) }, want: "STALE_BINDING"},
		{name: "wrong daemon", mutate: func(c *protocol.IdeCommand) {
			c.ExpectedDaemonInstanceId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
		}, want: "VIEW_GONE"},
	}
	for _, test := range cases {
		t.Run(test.name, func(t *testing.T) {
			command := viewCommandForTest(protocol.IdeAction_COLLAPSE_MOBILE, opened, false)
			test.mutate(command)
			result := service.HandleCommand(context.Background(), command)
			if result.GetCode() != test.want {
				t.Fatalf("result=%v want %q", result, test.want)
			}
		})
	}
	service.mu.Lock()
	record := service.views[opened.GetViewId()]
	record.state = viewClosing
	service.mu.Unlock()
	closing := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_COLLAPSE_MOBILE, opened, false))
	if closing.GetCode() != "BUSY" {
		t.Fatalf("closing view result=%v", closing)
	}
}

// Verifies command validation and safe failure shapes precede any managed side effect.
func TestCommandValidationAndDispatch(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	invalid := []func(*protocol.IdeCommand){
		func(c *protocol.IdeCommand) { c.ExpectedBindingEpoch = nil },
		func(c *protocol.IdeCommand) { c.ExpectedBindingEpoch = int64Pointer(-1) },
		func(c *protocol.IdeCommand) { c.ExpectedBindingEpoch = int64Pointer(1) },
		func(c *protocol.IdeCommand) { c.Mode = protocol.IdeOpenMode(99) },
		func(c *protocol.IdeCommand) { c.ViewId = stringPointer("bad") },
		func(c *protocol.IdeCommand) { c.BrowserSessionId = stringPointer("BAD") },
		func(c *protocol.IdeCommand) { c.EventNodeId = stringPointer("BAD") },
		func(c *protocol.IdeCommand) { c.ConnectionId = stringPointer("BAD") },
		func(c *protocol.IdeCommand) { c.ClaimId = stringPointer("BAD") },
		func(c *protocol.IdeCommand) { c.Directory = stringPointer(" ") },
		func(c *protocol.IdeCommand) {
			c.Directory = stringPointer(strings.Repeat("x", maxCommandTextCharacters+1))
		},
		func(c *protocol.IdeCommand) { c.Directory = stringPointer("/bad\npath") },
	}
	for i, mutate := range invalid {
		command := openCommandForTest("/tmp", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
		mutate(command)
		result := service.HandleCommand(context.Background(), command)
		if result.GetOk() || result.GetRevision() != 0 || len(result.GetViews()) != 0 {
			t.Errorf("invalid case %d result=%v", i, result)
		}
	}
	wrongDaemon := openCommandForTest("/tmp", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	wrongDaemon.ExpectedDaemonInstanceId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
	if result := service.HandleCommand(context.Background(), wrongDaemon); result.GetOk() || result.GetCode() != "VIEW_GONE" {
		t.Fatalf("wrong daemon result=%v", result)
	}
	if manager.startCalls != 0 || manager.registerCalls != 0 {
		t.Fatalf("validation side effects starts=%d register=%d", manager.startCalls, manager.registerCalls)
	}
	if views := service.HandleCommand(context.Background(), &protocol.IdeCommand{Action: protocol.IdeAction_LIST_VIEWS}); !views.GetOk() || views.GetRevision() != 0 {
		t.Fatalf("list views=%v", views)
	}
	if unknown := service.HandleCommand(context.Background(), &protocol.IdeCommand{Action: protocol.IdeAction(99)}); unknown.GetOk() || unknown.GetMessage() != "unknown ide action" {
		t.Fatalf("unknown action=%v", unknown)
	}
	if unknown := service.HandleCommand(context.Background(), nil); unknown.GetOk() || unknown.GetMessage() != "unknown ide action" {
		t.Fatalf("nil action=%v", unknown)
	}
	if service.HasActiveViews() || service.GetViewState("bad") != nil {
		t.Fatal("empty service reports a view")
	}
}

// Verifies an identical claim is replayed once and request drift is rejected.
func TestClaimReplayAndDrift(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	command := openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	first := service.HandleCommand(context.Background(), command)
	second := service.HandleCommand(context.Background(), command)
	if !first.GetOk() || !second.GetOk() || first.GetViewId() != second.GetViewId() || manager.startCalls != 1 || manager.registerCalls != 1 {
		t.Fatalf("first=%v second=%v starts=%d registers=%d", first, second, manager.startCalls, manager.registerCalls)
	}
	drift := openCommandForTest(filepath.Join(root, "different"), command.GetViewId(), command.GetClaimId())
	conflict := service.HandleCommand(context.Background(), drift)
	if conflict.GetOk() || conflict.GetCode() != "CLAIM_CONFLICT" || manager.registerCalls != 1 {
		t.Fatalf("claim drift result=%v registers=%d", conflict, manager.registerCalls)
	}
}

// Verifies a live authority lease blocks refresh and a lease arriving in the admission gap blocks it atomically.
func TestResumeRequiresExpiredBindingAndRechecksLease(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	root := t.TempDir()
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ConnectionId = stringPointer("ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	service.ApplyLease(opened.GetViewId(), uint64(opened.GetBindingEpoch()))
	if result := service.HandleCommand(context.Background(), resume); result.GetCode() != "VIEW_IN_USE" {
		t.Fatalf("resume with active authority=%v", result)
	}

	// The initial check sees an expired lease; a fresh lease arriving in the real await-ready gap
	// must be rechecked under the resume commit lock, before the old request can claim a new epoch.
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	parsed, err := service.parseOpen(resume)
	if err != nil {
		t.Fatal(err)
	}
	service.mu.Lock()
	view := service.views[opened.GetViewId()]
	service.mu.Unlock()
	if _, err := service.admitsResume(parsed, view); err != nil {
		t.Fatalf("expired binding was not resumable: %v", err)
	}
	service.ApplyLease(opened.GetViewId(), uint64(opened.GetBindingEpoch()))
	if _, err := service.beginResume(parsed, view); err == nil {
		t.Fatal("old request admitted after the authority renewed the old binding")
	} else if ideErr, ok := err.(*Error); !ok || ideErr.Code != "VIEW_IN_USE" {
		t.Fatalf("renewed binding admission error=%v", err)
	}
	if view.bindingPending || view.bindingEpoch != opened.GetBindingEpoch() || manager.registerCalls != 1 {
		t.Fatalf("old request changed binding after renewed lease: pending=%v epoch=%d registrations=%d", view.bindingPending, view.bindingEpoch, manager.registerCalls)
	}

	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	if result := service.HandleCommand(context.Background(), resume); !result.GetOk() || result.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("resume after authority expiry=%v", result)
	}
}

// Verifies the current connection can resume during its lease and an old close cannot touch the new binding.
func TestEpochCAS(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	open := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !open.GetOk() {
		t.Fatalf("open reply=%v", open)
	}
	resume := openCommandForTest(root, open.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(open.GetBindingEpoch())
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() <= open.GetBindingEpoch() {
		t.Fatalf("resume reply=%v", resumed)
	}
	oldClose := &protocol.IdeCommand{Action: protocol.IdeAction_CLOSE_VIEW, ViewId: stringPointer(open.GetViewId()), BrowserSessionId: stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"), BindingEpoch: int64Pointer(open.GetBindingEpoch()), Discard: boolPointer(false), ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999")}
	stale := service.HandleCommand(context.Background(), oldClose)
	if stale.GetOk() || stale.GetCode() != "STALE_BINDING" || manager.closeCalls != 0 {
		t.Fatalf("old close=%v closeCalls=%d", stale, manager.closeCalls)
	}
}

func viewCommandForTest(action protocol.IdeAction, opened *protocol.IdeResult, discard bool) *protocol.IdeCommand {
	return &protocol.IdeCommand{Action: action, ViewId: stringPointer(opened.GetViewId()), BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()), Discard: boolPointer(discard), ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999")}
}

func openCommandForTest(directory, viewID, claimID string) *protocol.IdeCommand {
	return &protocol.IdeCommand{Action: protocol.IdeAction_OPEN_VIEW, ViewId: stringPointer(viewID), BrowserSessionId: stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"), EventNodeId: stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"), ConnectionId: stringPointer("cccccccc-cccc-4ccc-8ccc-cccccccccccc"), ClaimId: stringPointer(claimID), Mode: protocol.IdeOpenMode_CREATE, Directory: stringPointer(directory), ExpectedBindingEpoch: int64Pointer(0), ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999")}
}

// Verifies a successful coding write path queues a path-scoped refresh for its managed view.
func TestFileChangedRefreshesMatchingManagedView(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	response, cancelHost := openTestBridgeStream(t, bridge, opened.GetViewId(), opened.GetWorkspacePath(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
	defer cancelHost()
	defer response.Body.Close()
	reader := bufio.NewReader(response.Body)
	// FileChanged receives a resolved path, including on macOS where the temporary directory may be symlinked.
	service.FileChanged(filepath.Join(opened.GetDirectory(), "nested", "changed.txt"))
	line := make(chan string, 1)
	readErr := make(chan error, 1)
	go func() {
		value, err := reader.ReadString('\n')
		if err != nil {
			readErr <- err
			return
		}
		line <- value
	}()
	select {
	case value := <-line:
		var command map[string]any
		if err := json.Unmarshal([]byte(value), &command); err != nil {
			t.Fatal(err)
		}
		if command["op"] != "refreshExplorer" || command["path"] != nil || command["command"] != nil {
			t.Fatalf("refresh command = %#v", command)
		}
	case err := <-readErr:
		t.Fatalf("read refresh command: %v", err)
	case <-time.After(2 * time.Second):
		t.Fatal("matching managed view was not notified")
	}
}

// Verifies refresh matching respects canonical workspace path boundaries.
func TestPathWithin(t *testing.T) {
	if !pathWithin(filepath.Join(string(filepath.Separator), "work", "app"), filepath.Join(string(filepath.Separator), "work", "app", "src", "main.go")) {
		t.Fatal("descendant path did not match workspace")
	}
	for _, path := range []string{
		filepath.Join(string(filepath.Separator), "work", "app-sibling", "main.go"),
		filepath.Join(string(filepath.Separator), "work", "other", "main.go"),
	} {
		if pathWithin(filepath.Join(string(filepath.Separator), "work", "app"), path) {
			t.Errorf("non-descendant path %q matched workspace", path)
		}
	}
}

// Verifies a connected dirty view is snapshotted before expired-mode managed cleanup.
func TestLeaseExpirySnapshotsDirtyView(t *testing.T) {
	if !recoveryDirectorySyncSupported {
		t.Skip("durable recovery publication is unavailable on this platform")
	}
	root := t.TempDir()
	dataDir := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	cfg := config.DaemonConfig{DataDir: dataDir}
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{"inspect": {"clean": false}, "snapshot": {"documents": []map[string]string{{"path": filepath.Join(root, "draft.txt"), "text": "unsaved"}}, "complete": true}})
	defer cancelHost()
	scheduler.Advance(viewLeaseDuration)
	if service.GetViewState(opened.GetViewId()) != nil || manager.closeCalls != 1 {
		t.Fatalf("expiry state=%v closes=%d", service.GetViewState(opened.GetViewId()), manager.closeCalls)
	}
	backup, err := ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
	if err != nil || backup == nil || len(backup.Documents) != 1 || backup.Documents[0].Text != "unsaved" {
		t.Fatalf("expiry backup=%#v err=%v", backup, err)
	}
}

// Verifies an offline view defers expiry, keeps its previous backup and stays explicitly closable.
func TestLeaseExpiryDefersOfflineViewAndKeepsBackup(t *testing.T) {
	root := t.TempDir()
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	events := make(chan IdeServiceEvent, 4)
	manager := &fakeCodeServerManager{}
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler, OnEvent: func(event IdeServiceEvent) { events <- event }})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	sibling := service.HandleCommand(context.Background(), openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if !opened.GetOk() || !sibling.GetOk() {
		t.Fatalf("open replies=%v, %v", opened, sibling)
	}
	oldBackup := RecoveryBackup{ViewID: opened.GetViewId(), BindingEpoch: strconv.FormatInt(opened.GetBindingEpoch(), 10), Directory: root, CreatedAt: "2025-01-01T00:00:00Z", Complete: true, Documents: []RecoveryDocument{{Path: filepath.Join(root, "saved.txt"), Text: "last saved"}}}
	if _, err := WriteRecoveryBackup(cfg, oldBackup, defaultRecoveryQuota); err != nil {
		t.Fatal(err)
	}
	scheduler.Advance(viewLeaseDuration - time.Second)
	service.ApplyLease(sibling.GetViewId(), uint64(sibling.GetBindingEpoch()))
	scheduler.Advance(time.Second)
	// The offline view has no bridge, so it keeps its identity, workspace and previous backup.
	if state := service.GetViewState(opened.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("offline view was not deferred: state=%v", state)
	}
	if state := service.GetViewState(sibling.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("sibling view was affected: %v", state)
	}
	if event := <-events; event.Kind != "expiry-deferred" {
		t.Fatalf("offline expiry event=%+v", event)
	}
	backup, err := ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
	if err != nil || backup == nil || len(backup.Documents) != 1 || backup.Documents[0].Text != "last saved" {
		t.Fatalf("deferred cleanup backup=%#v err=%v", backup, err)
	}
	if manager.closeCalls != 0 {
		t.Fatalf("deferred offline expiry called CloseView %d times", manager.closeCalls)
	}
	// The retained view is still reclaimable through an explicit force close.
	closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true))
	if !closed.GetOk() || service.GetViewState(opened.GetViewId()) != nil {
		t.Fatalf("retry close=%v state=%v", closed, service.GetViewState(opened.GetViewId()))
	}
	backup, err = ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
	if err != nil || backup == nil || backup.Documents[0].Text != "last saved" {
		t.Fatalf("successful cleanup removed backup=%#v err=%v", backup, err)
	}
}

// Verifies only grants for the current view binding renew the view lease.
func TestLeaseRenewalFreshGrant(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{"snapshot": {"documents": []map[string]string{}, "omitted": 0, "complete": true}})
	defer cancelHost()
	scheduler.Advance(300 * time.Second)
	service.ApplyLease(opened.GetViewId(), uint64(opened.GetBindingEpoch()))
	scheduler.Advance(time.Second)
	service.ApplyLease(opened.GetViewId(), uint64(opened.GetBindingEpoch()+1))
	scheduler.Advance(viewLeaseDuration - 2*time.Second)
	if service.GetViewState(opened.GetViewId()) == nil {
		t.Fatal("fresh grant did not renew lease")
	}
	scheduler.Advance(time.Second)
	if service.GetViewState(opened.GetViewId()) != nil {
		t.Fatal("expired view survived beyond its last matching grant")
	}
}

// Verifies an applied grant preserves a view through 599 seconds and closes at 600.
func TestLeaseExpiryBoundary(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{"snapshot": {"documents": []map[string]string{}, "omitted": 0, "complete": true}})
	defer cancelHost()
	service.ApplyLease(opened.GetViewId(), uint64(opened.GetBindingEpoch()))
	scheduler.Advance(599 * time.Second)
	if view := service.GetViewState(opened.GetViewId()); view == nil || view.GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("view at 599s = %v", view)
	}
	scheduler.Advance(time.Second)
	if view := service.GetViewState(opened.GetViewId()); view != nil {
		t.Fatalf("view remains after confirmed clean close: %v", view)
	}
	if manager.closeCalls != 1 {
		t.Fatalf("managed close calls = %d", manager.closeCalls)
	}
}

// Verify owner fencing, capacity accounting, revision publication, and resume reuse.
func TestOwnerCapacityAndRevision(t *testing.T) {
	root := t.TempDir()
	otherDirectory := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler, MaxViews: 1})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() || opened.GetRevision() != 2 {
		t.Fatalf("open=%v", opened)
	}
	duplicate := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	duplicate.BrowserSessionId = stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
	if result := service.HandleCommand(context.Background(), duplicate); result.GetCode() != "VIEW_OWNED_BY_OTHER_SESSION" {
		t.Fatalf("foreign create=%v", result)
	}
	duplicate.BrowserSessionId = stringPointer(opened.GetBrowserSessionId())
	duplicate.ConnectionId = stringPointer("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	if result := service.HandleCommand(context.Background(), duplicate); result.GetCode() != "STALE_BINDING" {
		t.Fatalf("same-owner duplicate create=%v", result)
	}
	capacity := openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "ffffffff-ffff-4fff-8fff-ffffffffffff")
	if result := service.HandleCommand(context.Background(), capacity); result.GetCode() != "IDE_CAPACITY_EXCEEDED" {
		t.Fatalf("capacity result=%v", result)
	}
	foreignResume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	foreignResume.Mode = protocol.IdeOpenMode_RESUME
	foreignResume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	foreignResume.BrowserSessionId = stringPointer("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
	if result := service.HandleCommand(context.Background(), foreignResume); result.GetCode() != "VIEW_OWNED_BY_OTHER_SESSION" {
		t.Fatalf("foreign resume=%v", result)
	}
	changedResume := openCommandForTest(otherDirectory, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	changedResume.Mode = protocol.IdeOpenMode_RESUME
	changedResume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	if result := service.HandleCommand(context.Background(), changedResume); result.GetCode() != "VIEW_IN_USE" {
		t.Fatalf("directory-changing resume=%v", result)
	}
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.ConnectionId = stringPointer("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() <= opened.GetBindingEpoch() || resumed.GetWorkspacePath() != opened.GetWorkspacePath() || resumed.GetRevision() <= opened.GetRevision() {
		t.Fatalf("resume=%v", resumed)
	}
	staleClaim := service.HandleCommand(context.Background(), openCommandForTest(root, opened.GetViewId(), "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if staleClaim.GetCode() != "STALE_BINDING" {
		t.Fatalf("superseded claim=%v", staleClaim)
	}
	staleEpoch := openCommandForTest(root, opened.GetViewId(), "99999999-9999-4999-8999-999999999998")
	staleEpoch.Mode = protocol.IdeOpenMode_RESUME
	staleEpoch.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	if result := service.HandleCommand(context.Background(), staleEpoch); result.GetCode() != "STALE_BINDING" {
		t.Fatalf("stale resume=%v", result)
	}
	beforeProof := service.snapshot().Revision
	service.ApplyLease(resumed.GetViewId(), uint64(resumed.GetBindingEpoch()))
	if service.snapshot().Revision != beforeProof {
		t.Fatal("lease grant changed visible revision")
	}
}

// Verifies revision exhaustion rolls back the workspace before registration side effects.
func TestRevisionExhaustionRollsBackOpen(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	manager := &fakeCodeServerManager{}
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	service.mu.Lock()
	service.revision = math.MaxInt64
	service.mu.Unlock()
	command := openCommandForTest(t.TempDir(), "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	result := service.HandleCommand(context.Background(), command)
	workspace := filepath.Join(IDEPathsFor(cfg).ViewsDir, command.GetViewId()+".code-workspace")
	if result.GetOk() || result.GetCode() != "BUSY" || manager.startCalls != 0 || manager.registerCalls != 0 {
		t.Fatalf("revision failure=%v starts=%d registers=%d", result, manager.startCalls, manager.registerCalls)
	}
	if _, err := os.Stat(workspace); !os.IsNotExist(err) {
		t.Fatalf("workspace survived revision failure: %v", err)
	}
	if service.HasActiveViews() {
		t.Fatal("failed open retained a view reservation")
	}
}

// Verifies revision exhaustion on resume leaves the view schedulable and resumable.
func TestRevisionExhaustionRollsBackResume(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	root := t.TempDir()
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	service.mu.Lock()
	service.revision = math.MaxInt64
	service.mu.Unlock()
	if result := service.HandleCommand(context.Background(), resume); result.GetCode() != "BUSY" {
		t.Fatalf("exhausted resume=%v", result)
	}
	service.mu.Lock()
	view := service.views[opened.GetViewId()]
	pending, scheduled := view.bindingPending, view.expiryTimer != nil
	// A resume commits once to take the new epoch and once to publish it.
	service.revision = math.MaxInt64 - 2
	service.mu.Unlock()
	if pending || !scheduled {
		t.Fatalf("failed resume left the view pending=%v with an expiry timer=%v", pending, scheduled)
	}
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	if retried := service.HandleCommand(context.Background(), resume); !retried.GetOk() {
		t.Fatalf("resume after revision recovery=%v", retried)
	}
}

// Verifies one claim ID cannot concurrently bind different view IDs.
func TestClaimIDSerializesAcrossViewIDs(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	root := t.TempDir()
	claimID := "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
	commands := []*protocol.IdeCommand{
		openCommandForTest(root, "11111111-1111-4111-8111-111111111111", claimID),
		openCommandForTest(root, "22222222-2222-4222-8222-222222222222", claimID),
	}
	start := make(chan struct{})
	results := make(chan *protocol.IdeResult, len(commands))
	for _, command := range commands {
		go func(command *protocol.IdeCommand) {
			<-start
			results <- service.HandleCommand(context.Background(), command)
		}(command)
	}
	close(start)
	var succeeded, conflicted int
	for range commands {
		result := <-results
		switch {
		case result.GetOk():
			succeeded++
		case result.GetCode() == "CLAIM_CONFLICT":
			conflicted++
		default:
			t.Fatalf("claim result=%v", result)
		}
	}
	if succeeded != 1 || conflicted != 1 || len(service.snapshot().Views) != 1 {
		t.Fatalf("success=%d conflicts=%d snapshot=%+v", succeeded, conflicted, service.snapshot())
	}
}

// Verifies bounded claim replay cache refresh and oldest-claim eviction.
func TestClaimCacheRefreshAndEviction(t *testing.T) {
	service := &Service{claims: make(map[string]claimRecord)}
	service.rememberClaimLocked("first", claimRecord{viewID: "first"})
	service.rememberClaimLocked("second", claimRecord{viewID: "second"})
	service.rememberClaimLocked("first", claimRecord{viewID: "refreshed"})
	if len(service.claimOrder) != 2 || service.claimOrder[0] != "second" || service.claimOrder[1] != "first" || service.claims["first"].viewID != "refreshed" {
		t.Fatalf("claim refresh order=%v claims=%v", service.claimOrder, service.claims)
	}
	for index := 0; index < maxCachedClaims; index++ {
		service.rememberClaimLocked(strconv.Itoa(index), claimRecord{viewID: strconv.Itoa(index)})
	}
	if len(service.claimOrder) != maxCachedClaims || len(service.claims) != maxCachedClaims {
		t.Fatalf("claim cache lengths order=%d map=%d", len(service.claimOrder), len(service.claims))
	}
	if _, ok := service.claims["second"]; ok {
		t.Fatal("oldest claim was retained beyond the configured bound")
	}
}

// Verifies rejected or drifted registration is removed only after native cleanup succeeds.
func TestFailedRegistrationConvergence(t *testing.T) {
	for _, test := range []struct {
		name, registerMode string
		closeFailures      int
		wantRetained       bool
	}{
		{name: "epoch drift cleanup succeeds", registerMode: "drift"},
		{name: "closed state cleanup succeeds", registerMode: "closed"},
		{name: "registration and cleanup fail", registerMode: "before-error", closeFailures: 1, wantRetained: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			root := t.TempDir()
			bridge, err := NewBridge()
			if err != nil {
				t.Fatal(err)
			}
			cfg := config.DaemonConfig{DataDir: t.TempDir()}
			manager := &fakeCodeServerManager{registerMode: test.registerMode, closeFailures: test.closeFailures}
			service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
			if err != nil {
				t.Fatal(err)
			}
			defer service.Close(context.Background())
			command := openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
			result := service.HandleCommand(context.Background(), command)
			path := filepath.Join(IDEPathsFor(cfg).ViewsDir, command.GetViewId()+".code-workspace")
			state := service.GetViewState(command.GetViewId())
			if result.GetOk() || result.GetCode() != "CLEANUP_FAILED" {
				t.Fatalf("registration result=%v", result)
			}
			if test.wantRetained {
				if state == nil || state.GetState() != protocol.IdeViewState_CLOSING {
					t.Fatalf("retained state=%v", state)
				}
				if _, err := os.Stat(path); err != nil {
					t.Fatalf("retained workspace missing: %v", err)
				}
			} else {
				if state != nil {
					t.Fatalf("view retained after convergent cleanup: %v", state)
				}
				if _, err := os.Stat(path); !os.IsNotExist(err) {
					t.Fatalf("workspace remains after cleanup: %v", err)
				}
			}
		})
	}
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	manager := &fakeCodeServerManager{startFailure: true}
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	command := openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	result := service.HandleCommand(context.Background(), command)
	path := filepath.Join(IDEPathsFor(cfg).ViewsDir, command.GetViewId()+".code-workspace")
	if result.GetOk() || result.GetCode() != "UNAVAILABLE" || service.GetViewState(command.GetViewId()) != nil {
		t.Fatalf("start failure=%v", result)
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("workspace remains after startup failure: %v", err)
	}
}

// Verifies a manager generation change during registration retains a CLOSING reservation and reports BUSY.
func TestCreateGenerationChangeDuringRegistration(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	stopGate := make(chan struct{})
	var releaseStop sync.Once
	unlockStop := func() { releaseStop.Do(func() { close(stopGate) }) }
	manager := &fakeCodeServerManager{stopGate: stopGate}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, MaxViews: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		unlockStop()
		_ = service.Close(context.Background())
	}()
	manager.registerHook = manager.Crash
	result := service.HandleCommand(context.Background(), openCommandForTest(t.TempDir(), "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if result.GetOk() || result.GetCode() != "BUSY" {
		t.Fatalf("generation drift result=%v", result)
	}
	view := service.GetViewState("11111111-1111-4111-8111-111111111111")
	if view == nil || view.GetState() != protocol.IdeViewState_CLOSING || !service.HasActiveViews() {
		t.Fatalf("generation drift view=%v active=%v", view, service.HasActiveViews())
	}
	service.mu.Lock()
	recovery := service.crashRecovery
	service.mu.Unlock()
	unlockStop()
	if recovery == nil {
		t.Fatal("process exit did not start recovery")
	}
	select {
	case <-recovery:
	case <-time.After(time.Second):
		t.Fatal("process recovery did not finish")
	}
}

// Verifies a generation change during resume keeps the prior binding CLOSING until recovery converges.
func TestResumeGenerationChangeDuringRegistration(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	stopGate := make(chan struct{})
	var releaseStop sync.Once
	unlockStop := func() { releaseStop.Do(func() { close(stopGate) }) }
	manager := &fakeCodeServerManager{stopGate: stopGate}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		unlockStop()
		_ = service.Close(context.Background())
	}()
	root := t.TempDir()
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	manager.registerHook = manager.Crash
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	result := service.HandleCommand(context.Background(), resume)
	if result.GetOk() || result.GetCode() != "BUSY" {
		t.Fatalf("generation drift resume=%v", result)
	}
	view := service.GetViewState(opened.GetViewId())
	if view == nil || view.GetState() != protocol.IdeViewState_CLOSING || view.GetBindingEpoch() != opened.GetBindingEpoch() {
		t.Fatalf("generation drift published a new binding: %v", view)
	}
	service.mu.Lock()
	recovery := service.crashRecovery
	service.mu.Unlock()
	unlockStop()
	if recovery == nil {
		t.Fatal("process exit did not start recovery")
	}
	select {
	case <-recovery:
	case <-time.After(time.Second):
		t.Fatal("process recovery did not finish")
	}
}

// Verifies resume reconciles lost management results from the authoritative registry.
func TestResumeRegistrationReconciliation(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	manager, service := f.manager, f.service
	manager.mu.Lock()
	manager.registerMode = "after-error"
	manager.mu.Unlock()
	// Observe each registration outcome before the independent expiry callback runs.
	f.clock.advanceTime(viewLeaseDuration)
	newBinding := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	newBinding.Mode = protocol.IdeOpenMode_RESUME
	newBinding.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	adopted := service.HandleCommand(context.Background(), newBinding)
	if !adopted.GetOk() || adopted.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("new registry epoch not adopted: %v", adopted)
	}
	manager.mu.Lock()
	manager.registerMode = "before-error"
	manager.listError = false
	manager.mu.Unlock()
	f.clock.advanceTime(viewLeaseDuration)
	oldStillBound := openCommandForTest(root, opened.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	oldStillBound.Mode = protocol.IdeOpenMode_RESUME
	oldStillBound.ExpectedBindingEpoch = int64Pointer(adopted.GetBindingEpoch())
	result := service.HandleCommand(context.Background(), oldStillBound)
	state := service.GetViewState(opened.GetViewId())
	if result.GetOk() || result.GetCode() != "CLEANUP_FAILED" || state.GetState() != protocol.IdeViewState_OPEN || state.GetBindingEpoch() != adopted.GetBindingEpoch() {
		t.Fatalf("old registry epoch was not retained: result=%v state=%v", result, state)
	}
	manager.mu.Lock()
	manager.listError = true
	manager.mu.Unlock()
	unproven := openCommandForTest(root, opened.GetViewId(), "99999999-9999-4999-8999-999999999998")
	unproven.Mode = protocol.IdeOpenMode_RESUME
	unproven.ExpectedBindingEpoch = int64Pointer(adopted.GetBindingEpoch())
	if result := service.HandleCommand(context.Background(), unproven); result.GetOk() || result.GetCode() != "CLEANUP_FAILED" || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_CLOSING {
		t.Fatalf("unverified resume result=%v state=%v", result, service.GetViewState(opened.GetViewId()))
	}
}

// Verifies a blocked resume does not block another command's canonical view snapshot.
func TestSnapshotDuringBlockedResume(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	root := t.TempDir()
	first := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	second := service.HandleCommand(context.Background(), openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if !first.GetOk() || !second.GetOk() {
		t.Fatalf("opens first=%v second=%v", first, second)
	}
	before := service.snapshot().Revision
	registerEntered := make(chan struct{})
	registerRelease := make(chan struct{})
	var releaseRegistration sync.Once
	unlockRegistration := func() { releaseRegistration.Do(func() { close(registerRelease) }) }
	defer unlockRegistration()
	manager.registerHook = func() {
		close(registerEntered)
		<-registerRelease
	}
	expireBindingAuthorityForResume(t, service, first.GetViewId())
	resume := openCommandForTest(root, first.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(first.GetBindingEpoch())
	resumeResult := make(chan *protocol.IdeResult, 1)
	go func() { resumeResult <- service.HandleCommand(context.Background(), resume) }()
	select {
	case <-registerEntered:
	case <-time.After(time.Second):
		t.Fatal("resume registration did not block")
	}
	snapshot := service.HandleCommand(context.Background(), &protocol.IdeCommand{
		Action: protocol.IdeAction_LIST_VIEWS, ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	})
	if !snapshot.GetOk() || snapshot.GetRevision() != before+1 || len(snapshot.GetViews()) != 2 || snapshot.GetViews()[0].GetBindingEpoch() != first.GetBindingEpoch() || snapshot.GetViews()[0].GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("snapshot during resume=%v, revision before=%d", snapshot, before)
	}
	unlockRegistration()
	select {
	case result := <-resumeResult:
		if !result.GetOk() || result.GetRevision() <= before {
			t.Fatalf("resume result=%v revision before=%d", result, before)
		}
	case <-time.After(time.Second):
		t.Fatal("resume did not finish after registration release")
	}
}

// Verifies failed native cleanup retains the CLOSING view and explicit retry removes it.
func TestRetryCloseAfterManagerCleanupFailure(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{closeFailures: 1}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHost(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root)
	defer cancelHost()
	closeCommand := viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false)
	failed := service.HandleCommand(context.Background(), closeCommand)
	if failed.GetOk() || failed.GetCode() != "CLEANUP_FAILED" {
		t.Fatalf("close failure=%v", failed)
	}
	if state := service.GetViewState(opened.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_CLOSING {
		t.Fatalf("failed cleanup state=%v", state)
	}
	closeCommand.Discard = boolPointer(true)
	retried := service.HandleCommand(context.Background(), closeCommand)
	if !retried.GetOk() || service.GetViewState(opened.GetViewId()) != nil || manager.closeCalls != 2 {
		t.Fatalf("retry=%v state=%v closeCalls=%d", retried, service.GetViewState(opened.GetViewId()), manager.closeCalls)
	}
}

// Verifies idle code-server stop is armed only after a complete last-view close.
func TestIdleStopBoundary(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	events := make(chan IdeServiceEvent, 2)
	manager := &fakeCodeServerManager{stopFailures: 1}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler, OnEvent: func(event IdeServiceEvent) { events <- event }})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	service.idleTimerFired()
	if manager.stopCalls != 0 || service.idleTimer != nil {
		t.Fatalf("idle stop was armed with an open view: stops=%d timer=%v", manager.stopCalls, service.idleTimer)
	}
	_, cancelHost := startBridgeReplyHost(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root)
	defer cancelHost()
	closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if !closed.GetOk() {
		t.Fatalf("close reply=%v", closed)
	}
	scheduler.Advance(59 * time.Second)
	if manager.stopCalls != 0 {
		t.Fatalf("manager stopped at 59s: %d", manager.stopCalls)
	}
	scheduler.Advance(time.Second)
	if manager.stopCalls != 1 {
		t.Fatalf("manager stops at 60s = %d", manager.stopCalls)
	}
	select {
	case event := <-events:
		if event.Kind != "idle-stop-failed" {
			t.Fatalf("idle stop event=%+v", event)
		}
	default:
		t.Fatal("idle stop failure was not reported")
	}
	scheduler.Advance(idleStopDuration)
	if manager.stopCalls != 2 {
		t.Fatalf("idle stop did not retry: %d", manager.stopCalls)
	}
}

// Verifies an active stream prevents idle stop until release and the idle timer is armed once.
func TestIdleStopWaitsForFinalStreamRelease(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, Scheduler: scheduler,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHost(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root)
	defer cancelHost()
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{
		ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/",
	})
	if err != nil {
		t.Fatal(err)
	}
	closeResult := make(chan *protocol.IdeResult, 1)
	go func() {
		closeResult <- service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	}()
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		upstream.Release()
		t.Fatal("view close did not invalidate its stream")
	}
	scheduler.Advance(2 * idleStopDuration)
	if manager.stopCalls != 0 || service.ActiveStreamCount() != 1 {
		upstream.Release()
		t.Fatalf("idle stopped before stream release: stops=%d streams=%d", manager.stopCalls, service.ActiveStreamCount())
	}
	upstream.Release()
	select {
	case result := <-closeResult:
		if !result.GetOk() {
			t.Fatalf("close result=%v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("close did not finish after stream release")
	}
	service.mu.Lock()
	timerArmed := service.idleTimer != nil
	service.mu.Unlock()
	if !timerArmed {
		t.Fatal("idle timer was not armed after final stream release and close")
	}
	scheduler.Advance(idleStopDuration)
	if manager.stopCalls != 1 {
		t.Fatalf("idle stop calls=%d want=1", manager.stopCalls)
	}
}

// Verifies update admission is blocked by views and streams, then stops the empty manager.
func TestUpdateAdmission(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() || service.CanStartUpdate() {
		t.Fatalf("open=%v update admitted=%v", opened, service.CanStartUpdate())
	}
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	upstream.Release()
	_, cancelHost := startBridgeReplyHost(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root)
	defer cancelHost()
	closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if !closed.GetOk() || !service.CanStartUpdate() {
		t.Fatalf("close=%v update admitted=%v", closed, service.CanStartUpdate())
	}
	if err := service.StopForUpdate(context.Background()); err != nil || manager.stopCalls != 1 {
		t.Fatalf("stop for update err=%v stopCalls=%d", err, manager.stopCalls)
	}
}

// Verifies process exit releases live state without removing the descriptor used by draft recovery.
func TestProcessExitConvergence(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	manager.Crash()
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		t.Fatal("process exit did not cancel the old view stream")
	}
	upstream.Release()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := service.awaitReady(ctx); err != nil {
		t.Fatalf("crash cleanup did not converge: %v", err)
	}
	if service.GetViewState(opened.GetViewId()) != nil || service.ActiveStreamCount() != 0 {
		t.Fatalf("view=%v streams=%d", service.GetViewState(opened.GetViewId()), service.ActiveStreamCount())
	}
	canonical, err := CanonicalDirectory(root)
	if err != nil {
		t.Fatal(err)
	}
	assertWorkspaceFolder(t, filepath.Join(service.paths.ViewsDir, opened.GetViewId()+".code-workspace"), canonical)
}

// Verifies an unproven crash retains capacity until a later convergent stop succeeds.
func TestUnprovenCrashCleanup(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{stopFailures: 2, stopStarted: make(chan struct{}), stopGate: make(chan struct{}), stopDone: make(chan struct{})}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, MaxViews: 1})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	released := false
	releaseStop := func() {
		if !released {
			released = true
			close(manager.stopGate)
		}
	}
	defer releaseStop()
	openCtx, cancelOpen := context.WithTimeout(context.Background(), 10*time.Second)
	opened := service.HandleCommand(openCtx, openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	cancelOpen()
	if !opened.GetOk() {
		t.Fatalf("phase=initial-open: reply=%v", opened)
	}
	manager.Crash()
	select {
	case <-manager.stopStarted:
	case <-time.After(60 * time.Second):
		t.Fatal("phase=crash-recovery-manager-stop-start: fake manager Stop was not entered")
	}
	// Stop is gated so crashRecovery cannot be cleared before it is captured; a settled
	// recovery reads as a nil channel, which would never signal and stall the wait below.
	service.mu.Lock()
	recovery := service.crashRecovery
	service.mu.Unlock()
	if recovery == nil {
		t.Fatal("phase=crash-recovery-registration: recovery settled before the manager stop returned")
	}
	releaseStop()
	select {
	case <-manager.stopDone:
	case <-time.After(60 * time.Second):
		t.Fatal("phase=crash-recovery-manager-stop-return: fake manager Stop did not return")
	}
	select {
	case <-recovery:
	case <-time.After(60 * time.Second):
		t.Fatal("phase=crash-recovery-post-stop-settlement: recovery did not settle after manager Stop returned")
	}
	if state := service.GetViewState(opened.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_CLOSING {
		t.Fatalf("phase=unproven-cleanup-state: state=%v", state)
	}
	replacement := openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	blockedCtx, cancelBlocked := context.WithTimeout(context.Background(), 10*time.Second)
	blocked := service.HandleCommand(blockedCtx, replacement)
	cancelBlocked()
	if blocked.GetOk() || blocked.GetCode() != "CLEANUP_FAILED" || service.GetViewState(opened.GetViewId()) == nil || service.GetViewState(replacement.GetViewId()) != nil {
		t.Fatalf("phase=capacity-retained-during-unproven-cleanup: replacement=%v old=%v new=%v", blocked, service.GetViewState(opened.GetViewId()), service.GetViewState(replacement.GetViewId()))
	}
	convergedCtx, cancelConverged := context.WithTimeout(context.Background(), 10*time.Second)
	result := service.HandleCommand(convergedCtx, replacement)
	cancelConverged()
	if !result.GetOk() || service.GetViewState(opened.GetViewId()) != nil || service.GetViewState(replacement.GetViewId()) == nil {
		t.Fatalf("phase=capacity-restored-after-convergence: replacement=%v old=%v", result, service.GetViewState(opened.GetViewId()))
	}
}

// Verifies a view rebind cancels the transport-facing stream context and release stays idempotent.
func TestViewRebindCancelsStreamContext(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() {
		t.Fatalf("resume reply=%v", resumed)
	}
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		t.Fatal("stream context was not cancelled by resume")
	}
	upstream.Release()
	if count := service.ActiveStreamCount(); count != 0 {
		t.Fatalf("active streams after release=%d", count)
	}
	plainUpstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: resumed.GetViewId(), BindingEpoch: resumed.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	plainUpstream.Release()
}

func startBridgeReplyHost(t *testing.T, bridge *Bridge, workspace, viewID, directory string) (*http.Response, context.CancelFunc) {
	return startBridgeReplyHostWith(t, bridge, workspace, viewID, directory, nil)
}

func startBridgeReplyHostWith(t *testing.T, bridge *Bridge, workspace, viewID, directory string, overrides map[string]map[string]any) (*http.Response, context.CancelFunc) {
	t.Helper()
	folder := ""
	if directory != "" {
		canonicalDirectory, err := CanonicalDirectory(directory)
		if err != nil {
			t.Fatal(err)
		}
		folder = canonicalDirectory
	}
	ctx, cancel := context.WithCancel(context.Background())
	const hostID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	response, reader := openManualBridgeStream(t, ctx, bridge, workspace, hostID, folder)
	bridge.mu.Lock()
	view := bridge.views[viewID]
	epoch := int64(0)
	if view != nil {
		epoch = view.epoch
	}
	bridge.mu.Unlock()
	if _, err := reader.ReadString('\n'); err != nil {
		cancel()
		response.Body.Close()
		t.Fatal(err)
	}
	go func() {
		decoder := json.NewDecoder(reader)
		for {
			var command struct {
				ID string `json:"id"`
				Op string `json:"op"`
			}
			if err := decoder.Decode(&command); err != nil {
				return
			}
			result := map[string]any{"id": command.ID, "viewId": viewID, "bindingEpoch": strconv.FormatInt(epoch, 10), "hostId": hostID, "ok": true}
			if command.Op == "inspect" {
				result["clean"] = true
			}
			for key, value := range overrides[command.Op] {
				result[key] = value
			}
			body, err := json.Marshal(result)
			if err != nil {
				return
			}
			request, err := http.NewRequest(http.MethodPost, bridge.URL+"/bridge/result", strings.NewReader(string(body)))
			if err != nil {
				return
			}
			request.Header.Set("Authorization", "Bearer "+bridge.Secret)
			request.Header.Set("Content-Type", "application/json")
			posted, err := http.DefaultClient.Do(request)
			if err != nil {
				return
			}
			_ = posted.Body.Close()
		}
	}()
	return response, cancel
}

// Verifies create and resume assign the confirmed directory and binding to the bridge.
func TestBridgeDirectoryBindingOnCreateAndResume(t *testing.T) {
	root, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("create reply=%v", opened)
	}
	assertBinding := func(result *protocol.IdeResult) {
		t.Helper()
		bridge.mu.Lock()
		binding := bridge.views[result.GetViewId()]
		valid := binding != nil && binding.workspacePath == result.GetWorkspacePath() && binding.epoch == result.GetBindingEpoch() && binding.directory == root
		bridge.mu.Unlock()
		if !valid {
			t.Fatalf("bridge binding for %s does not match create/resume result %v", result.GetViewId(), result)
		}
	}
	assertBinding(opened)
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("resume reply=%v", resumed)
	}
	assertBinding(resumed)
}

// Verifies a directory request waits for its binding's bridge stream before sending the command.
func TestChangeDirectoryWaitsForBridgeConnection(t *testing.T) {
	root, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	next := filepath.Join(root, "next")
	if err := os.Mkdir(next, 0o700); err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	command := viewCommandForTest(protocol.IdeAction_CHANGE_DIRECTORY, opened, false)
	command.Directory = stringPointer(next)
	commandCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	resultChannel := make(chan *protocol.IdeResult, 1)
	go func() { resultChannel <- service.HandleCommand(commandCtx, command) }()

	waitDeadline := time.Now().Add(time.Second)
	for {
		bridge.mu.Lock()
		waiting := len(bridge.waiters[opened.GetViewId()]) > 0
		bridge.mu.Unlock()
		if waiting {
			break
		}
		if time.Now().After(waitDeadline) {
			t.Fatal("directory request did not wait for the bridge connection")
		}
		time.Sleep(time.Millisecond)
	}
	select {
	case result := <-resultChannel:
		t.Fatalf("directory request returned before the bridge connected: %v", result)
	default:
	}

	streamCtx, stopStream := context.WithCancel(context.Background())
	defer stopStream()
	stream, reader := openManualBridgeStream(t, streamCtx, bridge, opened.GetWorkspacePath(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", root)
	defer stream.Body.Close()
	if _, err := reader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	var nativeCommand struct {
		Op        string `json:"op"`
		Directory string `json:"directory"`
	}
	if err := json.NewDecoder(reader).Decode(&nativeCommand); err != nil {
		t.Fatal(err)
	}
	if nativeCommand.Op != "changeDirectory" || nativeCommand.Directory != next {
		t.Fatalf("native directory command=%+v", nativeCommand)
	}
	replacement, replacementReader := openManualBridgeStream(t, streamCtx, bridge, opened.GetWorkspacePath(), "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", next)
	defer replacement.Body.Close()
	if _, err := replacementReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	select {
	case result := <-resultChannel:
		if !result.GetOk() || len(result.GetViews()) != 1 || result.GetViews()[0].GetDirectory() != next {
			t.Fatalf("directory change result=%v", result)
		}
	case <-commandCtx.Done():
		t.Fatalf("directory request did not complete before its deadline: %v", commandCtx.Err())
	}
	assertWorkspaceFolder(t, opened.GetWorkspacePath(), next)
}

// Verifies cancellation stops waiting but a same-epoch target host still reconciles all directory state.
func TestCancelledChangeDirectoryReconcilesOnReplacementHost(t *testing.T) {
	root, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	next := filepath.Join(root, "next")
	if err := os.Mkdir(next, 0o700); err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	oldStream, oldReader := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", root)
	defer oldStream.Body.Close()
	if _, err := oldReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	command := &protocol.IdeCommand{Action: protocol.IdeAction_CHANGE_DIRECTORY, ViewId: stringPointer(opened.GetViewId()), BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()), Directory: stringPointer(next), ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999")}
	commandCtx, cancelCommand := context.WithCancel(context.Background())
	resultChannel := make(chan *protocol.IdeResult, 1)
	go func() { resultChannel <- service.HandleCommand(commandCtx, command) }()
	var nativeCommand struct {
		ID        string `json:"id"`
		Op        string `json:"op"`
		Directory string `json:"directory"`
	}
	if err := json.NewDecoder(oldReader).Decode(&nativeCommand); err != nil {
		t.Fatal(err)
	}
	if nativeCommand.Op != "changeDirectory" || nativeCommand.Directory != next {
		t.Fatalf("native directory command=%+v", nativeCommand)
	}
	cancelCommand()
	defer cancelCommand()
	select {
	case result := <-resultChannel:
		if result.GetOk() || result.GetCode() != "OUTCOME_UNKNOWN" {
			t.Fatalf("cancelled directory reply=%v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("cancelled directory request did not stop waiting")
	}
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	assertResumeBusy := func() {
		t.Helper()
		if reply := service.HandleCommand(ctx, resume); reply.GetOk() || reply.GetCode() != "BUSY" {
			t.Fatalf("resume during directory transition=%v", reply)
		}
	}
	assertResumeBusy() // Rebinding would discard the pending transition.
	confirmed := make(chan func(), 1)
	bridge.OnDirectoryReconciled(func(viewID string, epoch int64, operationID, directory string) {
		confirmed <- func() { service.reconcileDirectoryChange(viewID, epoch, operationID, directory) }
	})
	newStream, newReader := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", next)
	defer newStream.Body.Close()
	if _, err := newReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	select {
	case reconcile := <-confirmed:
		assertResumeBusy() // Bridge has confirmed, but service metadata is not yet committed.
		reconcile()
	case <-time.After(time.Second):
		t.Fatal("missing late directory confirmation")
	}
	bridge.mu.Lock()
	binding := bridge.views[opened.GetViewId()]
	confirmedByTarget := binding != nil && binding.directory == next && binding.hostID == "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb" && binding.stream != nil
	bridge.mu.Unlock()
	if !confirmedByTarget {
		t.Fatal("directory change reassigned the bridge instead of retaining the confirming replacement host")
	}
	workspaceBytes, err := os.ReadFile(opened.GetWorkspacePath())
	var workspace struct {
		Folders []struct {
			Path string `json:"path"`
		} `json:"folders"`
	}
	if err == nil {
		err = json.Unmarshal(workspaceBytes, &workspace)
	}
	if err != nil || len(workspace.Folders) != 1 || workspace.Folders[0].Path != next {
		t.Fatalf("workspace=%q err=%v", workspaceBytes, err)
	}
	resume.Directory = stringPointer(next)
	if reply := service.HandleCommand(ctx, resume); !reply.GetOk() || reply.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("resume after directory reconciliation=%v", reply)
	}
}

// Verifies a paused older reconciliation cannot overwrite a newer confirmed directory operation.
func TestLateDirectoryReconciliationCannotOverwriteNewerOperation(t *testing.T) {
	root, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	directoryB := filepath.Join(root, "B")
	directoryC := filepath.Join(root, "C")
	for _, directory := range []string{directoryB, directoryC} {
		if err := os.Mkdir(directory, 0o700); err != nil {
			t.Fatal(err)
		}
		canonical, err := CanonicalDirectory(directory)
		if err != nil || canonical != directory {
			t.Fatalf("directory fixture is not canonical: %q canonical=%q err=%v", directory, canonical, err)
		}
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	oldStream, oldReader := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", root)
	defer oldStream.Body.Close()
	if _, err := oldReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	commandFor := func(directory string) *protocol.IdeCommand {
		return &protocol.IdeCommand{Action: protocol.IdeAction_CHANGE_DIRECTORY, ViewId: stringPointer(opened.GetViewId()), BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()), Directory: stringPointer(directory), ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999")}
	}
	commandCtx, cancelCommand := context.WithCancel(context.Background())
	defer cancelCommand()
	bResult := make(chan *protocol.IdeResult, 1)
	go func() { bResult <- service.HandleCommand(commandCtx, commandFor(directoryB)) }()
	var nativeCommand struct {
		ID        string `json:"id"`
		Op        string `json:"op"`
		Directory string `json:"directory"`
	}
	if err := json.NewDecoder(oldReader).Decode(&nativeCommand); err != nil {
		t.Fatal(err)
	}
	if nativeCommand.Op != "changeDirectory" || nativeCommand.Directory != directoryB {
		t.Fatalf("native directory command=%+v", nativeCommand)
	}
	cancelCommand()
	select {
	case result := <-bResult:
		if result.GetOk() || result.GetCode() != "OUTCOME_UNKNOWN" {
			t.Fatalf("cancelled B directory result=%v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("cancelled B directory request did not stop waiting")
	}

	callbackStarted := make(chan struct{})
	releaseCallback := make(chan struct{})
	callbackFinished := make(chan struct{})
	var releaseOnce sync.Once
	release := func() { releaseOnce.Do(func() { close(releaseCallback) }) }
	defer release()
	bridge.OnDirectoryReconciled(func(viewID string, epoch int64, operationID, directory string) {
		if directory == directoryB {
			close(callbackStarted)
			<-releaseCallback
		}
		service.reconcileDirectoryChange(viewID, epoch, operationID, directory)
		if directory == directoryB {
			close(callbackFinished)
		}
	})
	streamB, readerB := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", directoryB)
	defer streamB.Body.Close()
	if _, err := readerB.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	select {
	case <-callbackStarted:
	case <-time.After(time.Second):
		t.Fatal("late B reconciliation callback did not pause")
	}

	cContext, cancelC := context.WithCancel(context.Background())
	defer cancelC()
	cResult := make(chan *protocol.IdeResult, 1)
	go func() { cResult <- service.HandleCommand(cContext, commandFor(directoryC)) }()
	var cCommand struct {
		Op        string `json:"op"`
		Directory string `json:"directory"`
	}
	if err := json.NewDecoder(readerB).Decode(&cCommand); err != nil {
		t.Fatal(err)
	}
	if cCommand.Op != "changeDirectory" || cCommand.Directory != directoryC {
		t.Fatalf("native C directory command=%+v", cCommand)
	}
	streamC, readerC := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "cccccccc-cccc-4ccc-8ccc-cccccccccccc", directoryC)
	defer streamC.Body.Close()
	if _, err := readerC.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	select {
	case result := <-cResult:
		if !result.GetOk() || len(result.GetViews()) != 1 || result.GetViews()[0].GetDirectory() != directoryC {
			t.Fatalf("confirmed C directory result=%v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("C directory operation did not complete")
	}
	assertDirectoryC := func() {
		t.Helper()
		service.mu.Lock()
		serviceDirectory := service.views[opened.GetViewId()].directory
		service.mu.Unlock()
		bridge.mu.Lock()
		bridgeDirectory := bridge.views[opened.GetViewId()].directory
		bridge.mu.Unlock()
		data, err := os.ReadFile(opened.GetWorkspacePath())
		var workspace struct {
			Folders []struct {
				Path string `json:"path"`
			} `json:"folders"`
		}
		if err == nil {
			err = json.Unmarshal(data, &workspace)
		}
		if serviceDirectory != directoryC || bridgeDirectory != directoryC || err != nil || len(workspace.Folders) != 1 || workspace.Folders[0].Path != directoryC {
			t.Fatalf("directory state service=%q bridge=%q workspace=%q err=%v", serviceDirectory, bridgeDirectory, data, err)
		}
	}
	assertDirectoryC()
	release()
	select {
	case <-callbackFinished:
	case <-time.After(time.Second):
		t.Fatal("paused B reconciliation callback did not finish")
	}
	assertDirectoryC()
}

// Verifies a revision commit failure preserves the view in explicit cleanup state instead of reporting reconciliation success.
func TestDirectoryReconciliationRevisionFailureMarksCleanupFailed(t *testing.T) {
	root, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(root, "target")
	if err := os.Mkdir(target, 0o700); err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	const operationID = "late-directory-operation"
	bridge.mu.Lock()
	binding := bridge.views[opened.GetViewId()]
	binding.directory = target
	binding.latestDirectoryOpID = operationID
	bridge.mu.Unlock()
	service.mu.Lock()
	service.revision = math.MaxInt64
	service.mu.Unlock()

	service.reconcileDirectoryChange(opened.GetViewId(), opened.GetBindingEpoch(), operationID, target)

	service.mu.Lock()
	view := service.views[opened.GetViewId()]
	serviceDirectory, state, cleanupFailed := view.directory, view.state, view.cleanupFailed
	service.mu.Unlock()
	workspaceBytes, err := os.ReadFile(opened.GetWorkspacePath())
	var workspace struct {
		Folders []struct {
			Path string `json:"path"`
		} `json:"folders"`
	}
	if err == nil {
		err = json.Unmarshal(workspaceBytes, &workspace)
	}
	if serviceDirectory != root || state != viewClosing || !cleanupFailed || err != nil || len(workspace.Folders) != 1 || workspace.Folders[0].Path != target {
		t.Fatalf("revision failure service=%q state=%v cleanupFailed=%v workspace=%q err=%v", serviceDirectory, state, cleanupFailed, workspaceBytes, err)
	}
}

// Verifies missing tracker and cancelled connection waits fail without creating bridge waiters.
func TestUnconnectedCommandsReturnBusyAndUnavailable(t *testing.T) {
	for _, test := range []struct {
		name         string
		tracker      native.DescendantTracker
		wantFocus    string
		wantCollapse string
	}{{name: "missing tracker", wantFocus: "UNAVAILABLE", wantCollapse: "BUSY"}, {name: "cancelled wait", tracker: &fakeDescendantTracker{}, wantFocus: "BUSY", wantCollapse: "BUSY"}} {
		t.Run(test.name, func(t *testing.T) {
			root := t.TempDir()
			bridge, err := NewBridge()
			if err != nil {
				t.Fatal(err)
			}
			defer bridge.Close(context.Background())
			service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, test.tracker, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
			if err != nil {
				t.Fatal(err)
			}
			defer service.Close(context.Background())
			opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
			if !opened.GetOk() {
				t.Fatalf("open reply=%v", opened)
			}
			ctx, cancel := context.WithCancel(context.Background())
			cancel()
			for _, command := range []struct {
				action protocol.IdeAction
				want   string
			}{{protocol.IdeAction_FOCUS_TERMINAL, test.wantFocus}, {protocol.IdeAction_COLLAPSE_MOBILE, test.wantCollapse}} {
				result := service.HandleCommand(ctx, viewCommandForTest(command.action, opened, false))
				if result.GetCode() != command.want {
					t.Fatalf("action %s error=%v want %q", command.action, result, command.want)
				}
			}
			bridge.mu.Lock()
			waiters := len(bridge.waiters)
			bridge.mu.Unlock()
			if waiters != 0 {
				t.Fatalf("abandoned bridge waiters=%d", waiters)
			}
		})
	}
}

// Verifies bridge rejections and invalid directories never publish successful state.
func TestBoundCommandRejections(t *testing.T) {
	root := t.TempDir()
	next := filepath.Join(root, "next")
	if err := os.Mkdir(next, 0o700); err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, &fakeDescendantTracker{}, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{
		"focusTerminal":   {"ok": false, "code": "FOCUS_FAILED", "message": "terminal rejected"},
		"collapseMobile":  {"ok": false, "code": "LAYOUT_FAILED"},
		"changeDirectory": {"ok": false, "code": "DIRTY", "message": "directory rejected"},
	})
	defer cancelHost()
	if result := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_FOCUS_TERMINAL, opened, false)); result.GetCode() != "FOCUS_FAILED" {
		t.Fatalf("focus rejection=%v", result)
	}
	if result := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_COLLAPSE_MOBILE, opened, false)); result.GetCode() != "LAYOUT_FAILED" {
		t.Fatalf("collapse rejection=%v", result)
	}
	command := viewCommandForTest(protocol.IdeAction_CHANGE_DIRECTORY, opened, false)
	command.Directory = stringPointer(next)
	if result := service.HandleCommand(context.Background(), command); result.GetCode() != "DIRTY" {
		t.Fatalf("directory rejection=%v", result)
	}
	command.Directory = stringPointer(filepath.Join(root, "missing"))
	if result := service.HandleCommand(context.Background(), command); result.GetCode() != "UNAVAILABLE" {
		t.Fatalf("invalid directory=%v", result)
	}
	if state := service.GetViewState(opened.GetViewId()); state.GetDirectory() != opened.GetDirectory() {
		t.Fatalf("rejected directory changed state: %v", state)
	}
}

// Verifies empty attachment content is still present in the fixed bridge operation frame.
func TestOpenAttachmentBridgeEncoding(t *testing.T) {
	encoded, err := json.Marshal(BridgeCommand{
		Op: "openAttachment", AttachmentID: stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"), AttachmentText: stringPointer(""),
	})
	if err != nil {
		t.Fatal(err)
	}
	var frame map[string]any
	if err := json.Unmarshal(encoded, &frame); err != nil {
		t.Fatal(err)
	}
	if len(frame) != 3 || frame["op"] != "openAttachment" || frame["attachmentId"] != "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa" || frame["attachmentText"] != "" {
		t.Fatalf("unexpected attachment frame: %s", encoded)
	}
}

// Verifies attachment payload bounds and current view/daemon binding before the bridge receives text.
func TestOpenAttachmentValidationAndBinding(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, nil)
	defer cancelHost()
	makeCommand := func(id, text string) *protocol.IdeCommand {
		command := viewCommandForTest(protocol.IdeAction_OPEN_ATTACHMENT, opened, false)
		command.AttachmentId = stringPointer(id)
		command.AttachmentText = stringPointer(text)
		return command
	}
	for _, test := range []struct {
		name  string
		id    string
		text  string
		valid bool
	}{{"valid empty", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "", true}, {"inclusive limit", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", strings.Repeat("x", maxAttachmentTextBytes), true}, {"over limit", "cccccccc-cccc-4ccc-8ccc-cccccccccccc", strings.Repeat("x", maxAttachmentTextBytes+1), false}, {"nul", "dddddddd-dddd-4ddd-8ddd-dddddddddddd", string([]byte{'a', 0, 'b'}), false}, {"invalid utf8", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee", string([]byte{0xff}), false}, {"bad uuid", "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA", "x", false}} {
		t.Run(test.name, func(t *testing.T) {
			result := service.HandleCommand(context.Background(), makeCommand(test.id, test.text))
			if result.GetOk() != test.valid {
				t.Fatalf("result=%v valid=%v", result, test.valid)
			}
		})
	}
	wrongDaemon := makeCommand("ffffffff-ffff-4fff-8fff-ffffffffffff", "text")
	wrongDaemon.ExpectedDaemonInstanceId = stringPointer("88888888-8888-4888-8888-888888888888")
	if result := service.HandleCommand(context.Background(), wrongDaemon); result.GetCode() != "VIEW_GONE" {
		t.Fatalf("wrong daemon result=%v", result)
	}
	staleBinding := makeCommand("ffffffff-ffff-4fff-8fff-ffffffffffff", "text")
	staleBinding.BindingEpoch = int64Pointer(opened.GetBindingEpoch() + 1)
	if result := service.HandleCommand(context.Background(), staleBinding); result.GetCode() != "STALE_BINDING" {
		t.Fatalf("stale binding result=%v", result)
	}
	otherOperation := viewCommandForTest(protocol.IdeAction_FOCUS_TERMINAL, opened, false)
	otherOperation.AttachmentId = stringPointer("ffffffff-ffff-4fff-8fff-ffffffffffff")
	if result := service.HandleCommand(context.Background(), otherOperation); result.GetCode() != "UNAVAILABLE" {
		t.Fatalf("attachment fields on other operation result=%v", result)
	}
	closed := viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false)
	if result := service.HandleCommand(context.Background(), closed); !result.GetOk() {
		t.Fatalf("close result=%v", result)
	}
	if result := service.HandleCommand(context.Background(), makeCommand("ffffffff-ffff-4fff-8fff-ffffffffffff", "text")); result.GetOk() {
		t.Fatalf("opened attachment after close: %v", result)
	}
}

// Verifies focus and mobile-collapse acknowledgements are driven by bridge results.
func TestBoundViewCommands(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, &fakeDescendantTracker{}, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHost(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root)
	defer cancelHost()
	focused := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_FOCUS_TERMINAL, opened, false))
	collapsed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_COLLAPSE_MOBILE, opened, false))
	if !focused.GetOk() || focused.GetViewId() != opened.GetViewId() || !collapsed.GetOk() || collapsed.GetViewId() != opened.GetViewId() {
		t.Fatalf("focus=%v collapse=%v", focused, collapsed)
	}
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	closeResult := make(chan *protocol.IdeResult, 1)
	go func() {
		closeResult <- service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	}()
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		upstream.Release()
		t.Fatal("close did not cancel the active stream context")
	}
	upstream.Release()
	select {
	case closed := <-closeResult:
		if !closed.GetOk() {
			t.Fatalf("close reply=%v", closed)
		}
	case <-time.After(time.Second):
		t.Fatal("close did not finish after stream release")
	}
	if service.ActiveStreamCount() != 0 {
		t.Fatalf("streams after close=%d", service.ActiveStreamCount())
	}
}

// Verifies an unknown native close outcome preserves the OPEN binding and active stream.
func TestUnknownNativeClosePreservesStream(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{
		"closeView": {"ok": false, "message": "close outcome unknown"},
	})
	defer cancelHost()
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{
		ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/",
	})
	if err != nil {
		t.Fatal(err)
	}
	defer upstream.Release()
	result := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if result.GetOk() || result.GetCode() != "UNAVAILABLE" || upstream.Context.Err() != nil || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("unknown close=%v stream=%v state=%v", result, upstream.Context.Err(), service.GetViewState(opened.GetViewId()))
	}
}

// Verifies late native success cannot close a binding after caller abort or bridge disconnect.
func TestLateNativeCloseSuccessIsIgnored(t *testing.T) {
	for _, scenario := range []string{"caller abort", "bridge disconnect"} {
		t.Run(scenario, func(t *testing.T) {
			root, err := CanonicalDirectory(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			bridge, err := NewBridge()
			if err != nil {
				t.Fatal(err)
			}
			defer bridge.Close(context.Background())
			service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
				DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
			})
			if err != nil {
				t.Fatal(err)
			}
			defer service.Close(context.Background())
			opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
			if !opened.GetOk() {
				t.Fatalf("open reply=%v", opened)
			}
			streamCtx, stopHost := context.WithCancel(context.Background())
			defer stopHost()
			const hostID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
			response, reader := openManualBridgeStream(t, streamCtx, bridge, opened.GetWorkspacePath(), hostID, root)
			defer response.Body.Close()
			if _, err := reader.ReadString('\n'); err != nil {
				t.Fatal(err)
			}
			upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{
				ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/",
			})
			if err != nil {
				t.Fatal(err)
			}
			defer upstream.Release()
			closeCtx, cancelClose := context.WithCancel(context.Background())
			defer cancelClose()
			closeResult := make(chan *protocol.IdeResult, 1)
			go func() {
				closeResult <- service.HandleCommand(closeCtx, viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
			}()
			line, err := reader.ReadString('\n')
			if err != nil {
				cancelClose()
				t.Fatal(err)
			}
			var command struct {
				ID string `json:"id"`
			}
			if err := json.Unmarshal([]byte(line), &command); err != nil || command.ID == "" {
				cancelClose()
				t.Fatalf("close command=%q err=%v", line, err)
			}
			if scenario == "caller abort" {
				cancelClose()
			} else {
				stopHost()
			}
			select {
			case result := <-closeResult:
				if result.GetOk() || result.GetCode() != "OUTCOME_UNKNOWN" {
					t.Fatalf("interrupted close=%v", result)
				}
			case <-time.After(time.Second):
				t.Fatal("interrupted close remained pending")
			}
			lateSuccess := bridgeTestResultBody(command.ID, opened.GetViewId(), opened.GetBindingEpoch(), hostID, map[string]any{"ok": true, "clean": true})
			if status := postBridge(t, bridge, "/bridge/result", lateSuccess); status != http.StatusNoContent {
				t.Fatalf("late result status=%d", status)
			}
			if state := service.GetViewState(opened.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_OPEN || upstream.Context.Err() != nil {
				t.Fatalf("late success mutated view=%v stream=%v", state, upstream.Context.Err())
			}
		})
	}
}

// Verifies shutdown reports child close failures without losing their error identity.
func TestShutdownAggregatesComponentCloseFailure(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	cause := errors.New("manager close failed")
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{closeErr: cause},
	})
	if err != nil {
		t.Fatal(err)
	}
	closeErr := service.Close(context.Background())
	if closeErr == nil || !errors.Is(closeErr, cause) || !strings.Contains(closeErr.Error(), "ide service shutdown failed") {
		t.Fatalf("shutdown error=%v", closeErr)
	}
}

// Verifies native cancellation preserves the binding and disallows force close.
func TestCancelledNativeClosePreservesView(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{"closeView": {"ok": false, "code": "CANCELLED", "message": "save cancelled"}})
	defer cancelHost()
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/"})
	if err != nil {
		t.Fatal(err)
	}
	closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if closed.GetOk() || closed.GetCode() != "CANCELLED" || !bridge.IsConnected(opened.GetViewId(), opened.GetBindingEpoch()) || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN || manager.closeCalls != 0 || upstream.Context.Err() != nil {
		upstream.Release()
		t.Fatalf("cancel result=%v connected=%v state=%v native closes=%d stream=%v", closed, bridge.IsConnected(opened.GetViewId(), opened.GetBindingEpoch()), service.GetViewState(opened.GetViewId()), manager.closeCalls, upstream.Context.Err())
	}
	upstream.Release()
	force := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true))
	if force.GetOk() || force.GetCode() != "BUSY" {
		t.Fatalf("unauthorized force close=%v", force)
	}
}

// Verifies an unavailable bridge request is classified as control-unavailable before any frame is sent.
func TestRequestNativeCloseUnavailableBeforeSend(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	service.mu.Lock()
	view := service.views[opened.GetViewId()]
	service.mu.Unlock()
	_, err = service.requestNativeClose(context.Background(), view, opened.GetBindingEpoch(), false)
	if FailureCode(err) != "CONTROL_UNAVAILABLE" || !view.forceAllowed {
		t.Fatalf("unsent native close error=%v forceAllowed=%v", err, view.forceAllowed)
	}
	bridge.mu.Lock()
	pendingCount := len(bridge.pending)
	bridge.mu.Unlock()
	if pendingCount != 0 {
		t.Fatalf("unsent close created %d bridge requests", pendingCount)
	}
}

// Verifies a dirty normal-close rejection does not authorize destructive force close.
func TestDirtyNativeCloseDoesNotAllowForce(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{
		"closeView": {"ok": false, "code": "DIRTY", "message": "unsaved changes remain"},
	})
	defer cancelHost()
	closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if closed.GetOk() || closed.GetCode() != "DIRTY" || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("dirty close=%v state=%v", closed, service.GetViewState(opened.GetViewId()))
	}
	forced := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true))
	if forced.GetOk() || forced.GetCode() != "BUSY" || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("dirty close authorized force: result=%v state=%v", forced, service.GetViewState(opened.GetViewId()))
	}
}

// Verifies backup problems do not block force-close and partial drafts preserve the last complete copy.
func TestForcedCloseSnapshotOutcomes(t *testing.T) {
	cases := []struct {
		name     string
		quota    int64
		snapshot map[string]any
		event    string
	}{
		{name: "rejected", quota: 4096, snapshot: map[string]any{"ok": false, "code": "DIRTY", "message": "snapshot rejected"}, event: "backup-failed"},
		{name: "incomplete", quota: 4096, snapshot: map[string]any{"complete": false}, event: "backup-incomplete"},
		{name: "missing completeness proof", quota: 4096, snapshot: map[string]any{}, event: "backup-incomplete"},
		{name: "quota exhausted", quota: 1, snapshot: map[string]any{"documents": []map[string]string{{"path": "/workspace/file.txt", "text": "unsaved"}}}, event: "backup-failed"},
	}
	for _, test := range cases {
		t.Run(test.name, func(t *testing.T) {
			root := t.TempDir()
			bridge, err := NewBridge()
			if err != nil {
				t.Fatal(err)
			}
			defer bridge.Close(context.Background())
			events := make(chan IdeServiceEvent, 2)
			manager := &fakeCodeServerManager{}
			service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, RecoveryQuotaBytes: test.quota, OnEvent: func(event IdeServiceEvent) { events <- event }})
			if err != nil {
				t.Fatal(err)
			}
			defer service.Close(context.Background())
			opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
			if !opened.GetOk() {
				t.Fatalf("open reply=%v", opened)
			}
			if test.event == "backup-incomplete" {
				previous := durableBackup(service.cfg, opened.GetViewId(), "last complete")
				if _, err := WriteRecoveryBackup(service.cfg, previous, test.quota); err != nil {
					t.Fatal(err)
				}
				test.snapshot["documents"] = []map[string]string{{"path": filepath.Join(root, "draft.txt"), "text": "partial"}}
			}
			_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{"snapshot": test.snapshot})
			defer cancelHost()
			service.mu.Lock()
			service.views[opened.GetViewId()].forceAllowed = true
			service.mu.Unlock()
			closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true))
			if !closed.GetOk() || service.GetViewState(opened.GetViewId()) != nil {
				t.Fatalf("snapshot outcome blocked close: %v", closed)
			}
			select {
			case event := <-events:
				if event.Kind != test.event {
					t.Fatalf("event=%+v want %q", event, test.event)
				}
			default:
				t.Fatal("snapshot warning event missing")
			}
			if test.event == "backup-incomplete" {
				backup, err := ReadRecoveryBackup(service.cfg, opened.GetViewId(), test.quota)
				if err != nil || backup == nil || !backup.Complete || len(backup.Documents) != 1 || backup.Documents[0].Text != "last complete" {
					t.Fatalf("last complete backup was not preserved: %#v, %v", backup, err)
				}
			}
		})
	}
}

// Verifies an unreachable view remains open until explicit force-close is authorized.
func TestForceCloseUnreachableView(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	events := make(chan IdeServiceEvent, 2)
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, OnEvent: func(event IdeServiceEvent) { events <- event }})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	normal := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if normal.GetOk() || normal.GetCode() != "CONTROL_UNAVAILABLE" || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("unreachable normal close=%v state=%v", normal, service.GetViewState(opened.GetViewId()))
	}
	force := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true))
	if !force.GetOk() || service.GetViewState(opened.GetViewId()) != nil || manager.closeCalls != 1 {
		t.Fatalf("force close=%v view=%v closes=%d", force, service.GetViewState(opened.GetViewId()), manager.closeCalls)
	}
	select {
	case event := <-events:
		if event.Kind != "backup-failed" {
			t.Fatalf("event=%+v", event)
		}
	default:
		t.Fatal("unreachable force-close did not report backup-failed")
	}
}

// Verifies force-close authorization does not survive a resumed binding epoch.
func TestForceAuthorizationDoesNotCrossEpoch(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	unknown := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
	if unknown.GetOk() || unknown.GetCode() != "CONTROL_UNAVAILABLE" || service.GetViewState(opened.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("disconnected close=%v state=%v", unknown, service.GetViewState(opened.GetViewId()))
	}
	expireBindingAuthorityForResume(t, service, opened.GetViewId())
	resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("resume=%v", resumed)
	}
	_, cancelHost := startBridgeReplyHost(t, bridge, resumed.GetWorkspacePath(), resumed.GetViewId(), root)
	defer cancelHost()
	force := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, resumed, true))
	if force.GetOk() || force.GetCode() != "BUSY" || service.GetViewState(resumed.GetViewId()).GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("new epoch inherited force authorization: result=%v state=%v", force, service.GetViewState(resumed.GetViewId()))
	}
}

// Verifies an authorized force-close snapshot can be restored.
func TestForceCloseRecoveryRoundTrip(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	manager := &fakeCodeServerManager{}
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	file := filepath.Join(root, "draft.txt")
	_, err = WriteRecoveryBackup(cfg, RecoveryBackup{ViewID: opened.GetViewId(), BindingEpoch: strconv.FormatInt(opened.GetBindingEpoch(), 10), Directory: root, CreatedAt: "2025-01-01T00:00:00Z", Complete: true, Documents: []RecoveryDocument{{Path: file, Text: "old"}}}, 4096)
	if err != nil {
		t.Fatal(err)
	}
	expireBindingAuthorityForResume(t, service, "11111111-1111-4111-8111-111111111111")
	resume := openCommandForTest(root, "11111111-1111-4111-8111-111111111111", opened.GetViewId())
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() == opened.GetBindingEpoch() {
		t.Fatalf("resume reply=%v", resumed)
	}
	_, cancelHost := startBridgeReplyHostWith(t, bridge, resumed.GetWorkspacePath(), resumed.GetViewId(), root, map[string]map[string]any{
		"restore":  {"restored": float64(1), "skipped": float64(0)},
		"snapshot": {"documents": []map[string]string{{"path": file, "text": "unsaved"}}, "complete": true},
	})
	defer cancelHost()
	restored, skipped, err := service.RestoreBackup(context.Background(), resumed.GetViewId())
	if err != nil || restored != 1 || skipped != 0 {
		t.Fatalf("restore=(%d,%d), err=%v", restored, skipped, err)
	}
	service.mu.Lock()
	service.views[resumed.GetViewId()].forceAllowed = true
	service.mu.Unlock()
	closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, resumed, true))
	if !closed.GetOk() {
		t.Fatalf("force close=%v", closed)
	}
	backup, err := ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
	if err != nil || backup == nil || len(backup.Documents) != 1 || backup.Documents[0].Text != "unsaved" {
		t.Fatalf("backup=%#v err=%v", backup, err)
	}
}

type fakeDescendantTracker struct {
	calls   int
	rootPID int
	pid     int
}

func (tracker *fakeDescendantTracker) TrackDescendant(_ context.Context, rootPID int, pid int) error {
	tracker.calls++
	tracker.rootPID = rootPID
	tracker.pid = pid
	return nil
}

// Verifies restore rejects disconnected, rejected, corrupt, and closed-view cases without losing the backup.
func TestRestoreBackupFailureBoundaries(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	backup := RecoveryBackup{ViewID: opened.GetViewId(), BindingEpoch: strconv.FormatInt(opened.GetBindingEpoch(), 10), Directory: root, CreatedAt: "2025-01-01T00:00:00Z", Documents: []RecoveryDocument{{Path: filepath.Join(root, "draft.txt"), Text: "draft"}}}
	if _, err := WriteRecoveryBackup(cfg, backup, 4096); err != nil {
		t.Fatal(err)
	}
	assertBackupPreserved := func() {
		t.Helper()
		stored, err := ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
		if err != nil || stored == nil || len(stored.Documents) != 1 || stored.Documents[0].Text != "draft" {
			t.Fatalf("restore failure lost backup: backup=%#v err=%v", stored, err)
		}
	}
	if _, _, err := service.RestoreBackup(context.Background(), opened.GetViewId()); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("disconnected restore=%v", err)
	}
	assertBackupPreserved()
	_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), root, map[string]map[string]any{"restore": {"ok": false, "code": "DIRTY", "message": "restore rejected"}})
	if _, _, err := service.RestoreBackup(context.Background(), opened.GetViewId()); FailureCode(err) != "DIRTY" {
		cancelHost()
		t.Fatalf("rejected restore=%v", err)
	}
	assertBackupPreserved()
	cancelHost()
	path := filepath.Join(recoveryDirectory(cfg), opened.GetViewId()+".json")
	if err := os.WriteFile(path, []byte("{"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := service.RestoreBackup(context.Background(), opened.GetViewId()); FailureCode(err) != "UNAVAILABLE" || SafeMessage(err) != "ide request failed" {
		t.Fatalf("corrupt restore=%v", err)
	}
	if _, err := os.Stat(path); err != nil {
		t.Fatalf("corrupt backup was removed: %v", err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if _, err := WriteRecoveryBackup(cfg, backup, 4096); err != nil {
		t.Fatal(err)
	}
	service.mu.Lock()
	delete(service.views, opened.GetViewId())
	service.mu.Unlock()
	if _, _, err := service.RestoreBackup(context.Background(), opened.GetViewId()); FailureCode(err) != "VIEW_GONE" {
		t.Fatalf("closed-view restore=%v", err)
	}
	assertBackupPreserved()
}

// Verifies a create without a directory keeps an empty folder list, no directory and a host root.
func TestCreateWithoutDirectoryKeepsZeroFolders(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	command := openCommandForTest("", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	command.Directory = nil
	opened := service.HandleCommand(context.Background(), command)
	if !opened.GetOk() || opened.WorkspacePath == nil {
		t.Fatalf("zero-folder open reply=%v", opened)
	}
	if opened.Directory != nil {
		t.Fatalf("zero-folder reply declared a directory: %v", opened.Directory)
	}
	state := service.GetViewState(opened.GetViewId())
	if state == nil || state.Directory != nil || state.GetWorkspacePath() != opened.GetWorkspacePath() {
		t.Fatalf("zero-folder view summary=%v", state)
	}
	data, err := os.ReadFile(opened.GetWorkspacePath())
	if err != nil || string(data) != "{\n  \"folders\": []\n}\n" {
		t.Fatalf("zero-folder workspace=%q err=%v", data, err)
	}
	// The bridge accepts only a host that reports no folder for this binding.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	admitted, admittedReader := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "")
	defer admitted.Body.Close()
	if _, err := admittedReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	contradictingStatus := func() int {
		params := bridgeTestStreamParams(bridge, opened.GetWorkspacePath(), "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", t.TempDir())
		request, err := http.NewRequestWithContext(ctx, http.MethodGet, bridge.URL+"/bridge/stream?"+params.Encode(), nil)
		if err != nil {
			t.Fatal(err)
		}
		request.Header.Set("Authorization", "Bearer "+bridge.Secret)
		response, err := http.DefaultClient.Do(request)
		if err != nil {
			t.Fatal(err)
		}
		response.Body.Close()
		return response.StatusCode
	}()
	if contradictingStatus != http.StatusGone {
		t.Fatalf("folder host status=%d, want retired", contradictingStatus)
	}
}

// Verifies a native directory confirmation moves a zero-folder view to exactly one root.
func TestZeroFolderViewSwitchesToNativeDirectory(t *testing.T) {
	testZeroFolderDirectoryChange(t, "")
}

// Both synchronous persistence failures keep a closing snapshot and require explicit discard.
func TestConfirmedDirectoryPersistenceFailure(t *testing.T) {
	for _, failure := range []string{"workspace write", "revision commit"} {
		t.Run(failure, func(t *testing.T) { testZeroFolderDirectoryChange(t, failure) })
	}
}

func testZeroFolderDirectoryChange(t *testing.T, failure string) {
	t.Helper()
	next, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	command := openCommandForTest("", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	command.Directory = nil
	opened := service.HandleCommand(context.Background(), command)
	if !opened.GetOk() {
		t.Fatalf("zero-folder open reply=%v", opened)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	oldStream, oldReader := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "")
	defer oldStream.Body.Close()
	if _, err := oldReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	change := viewCommandForTest(protocol.IdeAction_CHANGE_DIRECTORY, opened, false)
	change.Directory = stringPointer(next)
	resultChannel := make(chan *protocol.IdeResult, 1)
	go func() { resultChannel <- service.HandleCommand(ctx, change) }()
	var nativeCommand struct {
		Op        string `json:"op"`
		Directory string `json:"directory"`
	}
	if err := json.NewDecoder(oldReader).Decode(&nativeCommand); err != nil {
		t.Fatal(err)
	}
	if nativeCommand.Op != "changeDirectory" || nativeCommand.Directory != next {
		t.Fatalf("native directory command=%+v", nativeCommand)
	}
	switch failure {
	case "workspace write":
		path := opened.GetWorkspacePath()
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
		if err := os.Mkdir(path, 0o700); err != nil {
			t.Fatal(err)
		}
	case "revision commit":
		service.mu.Lock()
		service.revision = math.MaxInt64
		service.mu.Unlock()
	}
	// Only the replacement host that reports the target folder confirms the transition.
	newStream, newReader := openManualBridgeStream(t, ctx, bridge, opened.GetWorkspacePath(), "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", next)
	defer newStream.Body.Close()
	if _, err := newReader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	select {
	case changed := <-resultChannel:
		if failure != "" {
			views := changed.GetViews()
			if changed.GetOk() || changed.GetCode() != "CLEANUP_FAILED" || len(views) != 1 || views[0].GetState() != protocol.IdeViewState_CLOSING || views[0].GetDirectory() != "" {
				t.Fatalf("failed directory change snapshot=%v", changed)
			}
			close := service.HandleCommand(ctx, viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false))
			if close.GetCode() != "CONTROL_UNAVAILABLE" || manager.closeCalls != 0 {
				t.Fatalf("unconfirmed close=%v native closes=%d", close, manager.closeCalls)
			}
			return
		}
		if !changed.GetOk() || len(changed.GetViews()) != 1 || changed.GetViews()[0].GetDirectory() != next {
			t.Fatalf("zero-folder change reply=%v", changed)
		}
	case <-time.After(time.Second):
		t.Fatal("zero-folder change was not confirmed by the replacement host")
	}
	state := service.GetViewState(opened.GetViewId())
	if state == nil || state.GetDirectory() != next {
		t.Fatalf("switched view summary=%v", state)
	}
	assertWorkspaceFolder(t, opened.GetWorkspacePath(), next)
}

// Compare the decoded path so JSON escaping of Windows separators does not affect the assertion.
func assertWorkspaceFolder(t *testing.T, path, want string) {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var workspace struct {
		Folders []struct {
			Path string `json:"path"`
		} `json:"folders"`
	}
	if err := json.Unmarshal(data, &workspace); err != nil {
		t.Fatalf("decode workspace %q: %v", path, err)
	}
	if len(workspace.Folders) != 1 || workspace.Folders[0].Path != want {
		t.Fatalf("workspace %q folders=%+v, want one folder at %q", path, workspace.Folders, want)
	}
}

// Verifies a dirty rejection leaves the zero-folder binding open for a retry.
func TestZeroFolderChangeRejectionKeepsBinding(t *testing.T) {
	next, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	command := openCommandForTest("", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	command.Directory = nil
	opened := service.HandleCommand(context.Background(), command)
	if !opened.GetOk() {
		t.Fatalf("zero-folder open reply=%v", opened)
	}
	for _, code := range []string{"DIRTY", "CANCELLED"} {
		_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), "", map[string]map[string]any{
			"changeDirectory": {"ok": false, "code": code, "message": "unsaved changes"},
		})
		change := viewCommandForTest(protocol.IdeAction_CHANGE_DIRECTORY, opened, false)
		change.Directory = stringPointer(next)
		result := service.HandleCommand(context.Background(), change)
		cancelHost()
		if result.GetCode() != code {
			t.Fatalf("%s rejection=%v", code, result)
		}
		state := service.GetViewState(opened.GetViewId())
		if state == nil || state.Directory != nil {
			t.Fatalf("%s rejection changed the binding: %v", code, state)
		}
	}
}

// Verifies a zero-folder view backs up only a complete, captured dirty snapshot.
func TestZeroFolderRecoveryRequiresCompleteSnapshot(t *testing.T) {
	draft := filepath.Join(t.TempDir(), "draft.txt")
	for _, test := range []struct {
		name     string
		snapshot map[string]any
		backedUp bool
	}{
		{name: "complete", snapshot: map[string]any{"documents": []map[string]string{{"path": draft, "text": "unsaved"}}, "complete": true}, backedUp: true},
		{name: "incomplete", snapshot: map[string]any{"documents": []map[string]string{{"path": draft, "text": "unsaved"}}, "complete": false}},
		{name: "missing documents", snapshot: map[string]any{"complete": true}},
	} {
		t.Run(test.name, func(t *testing.T) {
			cfg := config.DaemonConfig{DataDir: t.TempDir()}
			bridge, err := NewBridge()
			if err != nil {
				t.Fatal(err)
			}
			defer bridge.Close(context.Background())
			service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}})
			if err != nil {
				t.Fatal(err)
			}
			defer service.Close(context.Background())
			command := openCommandForTest("", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
			command.Directory = nil
			opened := service.HandleCommand(context.Background(), command)
			if !opened.GetOk() {
				t.Fatalf("zero-folder open reply=%v", opened)
			}
			_, cancelHost := startBridgeReplyHostWith(t, bridge, opened.GetWorkspacePath(), opened.GetViewId(), "", map[string]map[string]any{"snapshot": test.snapshot})
			defer cancelHost()
			service.mu.Lock()
			view := service.views[opened.GetViewId()]
			service.mu.Unlock()
			// A best-effort close snapshot still needs complete, captured dirty documents.
			complete, snapshotErr := service.snapshotRecovery(context.Background(), view, false)
			backup, err := ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
			if err != nil {
				t.Fatal(err)
			}
			if !test.backedUp {
				if snapshotErr == nil || complete || backup != nil {
					t.Fatalf("incomplete zero-folder snapshot was accepted: complete=%v backup=%#v err=%v", complete, backup, snapshotErr)
				}
				return
			}
			if snapshotErr != nil || !complete {
				t.Fatalf("complete zero-folder snapshot was rejected: complete=%v err=%v", complete, snapshotErr)
			}
			if backup == nil || backup.Directory != "" || !backup.Complete || len(backup.Documents) != 1 || backup.Documents[0].Path != draft || backup.Documents[0].Text != "unsaved" {
				t.Fatalf("zero-folder backup=%#v", backup)
			}
		})
	}
}

// Verifies an offline zero-folder view is never expired into a lost draft.
func TestZeroFolderOfflineExpiryKeepsView(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	scheduler := newFakeIdeScheduler(time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	events := make(chan IdeServiceEvent, 4)
	service, err := NewService(cfg, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{}, Scheduler: scheduler, OnEvent: func(event IdeServiceEvent) { events <- event }})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	command := openCommandForTest("", "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	command.Directory = nil
	opened := service.HandleCommand(context.Background(), command)
	if !opened.GetOk() {
		t.Fatalf("zero-folder open reply=%v", opened)
	}
	// No host ever registers, so expiry can never prove the drafts complete.
	scheduler.Advance(viewLeaseDuration)
	if state := service.GetViewState(opened.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("offline zero-folder view was expired: %v", state)
	}
	if event := <-events; event.Kind != "expiry-deferred" {
		t.Fatalf("offline zero-folder expiry event=%+v", event)
	}
	backup, err := ReadRecoveryBackup(cfg, opened.GetViewId(), defaultRecoveryQuota)
	if err != nil || backup != nil {
		t.Fatalf("offline zero-folder backup=%#v err=%v", backup, err)
	}
}

// Verifies two views opened on the same directory stay independent.
func TestSameDirectoryViewsStayIndependent(t *testing.T) {
	root, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	first := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	second := service.HandleCommand(context.Background(), openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if !first.GetOk() || !second.GetOk() {
		t.Fatalf("same-directory replies=%v, %v", first, second)
	}
	if first.GetWorkspacePath() == second.GetWorkspacePath() || first.GetBindingEpoch() == second.GetBindingEpoch() {
		t.Fatalf("same-directory views shared identity: %v, %v", first, second)
	}
	_, cancelFirst := startBridgeReplyHostWith(t, bridge, first.GetWorkspacePath(), first.GetViewId(), root, nil)
	defer cancelFirst()
	_, cancelSecond := startBridgeReplyHostWith(t, bridge, second.GetWorkspacePath(), second.GetViewId(), root, nil)
	defer cancelSecond()
	if closed := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, first, false)); !closed.GetOk() {
		t.Fatalf("close first view=%v", closed)
	}
	if service.GetViewState(first.GetViewId()) != nil {
		t.Fatal("closed view is still listed")
	}
	if _, err := os.Stat(first.GetWorkspacePath()); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("closed view workspace remains: %v", err)
	}
	state := service.GetViewState(second.GetViewId())
	if state == nil || state.GetState() != protocol.IdeViewState_OPEN || state.GetDirectory() != root {
		t.Fatalf("sibling view was affected: %v", state)
	}
	assertWorkspaceFolder(t, second.GetWorkspacePath(), root)
	bridge.mu.Lock()
	_, firstBound := bridge.views[first.GetViewId()]
	secondBound := bridge.views[second.GetViewId()] != nil
	bridge.mu.Unlock()
	if firstBound || !secondBound {
		t.Fatalf("bridge bindings first=%v second=%v", firstBound, secondBound)
	}
}

// Verifies a view without a managed root claims no file change.
func TestPathWithinZeroFolderView(t *testing.T) {
	if pathWithin("", filepath.Join(t.TempDir(), "file.txt")) {
		t.Fatal("zero-folder view matched a path")
	}
}

// Verifies concurrent create reservations enforce the configured 64-view limit before process work.
func TestConcurrentCreateReservationsHonorViewLimit(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	const capacity = 64
	gate := make(chan struct{})
	manager := &fakeCodeServerManager{stopGate: gate, stopStarted: make(chan struct{})}
	dataDir := filepath.Join(t.TempDir(), "daemon")
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	service, err := NewService(config.DaemonConfig{DataDir: dataDir}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, MaxViews: capacity,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	defer func() {
		select {
		case <-gate:
		default:
			close(gate)
		}
	}()
	for _, directory := range []string{service.paths.IDEDir, service.paths.ViewsDir} {
		if err := native.EnsurePrivateDirectory(directory); err != nil {
			t.Fatal(err)
		}
	}
	stopDone := make(chan error, 1)
	go func() { stopDone <- service.stopManager(context.Background()) }()
	select {
	case <-manager.stopStarted:
	case <-time.After(time.Second):
		t.Fatal("manager stop did not reach its test gate")
	}
	root := t.TempDir()
	results := make(chan *protocol.IdeResult, capacity)
	for index := 0; index < capacity; index++ {
		viewID := fmt.Sprintf("%08x-0000-4000-8000-%012x", index+1, index+1)
		claimID := fmt.Sprintf("%08x-0000-4000-8000-%012x", index+capacity+1, index+capacity+1)
		command := openCommandForTest(root, viewID, claimID)
		go func() { results <- service.HandleCommand(context.Background(), command) }()
	}
	deadline := time.NewTimer(15 * time.Second)
	defer deadline.Stop()
	for {
		service.mu.Lock()
		reservations := len(service.reservations)
		service.mu.Unlock()
		if reservations == capacity {
			break
		}
		select {
		case <-deadline.C:
			t.Fatalf("reservations=%d want=%d before process startup", reservations, capacity)
		case <-time.After(time.Millisecond):
		}
	}
	manager.mu.Lock()
	startCalls := manager.startCalls
	manager.mu.Unlock()
	if startCalls != 0 {
		t.Fatalf("process starts while manager stop gate is held = %d, want 0", startCalls)
	}
	overflowResult := make(chan *protocol.IdeResult, 1)
	go func() {
		overflow := openCommandForTest(root, "ffffffff-ffff-4fff-8fff-ffffffffffff", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
		overflowResult <- service.HandleCommand(context.Background(), overflow)
	}()
	close(gate)
	if err := <-stopDone; err != nil {
		t.Fatal(err)
	}
	if result := <-overflowResult; result.GetOk() || result.GetCode() != "IDE_CAPACITY_EXCEEDED" {
		t.Fatalf("capacity overflow result=%v", result)
	}
	for index := 0; index < capacity; index++ {
		if result := <-results; !result.GetOk() {
			t.Fatalf("reservation %d failed: %v", index, result)
		}
	}
}

// fakeCodeServerManager supplies a bounded code-server contract without launching a real process.
type fakeCodeServerManager struct {
	mu                 sync.Mutex
	startCalls         int
	registerCalls      int
	closeCalls         int
	closeFailures      int
	closeModes         []ManagedViewCloseMode
	stopCalls          int
	stopFailures       int
	stopGate           chan struct{}
	stopStarted        chan struct{}
	stopStartedOnce    sync.Once
	stopDone           chan struct{}
	stopDoneOnce       sync.Once
	ensureHook         func()
	registerBeforeHook func()
	registerHook       func()
	closeErr           error
	generation         uint64
	registerMode       string
	startFailure       bool
	listError          bool
	views              map[string]ManagedViewInspection
	listeners          []func(uint64)
	session            *CodeServerSession
}

func (m *fakeCodeServerManager) EnsureStarted(context.Context) (*CodeServerSession, error) {
	if m.ensureHook != nil {
		m.ensureHook()
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.startCalls++
	if m.startFailure {
		return nil, NewError("code-server did not become ready", "UNAVAILABLE")
	}
	if m.session == nil {
		m.generation++
		m.session = &CodeServerSession{Host: "127.0.0.1", Port: 12345, Cookie: "code-server-session=fake", PID: 42, Generation: m.generation, ManagementToken: "management"}
	}
	return cloneSession(m.session), nil
}
func (m *fakeCodeServerManager) Session() *CodeServerSession {
	m.mu.Lock()
	defer m.mu.Unlock()
	return cloneSession(m.session)
}
func (m *fakeCodeServerManager) Diagnostics() string { return "" }
func (m *fakeCodeServerManager) Stop(ctx context.Context) error {
	defer func() {
		if m.stopDone != nil {
			m.stopDoneOnce.Do(func() { close(m.stopDone) })
		}
	}()
	m.mu.Lock()
	m.stopCalls++
	gate := m.stopGate
	started := m.stopStarted
	m.mu.Unlock()
	if started != nil {
		m.stopStartedOnce.Do(func() { close(started) })
	}
	if gate != nil {
		select {
		case <-gate:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.stopFailures > 0 {
		m.stopFailures--
		return NewError("process scope did not converge", "CLEANUP_FAILED")
	}
	m.session = nil
	return nil
}
func (m *fakeCodeServerManager) Close(context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.closeErr
}
func (m *fakeCodeServerManager) RegisterView(_ context.Context, viewID string, epoch int64, workspace string) (*ManagedViewInspection, error) {
	if m.registerBeforeHook != nil {
		m.registerBeforeHook()
	}
	m.mu.Lock()
	m.registerCalls++
	mode := m.registerMode
	hook := m.registerHook
	if mode == "before-error" {
		m.mu.Unlock()
		return nil, NewError("managed view write failed", "CLEANUP_FAILED")
	}
	if m.views == nil {
		m.views = make(map[string]ManagedViewInspection)
	}
	view := ManagedViewInspection{ViewID: viewID, BindingEpoch: strconv.FormatInt(epoch, 10), WorkspacePath: workspace, State: ManagedViewOpen}
	if mode == "drift" {
		view.BindingEpoch = "999"
	}
	if mode == "closed" {
		view.State = ManagedViewClosing
	}
	m.views[viewID] = view
	m.mu.Unlock()
	if hook != nil {
		hook()
	}
	if mode == "after-error" {
		return nil, NewError("managed view response was lost", "CLEANUP_FAILED")
	}
	return &view, nil
}
func (m *fakeCodeServerManager) InspectView(_ context.Context, viewID string, _ int64) (*ManagedViewInspection, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	view, ok := m.views[viewID]
	if !ok {
		return nil, NewError("managed view rejected (VIEW_NOT_FOUND)", "VIEW_GONE")
	}
	return &view, nil
}
func (m *fakeCodeServerManager) CloseView(_ context.Context, viewID string, epoch int64, mode ManagedViewCloseMode) (*ManagedViewCloseResult, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.closeCalls++
	m.closeModes = append(m.closeModes, mode)
	view, ok := m.views[viewID]
	if !ok {
		return nil, NewError("managed view rejected (VIEW_NOT_FOUND)", "VIEW_GONE")
	}
	if m.closeFailures > 0 {
		m.closeFailures--
		return nil, NewError("managed view resources did not report exit", "CLEANUP_FAILED")
	}
	delete(m.views, viewID)
	result := &ManagedViewCloseResult{ManagedViewInspection: view}
	result.BindingEpoch = strconv.FormatInt(epoch, 10)
	result.State = ManagedViewClosed
	result.Cleanup.Complete = true
	return result, nil
}
func (m *fakeCodeServerManager) ListViews(context.Context) ([]ManagedViewInspection, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.listError {
		return nil, NewError("managed view list failed", "UNAVAILABLE")
	}
	result := make([]ManagedViewInspection, 0, len(m.views))
	for _, view := range m.views {
		result = append(result, view)
	}
	return result, nil
}
func (m *fakeCodeServerManager) OnUnexpectedExit(listener func(uint64)) {
	m.mu.Lock()
	m.listeners = append(m.listeners, listener)
	m.mu.Unlock()
}
func (m *fakeCodeServerManager) Crash() {
	m.mu.Lock()
	generation := m.generation
	m.session = nil
	listeners := append([]func(uint64){}, m.listeners...)
	m.mu.Unlock()
	for _, listener := range listeners {
		listener(generation)
	}
}

type fakeIdeScheduler struct {
	mu     sync.Mutex
	now    time.Time
	timers []*fakeIdeTimer
}

type fakeIdeTimer struct {
	scheduler *fakeIdeScheduler
	deadline  time.Time
	callback  func()
	stopped   bool
}

func newFakeIdeScheduler(now time.Time) *fakeIdeScheduler { return &fakeIdeScheduler{now: now} }
func (s *fakeIdeScheduler) Now() time.Time                { s.mu.Lock(); defer s.mu.Unlock(); return s.now }
func (s *fakeIdeScheduler) AfterFunc(delay time.Duration, callback func()) IdeTimer {
	s.mu.Lock()
	defer s.mu.Unlock()
	timer := &fakeIdeTimer{scheduler: s, deadline: s.now.Add(delay), callback: callback}
	s.timers = append(s.timers, timer)
	return timer
}
func (timer *fakeIdeTimer) Stop() bool {
	timer.scheduler.mu.Lock()
	defer timer.scheduler.mu.Unlock()
	wasActive := !timer.stopped
	timer.stopped = true
	return wasActive
}
func (s *fakeIdeScheduler) Advance(delta time.Duration) {
	s.mu.Lock()
	s.now = s.now.Add(delta)
	s.mu.Unlock()
	for {
		s.mu.Lock()
		var next *fakeIdeTimer
		for _, timer := range s.timers {
			if timer.stopped || timer.deadline.After(s.now) {
				continue
			}
			if next == nil || timer.deadline.Before(next.deadline) {
				next = timer
			}
		}
		if next != nil {
			next.stopped = true
		}
		s.mu.Unlock()
		if next == nil {
			return
		}
		next.callback()
	}
}

// advanceTime moves the fake clock without running callbacks, which models a timer that reached its
// deadline but has not been scheduled yet.
func (s *fakeIdeScheduler) advanceTime(delta time.Duration) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.now = s.now.Add(delta)
}

// takeDue removes and returns the callbacks that are due, marking them fired, so the caller decides
// when they run.
func (s *fakeIdeScheduler) takeDue() []func() {
	s.mu.Lock()
	defer s.mu.Unlock()
	var due []func()
	for _, timer := range s.timers {
		if timer.stopped || timer.deadline.After(s.now) {
			continue
		}
		timer.stopped = true
		due = append(due, timer.callback)
	}
	return due
}

func expireBindingAuthorityForResume(t *testing.T, service *Service, viewID string) {
	t.Helper()
	service.mu.Lock()
	view := service.views[viewID]
	if view == nil {
		service.mu.Unlock()
		t.Fatalf("view %s is missing before resume", viewID)
	}
	now := service.scheduler.Now()
	view.createdAt = now.Add(-viewLeaseDuration - time.Second)
	if view.hasProof {
		view.lastProofAt = now.Add(-viewLeaseDuration - time.Second)
	}
	view.bindingExpiresAt = now.Add(-time.Second)
	service.mu.Unlock()
}

func stringPointer(value string) *string { return &value }
func int64Pointer(value int64) *int64    { return &value }
func boolPointer(value bool) *bool       { return &value }

// Verifies compact helper output omits empty optional values and reads manager generations safely.
func TestOptionalServiceHelpers(t *testing.T) {
	if optionalStringPtr("") != nil {
		t.Fatal("empty optional string was materialized")
	}
	if value := optionalStringPtr("parent"); value == nil || *value != "parent" {
		t.Fatalf("optional string=%v", value)
	}
	if currentGeneration(&fakeCodeServerManager{}) != 0 {
		t.Fatal("generation without session was nonzero")
	}
	manager := &fakeCodeServerManager{session: &CodeServerSession{Generation: 7}}
	if currentGeneration(manager) != 7 {
		t.Fatalf("generation=%d", currentGeneration(manager))
	}
}

// Verifies workspace removal failure remains explicit and retryable.
func TestWorkspaceRemovalFailureRetainsClosingView(t *testing.T) {
	root := t.TempDir()
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open reply=%v", opened)
	}
	workspace := opened.GetWorkspacePath()
	if err := os.Remove(workspace); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(workspace, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(workspace, "keep"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	service.mu.Lock()
	service.views[opened.GetViewId()].forceAllowed = true
	service.mu.Unlock()
	result := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true))
	state := service.GetViewState(opened.GetViewId())
	service.mu.Lock()
	cleanupFailed := service.views[opened.GetViewId()].cleanupFailed
	service.mu.Unlock()
	if result.GetCode() != "CLEANUP_FAILED" || state == nil || state.GetState() != protocol.IdeViewState_CLOSING || !cleanupFailed {
		t.Fatalf("close=%v state=%v cleanupFailed=%v", result, state, cleanupFailed)
	}
}
