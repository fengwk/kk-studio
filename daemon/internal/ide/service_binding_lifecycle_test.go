package ide

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/transport"
)

// A connection release revokes only its old epoch and preserves the managed view for same-scope RESUME.
func TestReleaseConnectionPreservesViewAndAllowsSameScopeResume(t *testing.T) {
	const (
		daemonID = "99999999-9999-4999-8999-999999999999"
		viewID   = "11111111-1111-4111-8111-111111111111"
		spaceID  = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
	)
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: daemonID, Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())

	root := t.TempDir()
	open := openCommandForTest(root, viewID, "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	open.ChatSpaceId = stringPointer(spaceID)
	opened := service.HandleCommand(context.Background(), open)
	if !opened.GetOk() {
		t.Fatalf("open reply = %v", opened)
	}
	view := service.views[viewID]
	workspacePath, directory := view.workspacePath, view.directory
	leaseTime := time.Now()
	service.ApplyLease(&protocol.IdeLease{Bindings: []*protocol.IdeLeaseBinding{{
		ViewId: stringPointer(viewID), BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()),
	}}}, leaseTime)
	proofAt, expiresAt := view.lastProofAt, view.bindingExpiresAt

	upstream, err := service.ResolveView(context.Background(), testViewRequest(viewID, opened.GetBindingEpoch()))
	if err != nil {
		t.Fatal(err)
	}
	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: stringPointer(open.GetEventNodeId()),
		ConnectionId: stringPointer(open.GetConnectionId()), ExpectedDaemonInstanceId: stringPointer(daemonID),
	}
	released := service.HandleCommand(context.Background(), release)
	if !released.GetOk() {
		t.Fatalf("release reply = %v", released)
	}
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		t.Fatal("release did not cancel the old epoch stream")
	}
	upstream.Release()
	view = service.views[viewID]
	if view == nil || !view.bindingReleased || view.state != viewOpen || view.workspacePath != workspacePath || view.directory != directory {
		t.Fatalf("released view was not preserved: %#v", view)
	}
	if _, err := os.Stat(workspacePath); err != nil || manager.closeCalls != 0 {
		t.Fatalf("release removed managed resources: workspace stat error=%v close calls=%d", err, manager.closeCalls)
	}
	if view.lastProofAt != proofAt || !view.bindingExpiresAt.Equal(expiresAt) {
		t.Fatalf("release changed lease baseline: proof=%s expiry=%s", view.lastProofAt, view.bindingExpiresAt)
	}
	summary := released.GetViews()[0]
	if !summary.GetBindingReleased() || summary.GetChatSpaceId() != spaceID {
		t.Fatalf("released summary = %v", summary)
	}
	if _, err := service.ResolveView(context.Background(), testViewRequest(viewID, opened.GetBindingEpoch())); err == nil {
		t.Fatal("released epoch still resolved")
	}
	if stale := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false)); stale.GetOk() || stale.GetCode() != "STALE_BINDING" {
		t.Fatalf("released epoch command = %v", stale)
	}

	service.ApplyLease(&protocol.IdeLease{Bindings: []*protocol.IdeLeaseBinding{{
		ViewId: stringPointer(viewID), BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()),
	}}}, leaseTime.Add(time.Minute))
	if !view.lastProofAt.Equal(proofAt) || !view.bindingExpiresAt.Equal(expiresAt) {
		t.Fatal("late lease proof renewed a released binding")
	}

	resume := openCommandForTest(root, viewID, "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.EventNodeId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resume.ChatSpaceId = stringPointer(spaceID)
	resumed := service.HandleCommand(context.Background(), resume)
	if !resumed.GetOk() || resumed.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("same-scope resume = %v", resumed)
	}
	if got := service.views[viewID]; got.bindingReleased || got.workspacePath != workspacePath || got.directory != directory {
		t.Fatalf("resume did not restore original view: %#v", got)
	}
	if stale := service.HandleCommand(context.Background(), viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false)); stale.GetOk() || stale.GetCode() != "STALE_BINDING" {
		t.Fatalf("old epoch command = %v", stale)
	}
	staleRelease := service.HandleCommand(context.Background(), release)
	if !staleRelease.GetOk() || service.views[viewID].bindingReleased {
		t.Fatalf("stale release affected new binding: %v", staleRelease)
	}
}

