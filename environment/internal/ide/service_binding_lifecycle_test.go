package ide

import (
	"context"
	"math"
	"os"
	"strconv"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

func TestReleaseConnectionRevisionCapacity(t *testing.T) {
	for _, remaining := range []int64{1, 2} {
		t.Run(strconv.FormatInt(remaining, 10), func(t *testing.T) {
			ctx := context.Background()
			first := openCommandForTest(t.TempDir(), "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
			second := openCommandForTest(t.TempDir(), "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
			bridge, err := NewBridge()
			if err != nil {
				t.Fatal(err)
			}
			defer bridge.Close(ctx)
			s, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
				DaemonInstanceID: first.GetExpectedDaemonInstanceId(), Bridge: bridge, Manager: &fakeCodeServerManager{}, MaxViews: 2,
			})
			if err != nil {
				t.Fatal(err)
			}
			defer s.Close(ctx)
			streams := make(map[string]context.Context)
			for _, cmd := range []*protocol.IdeCommand{first, second} {
				opened := s.HandleCommand(ctx, cmd)
				if !opened.GetOk() {
					t.Fatal(opened)
				}
				upstream, err := s.ResolveView(ctx, testViewRequest(cmd.GetViewId(), opened.GetBindingEpoch()))
				if err != nil {
					t.Fatal(err)
				}
				defer upstream.Release()
				streams[cmd.GetViewId()] = upstream.Context
			}
			s.mu.Lock()
			s.revision = math.MaxInt64 - remaining
			s.mu.Unlock()
			result := s.HandleCommand(ctx, &protocol.IdeCommand{Action: protocol.IdeAction_RELEASE_CONNECTION,
				EventNodeId: first.EventNodeId, ConnectionId: first.ConnectionId, ExpectedDaemonInstanceId: first.ExpectedDaemonInstanceId})
			wantRelease := remaining == 2
			if result.GetOk() != wantRelease || (!wantRelease && result.GetCode() != "BUSY") {
				t.Fatal(result)
			}
			s.mu.Lock()
			defer s.mu.Unlock()
			for id, stream := range streams {
				view := s.views[id]
				if view == nil || view.state != viewOpen || view.bindingReleased != wantRelease || (stream.Err() != nil) != wantRelease {
					t.Errorf("view %s: want released=%v, stream err=%v", id, wantRelease, stream.Err())
				}
			}
			wantRevision := math.MaxInt64 - remaining
			if wantRelease {
				wantRevision += 2
			}
			if s.revision != wantRevision {
				t.Errorf("revision=%d want %d", s.revision, wantRevision)
			}
		})
	}
}

// A connection release revokes only its old epoch and preserves the managed view for same-scope RESUME.
func TestReleaseConnectionPreservesViewAndAllowsSameScopeResume(t *testing.T) {
	const (
		daemonID = "99999999-9999-4999-8999-999999999999"
		viewID   = "11111111-1111-4111-8111-111111111111"
		spaceID  = 9007199254740993
	)
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
		DaemonInstanceID: daemonID, Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())

	root := t.TempDir()
	open := openCommandForTest(root, viewID, "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	open.ChatSpaceId = int64Pointer(spaceID)
	opened := service.HandleCommand(context.Background(), open)
	if !opened.GetOk() {
		t.Fatalf("open reply = %v", opened)
	}
	view := service.views[viewID]
	workspacePath, directory := view.workspacePath, view.directory
	service.ApplyLease(viewID, uint64(opened.GetBindingEpoch()))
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

	service.ApplyLease(viewID, uint64(opened.GetBindingEpoch()))
	if !view.lastProofAt.Equal(proofAt) || !view.bindingExpiresAt.Equal(expiresAt) {
		t.Fatal("renewed grant renewed a released binding")
	}

	resume := openCommandForTest(root, viewID, "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.EventNodeId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
	resume.ChatSpaceId = int64Pointer(spaceID)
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

// A pending B release cannot release A when B's native registration conclusively leaves A in place.
func TestReleaseDuringFailedResumePreservesExpiredOldBinding(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	viewID, oldEpoch := opened.GetViewId(), opened.GetBindingEpoch()
	oldExpiry := f.service.views[viewID].bindingExpiresAt
	f.clock.advanceTime(viewLeaseDuration)

	resume := openCommandForTest(root, viewID, "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.EventNodeId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(oldEpoch)
	enteredRegistration, finishRegistration := make(chan struct{}), make(chan struct{})
	f.manager.registerMode = "before-error"
	f.manager.registerBeforeHook = func() {
		close(enteredRegistration)
		<-finishRegistration
	}
	resumed := make(chan *protocol.IdeResult, 1)
	go func() { resumed <- f.service.HandleCommand(context.Background(), resume) }()
	select {
	case <-enteredRegistration:
	case <-time.After(time.Second):
		close(finishRegistration)
		t.Fatal("resume did not stop before the native registry write")
	}

	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: resume.EventNodeId,
		ConnectionId: resume.ConnectionId, ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	released := f.service.HandleCommand(context.Background(), release)
	if !released.GetOk() {
		close(finishRegistration)
		t.Fatalf("pending connection release = %v", released)
	}
	close(finishRegistration)
	result := <-resumed
	if result.GetOk() || result.GetCode() != "CLEANUP_FAILED" {
		t.Fatalf("native registration failure = %v", result)
	}

	f.manager.mu.Lock()
	native := f.manager.views[viewID]
	f.manager.mu.Unlock()
	if native.BindingEpoch != strconv.FormatInt(oldEpoch, 10) || native.State != ManagedViewOpen {
		t.Fatalf("native registry changed after failed registration: %#v", native)
	}
	f.service.mu.Lock()
	view := f.service.views[viewID]
	stillOld := view.bindingEpoch == oldEpoch && !view.bindingReleased && !view.bindingPending && !view.bindingReleasePending &&
		view.eventNode == opened.GetEventNodeId() && view.connectionID == opened.GetConnectionId() &&
		view.bindingExpiresAt.Equal(oldExpiry) && !f.clock.Now().Before(view.bindingExpiresAt)
	f.service.mu.Unlock()
	if !stillOld {
		t.Fatalf("failed B resume changed expired A binding or its lease: %#v", view)
	}

	f.bridge.mu.Lock()
	bridgeView := f.bridge.views[viewID]
	bridgePreserved := bridgeView != nil && bridgeView.epoch == oldEpoch && !bridgeView.released
	f.bridge.mu.Unlock()
	f.service.resolver.mu.Lock()
	resolverBinding := f.service.resolver.bindings[viewID]
	resolverPreserved := resolverBinding != nil && resolverBinding.epoch == oldEpoch
	f.service.resolver.mu.Unlock()
	if !bridgePreserved || !resolverPreserved {
		t.Fatalf("failed B resume cleaned A's bridge/resolver: bridge=%v resolver=%v", bridgePreserved, resolverPreserved)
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
	if resumeResult.GetOk() || resumeResult.GetCode() != "STALE_BINDING" || len(resumeResult.GetViews()) != 1 || !resumeResult.GetViews()[0].GetBindingReleased() {
		t.Fatalf("resume exposed a candidate epoch as usable: %v", resumeResult)
	}
	candidateEpoch := resumeResult.GetViews()[0].GetBindingEpoch()
	if candidateEpoch <= opened.GetBindingEpoch() {
		t.Fatalf("native candidate epoch was not reconciled: %v", resumeResult)
	}
	select {
	case <-revoked:
	case <-time.After(time.Second):
		t.Fatal("revoke did not follow the candidate epoch into cleanup")
	}
	view := f.service.GetViewState(opened.GetViewId())
	if view.GetBindingEpoch() != candidateEpoch || !view.GetBindingReleased() || view.GetState() != protocol.IdeViewState_CLOSING {
		t.Fatalf("revoke lost the candidate epoch: %v", view)
	}
}

// RESUME cannot transfer a view to another personal or shared-space authorization scope.
func TestResumeRequiresSameChatSpaceScope(t *testing.T) {
	const (
		viewID  = "11111111-1111-4111-8111-111111111111"
		spaceID = 9007199254740993
	)
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: &fakeCodeServerManager{},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())
	root := t.TempDir()
	open := openCommandForTest(root, viewID, "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
	open.ChatSpaceId = int64Pointer(spaceID)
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
	wantCloseCalls := 0
	if !recoveryDirectorySyncSupported {
		requireRevokeDeferredForDurability(t, f, opened, result)
	} else {
		wantCloseCalls = 1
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
	if state.GetState() != protocol.IdeViewState_CLOSING || !state.GetBindingReleased() {
		t.Fatalf("failed revoke did not retain an isolated CLOSING view: %v", state)
	}
	if calls, _ := f.closeCalls(); calls != wantCloseCalls {
		t.Fatalf("revocation without proof attempted host cleanup: calls=%d want %d", calls, wantCloseCalls)
	}
	resume := openCommandForTest(root, blocked.GetViewId(), "ffffffff-ffff-4fff-8fff-ffffffffffff")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(blocked.GetBindingEpoch())
	if response := f.service.HandleCommand(context.Background(), resume); response.GetOk() {
		t.Fatal("incompletely revoked view accepted RESUME")
	}
}

// Hold cleanup at the view lock and check admission at the public control, data and lease boundaries.
func TestRevokeFencesBindingBeforeViewLock(t *testing.T) {
	f := newExpiryFixture(t)
	s := f.service
	ctx := context.Background()
	opened, root := f.openRoot()
	f.host(opened, root, dirtySnapshot(root))
	viewID, epoch := opened.GetViewId(), opened.GetBindingEpoch()
	request := testViewRequest(viewID, epoch)
	upstream, err := s.ResolveView(ctx, request)
	if err != nil {
		t.Fatal(err)
	}
	defer upstream.Release()
	proofAt := f.clock.Now()
	s.ApplyLease(viewID, uint64(epoch))
	unlock := s.viewLocks.Lock(viewID)
	defer func() { unlock() }()
	nativeCtx, cancelNative := context.WithCancelCause(ctx)
	s.mu.Lock()
	view := s.views[viewID]
	expiresAt := view.bindingExpiresAt
	view.nativeCloseCancel = cancelNative
	s.mu.Unlock()
	command := &protocol.IdeCommand{
		Action: protocol.IdeAction_REVOKE_VIEW_ACCESS, ViewId: stringPointer(viewID),
		BrowserSessionId: stringPointer(opened.GetBrowserSessionId()), BindingEpoch: int64Pointer(epoch),
		ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	revoked := make(chan *protocol.IdeResult, 1)
	go func() { revoked <- s.HandleCommand(ctx, command) }()
	select {
	case <-nativeCtx.Done():
		if cause := context.Cause(nativeCtx); cause != errIDEAccessRevoked {
			t.Fatalf("native close canceled for the wrong reason: %v", cause)
		}
	case <-time.After(time.Second):
		t.Fatal("revocation did not cancel the native close before waiting for the view lock")
	}
	select {
	case <-revoked:
		t.Fatal("revocation finished without the view lock")
	default:
	}
	snapshot := s.HandleCommand(ctx, &protocol.IdeCommand{Action: protocol.IdeAction_LIST_VIEWS})
	if views := snapshot.GetViews(); !snapshot.GetOk() || snapshot.GetRevision() <= opened.GetRevision() ||
		len(views) != 1 || views[0].GetState() != protocol.IdeViewState_OPEN || !views[0].GetBindingReleased() {
		t.Errorf("internal snapshot must publish the access fence before cleanup: %v", snapshot)
	}
	if rejected, err := s.ResolveView(ctx, request); err == nil {
		rejected.Release()
		t.Error("revoking epoch still resolves")
	}
	select {
	case <-upstream.Context.Done():
	default:
		t.Error("revocation did not cancel the already admitted epoch stream")
	}
	s.ApplyLease(viewID, uint64(epoch)) // a renewed grant for the revoked binding
	s.mu.Lock()
	renewed := view.lastProofAt != proofAt || view.bindingExpiresAt != expiresAt || view.expiryTimer != nil
	s.mu.Unlock()
	if renewed {
		t.Error("grant for a revoked binding was accepted or left a live timer")
	}
	for _, bound := range []*protocol.IdeCommand{
		openCommandForTest(root, viewID, expiryTestClaimID), // previously cached successful claim
		viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, false),
	} {
		result := make(chan *protocol.IdeResult, 1)
		go func() { result <- s.HandleCommand(ctx, bound) }()
		select {
		case got := <-result:
			if got.GetOk() || got.GetCode() != "STALE_BINDING" {
				t.Errorf("revoking epoch admitted %s: %v", bound.GetAction(), got)
			}
		case <-time.After(time.Second):
			t.Errorf("revoking epoch waited for the view lock instead of rejecting %s", bound.GetAction())
		}
	}
	// A late physical disconnect must not tear down the recovery bridge that revocation still needs.
	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: stringPointer(opened.GetEventNodeId()),
		ConnectionId: stringPointer(opened.GetConnectionId()), ExpectedDaemonInstanceId: command.ExpectedDaemonInstanceId,
	}
	if got := s.HandleCommand(ctx, release); !got.GetOk() {
		t.Fatalf("late release failed: %v", got)
	}
	upstream.Release()
	unlock()
	unlock = func() {}
	select {
	case got := <-revoked:
		if !recoveryDirectorySyncSupported {
			requireRevokeDeferredForDurability(t, f, opened, got)
		} else if !got.GetOk() || s.GetViewState(viewID) != nil {
			t.Fatalf("revocation could not finish safe cleanup: %v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("revocation did not finish after releasing the stream and view lock")
	}
}

// Without durable recovery, revocation still fences access but must preserve the dirty view.
func requireRevokeDeferredForDurability(t *testing.T, f *expiryFixture, opened, result *protocol.IdeResult) {
	t.Helper()
	if result.GetOk() || result.GetCode() != "UNAVAILABLE" || result.GetMessage() != "recovery backup durability is not supported on this platform" {
		t.Fatalf("revoke reply did not report unavailable recovery durability: %v", result)
	}
	viewID, epoch := opened.GetViewId(), opened.GetBindingEpoch()
	if state := f.service.GetViewState(viewID); state.GetState() != protocol.IdeViewState_CLOSING || !state.GetBindingReleased() || state.GetBindingEpoch() != epoch {
		t.Fatalf("revoke did not retain an isolated CLOSING view: %v", state)
	}
	upstream, err := f.service.ResolveView(context.Background(), testViewRequest(viewID, epoch))
	if err == nil {
		upstream.Release()
	}
	if FailureCode(err) != "VIEW_GONE" {
		t.Fatalf("resolve revoked epoch = %v; want VIEW_GONE", err)
	}
	if calls, modes := f.closeCalls(); calls != 0 {
		t.Fatalf("revoke attempted host cleanup without durable recovery: calls=%d modes=%v", calls, modes)
	}
}

func testViewRequest(viewID string, epoch int64) transport.ViewRequest {
	return transport.ViewRequest{ViewID: viewID, BindingEpoch: epoch, Mode: "http", Method: "GET", Path: "/"}
}