// Release fences under s.mu, cancels the close wait, and never waits behind the per-view lock.
func TestReleaseConnectionCancelsNativeCloseWithoutViewLock(t *testing.T) {
	f := newExpiryFixture(t)
	opened, _ := f.openRoot()
	viewID := opened.GetViewId()
	unlock := f.service.viewLocks.Lock(viewID)
	f.service.mu.Lock()
	view := f.service.views[viewID]
	cancelClose := make(chan struct{})
	view.nativeCloseCancel = func(error) { close(cancelClose) }
	f.service.mu.Unlock()

	command := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: stringPointer(opened.GetEventNodeId()),
		ConnectionId:             stringPointer(opened.GetConnectionId()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	result := make(chan *protocol.IdeResult, 1)
	go func() { result <- f.service.HandleCommand(context.Background(), command) }()
	select {
	case got := <-result:
		if !got.GetOk() || !f.service.views[viewID].bindingReleased {
			t.Fatalf("release did not commit while view lock was held: %v", got)
		}
	case <-time.After(time.Second):
		unlock()
		t.Fatal("connection release waited for the per-view lock")
	}
	select {
	case <-cancelClose:
	case <-time.After(time.Second):
		unlock()
		t.Fatal("release did not cancel the registered native-close wait")
	}
	if _, err := f.service.requestNativeClose(context.Background(), view, opened.GetBindingEpoch()); err == nil {
		unlock()
		t.Fatal("released binding registered a new native-close wait")
	}
	f.service.mu.Lock()
	stillRegistered := view.nativeCloseCancel != nil
	f.service.mu.Unlock()
	unlock()
	if stillRegistered {
		t.Fatal("rejected native close left a cancellation hook behind")
	}
}

// A release racing native re-registration is committed on the new epoch without exposing it as active.
func TestReleaseDuringResumeMarksCommittedEpochReleased(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	oldRelease := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: stringPointer(opened.GetEventNodeId()),
		ConnectionId:             stringPointer(opened.GetConnectionId()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	if result := f.service.HandleCommand(context.Background(), oldRelease); !result.GetOk() {
		t.Fatalf("initial connection release = %v", result)
	}
	resume := openCommandForTest(root, opened.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.EventNodeId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	registered, continueRegistration := make(chan struct{}), make(chan struct{})
	f.manager.registerHook = func() { close(registered); <-continueRegistration }
	openedAgain := make(chan *protocol.IdeResult, 1)
	go func() { openedAgain <- f.service.HandleCommand(context.Background(), resume) }()
	select {
	case <-registered:
	case <-time.After(time.Second):
		close(continueRegistration)
		t.Fatal("resume did not reach native registration")
	}
	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: resume.EventNodeId,
		ConnectionId:             resume.ConnectionId,
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	released := f.service.HandleCommand(context.Background(), release)
	if !released.GetOk() {
		close(continueRegistration)
		t.Fatalf("release during resume = %v", released)
	}
	close(continueRegistration)
	result := <-openedAgain
	if !result.GetOk() || result.GetBindingEpoch() <= opened.GetBindingEpoch() {
		t.Fatalf("resume after racing release = %v", result)
	}
	state := f.service.GetViewState(opened.GetViewId())
	view := f.service.views[opened.GetViewId()]
	if !state.GetBindingReleased() || !view.bindingReleased || view.bindingEpoch != result.GetBindingEpoch() {
		t.Fatalf("committed rebind was not immediately released: summary=%v view=%#v", state, view)
	}
	if _, err := f.service.ResolveView(context.Background(), testViewRequest(opened.GetViewId(), result.GetBindingEpoch())); err == nil {
		t.Fatal("release racing resume left the new epoch accessible")
	}
}

// Revocation racing RESUME fences the candidate epoch and follows that same operation into cleanup.
func TestRevokeDuringResumeFencesNewEpoch(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	oldRelease := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: stringPointer(opened.GetEventNodeId()),
		ConnectionId:             stringPointer(opened.GetConnectionId()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	if result := f.service.HandleCommand(context.Background(), oldRelease); !result.GetOk() {
		t.Fatalf("initial connection release = %v", result)
	}
	resume := openCommandForTest(root, opened.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.EventNodeId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	registered, continueRegistration := make(chan struct{}), make(chan struct{})
	f.manager.registerHook = func() { close(registered); <-continueRegistration }
	resumed := make(chan *protocol.IdeResult, 1)
	go func() { resumed <- f.service.HandleCommand(context.Background(), resume) }()
	select {
	case <-registered:
	case <-time.After(time.Second):
		close(continueRegistration)
		t.Fatal("resume did not reach native registration")
	}
	revoke := &protocol.IdeCommand{
		Action: protocol.IdeAction_REVOKE_VIEW_ACCESS, ViewId: stringPointer(opened.GetViewId()),
		BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	revoked := make(chan *protocol.IdeResult, 1)
	go func() { revoked <- f.service.HandleCommand(context.Background(), revoke) }()
	deadline := time.After(time.Second)
	for {
		f.service.mu.Lock()
		accessRevoking := f.service.views[opened.GetViewId()].accessRevoking
		f.service.mu.Unlock()
		if accessRevoking {
			break
		}
		select {
		case <-deadline:
			close(continueRegistration)
			t.Fatal("revoke did not fence the in-flight rebind")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	close(continueRegistration)
	resumeResult := <-resumed
	if !resumeResult.GetOk() || !resumeResult.GetViews()[0].GetBindingReleased() {
		t.Fatalf("resume did not publish fenced candidate epoch: %v", resumeResult)
	}
	select {
	case <-revoked:
	case <-time.After(time.Second):
		t.Fatal("revoke did not follow the candidate epoch into cleanup")
	}
	view := f.service.views[opened.GetViewId()]
	if view == nil || view.bindingEpoch != resumeResult.GetBindingEpoch() || !view.bindingReleased || view.state != viewClosing {
		t.Fatalf("revoke lost the candidate epoch: %#v", view)
	}
}

// RESUME cannot transfer a view to another personal or shared-space authorization scope.
func TestResumeRequiresSameChatSpaceScope(t *testing.T) {
	const (
		viewID  = "11111111-1111-4111-8111-111111111111"
		spaceID = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
	)
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	root := t.TempDir()
	open := openCommandForTest(root, viewID, "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	open.ChatSpaceId = stringPointer(spaceID)
	opened := service.HandleCommand(context.Background(), open)
	if !opened.GetOk() {
		t.Fatalf("open reply = %v", opened)
	}
	resume := openCommandForTest(root, viewID, "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.EventNodeId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	if result := service.HandleCommand(context.Background(), resume); result.GetOk() || result.GetCode() != "VIEW_OWNED_BY_OTHER_SESSION" {
		t.Fatalf("different-scope resume = %v", result)
	}
}

// Revocation drains the binding, requires complete recovery proof, then uses the expired cleanup mode.
func TestRevokeViewAccessSafelyClosesAndIsolatesOnMissingProof(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	f.host(opened, root, dirtySnapshot(root))
	command := &protocol.IdeCommand{
		Action: protocol.IdeAction_REVOKE_VIEW_ACCESS, ViewId: stringPointer(opened.GetViewId()),
		BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	result := f.service.HandleCommand(context.Background(), command)
	if !result.GetOk() {
		t.Fatalf("revoke reply = %v", result)
	}
	if calls, modes := f.closeCalls(); calls != 1 || modes[0] != ManagedViewCloseExpired {
		t.Fatalf("revoke cleanup calls=%d modes=%v", calls, modes)
	}
	if view := f.service.GetViewState(opened.GetViewId()); view != nil {
		t.Fatalf("revoked view remains: %v", view)
	}
	backup, err := ReadRecoveryBackup(f.cfg, opened.GetViewId(), defaultRecoveryQuota)
	if err != nil || backup == nil || !backup.Complete || len(backup.Documents) != 1 {
		t.Fatalf("revoke recovery backup=%#v err=%v", backup, err)
	}

	blocked := f.openSibling(root)
	failed := &protocol.IdeCommand{
		Action: protocol.IdeAction_REVOKE_VIEW_ACCESS, ViewId: stringPointer(blocked.GetViewId()),
		BrowserSessionId: stringPointer(blocked.GetBrowserSessionId()), BindingEpoch: int64Pointer(blocked.GetBindingEpoch()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	second := f.service.HandleCommand(context.Background(), failed)
	if second.GetOk() {
		t.Fatal("revoke without a complete snapshot was reported as successful cleanup")
	}
	state := f.service.GetViewState(blocked.GetViewId())
	if state == nil || state.GetState() != protocol.IdeViewState_CLOSING || !f.service.views[blocked.GetViewId()].bindingReleased {
		t.Fatalf("failed revoke did not retain an isolated CLOSING view: %v", state)
	}
	if calls, _ := f.closeCalls(); calls != 1 {
		t.Fatalf("revocation without proof attempted host cleanup: calls=%d", calls)
	}
	resume := openCommandForTest(root, blocked.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(blocked.GetBindingEpoch())
	if response := f.service.HandleCommand(context.Background(), resume); response.GetOk() {
		t.Fatal("incompletely revoked view accepted RESUME")
	}
}

// Revocation fences native-close admission before waiting for the view operation lock.
func TestRevokeFencesNativeCloseBeforeViewLock(t *testing.T) {
	f := newExpiryFixture(t)
	opened, _ := f.openRoot()
	viewID := opened.GetViewId()
	unlock := f.service.viewLocks.Lock(viewID)
	command := &protocol.IdeCommand{
		Action: protocol.IdeAction_REVOKE_VIEW_ACCESS, ViewId: stringPointer(viewID),
		BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(opened.GetBindingEpoch()),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	revoked := make(chan *protocol.IdeResult, 1)
	go func() { revoked <- f.service.HandleCommand(context.Background(), command) }()
	deadline := time.After(time.Second)
	for {
		f.service.mu.Lock()
		view := f.service.views[viewID]
		revoking := view.accessRevoking
		f.service.mu.Unlock()
		if revoking {
			break
		}
		select {
		case <-deadline:
			unlock()
			t.Fatal("revocation did not fence access before waiting for the view lock")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	f.service.mu.Lock()
	view := f.service.views[viewID]
	f.service.mu.Unlock()
	if _, err := f.service.requestNativeClose(context.Background(), view, opened.GetBindingEpoch()); err == nil {
		unlock()
		t.Fatal("revoking binding admitted a native-close wait")
	}
	f.service.mu.Lock()
	registered := view.nativeCloseCancel != nil
	f.service.mu.Unlock()
	unlock()
	if registered {
		t.Fatal("rejected native close left a cancellation hook behind")
	}
	select {
	case <-revoked:
	case <-time.After(time.Second):
		t.Fatal("revoke operation did not finish after releasing the view lock")
	}
	state := f.service.GetViewState(viewID)
	if state == nil || state.GetState() != protocol.IdeViewState_CLOSING || !f.service.views[viewID].bindingReleased {
		t.Fatalf("failed revoke did not retain isolated view: %v", state)
	}
}

func testViewRequest(viewID string, epoch int64) transport.ViewRequest {
	return transport.ViewRequest{ViewID: viewID, BindingEpoch: epoch, Mode: "http", Method: "GET", Path: "/"}
}
