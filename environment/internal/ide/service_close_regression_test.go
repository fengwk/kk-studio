package ide

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestForceCloseHungHostAndContinueAfterWorkspaceRemovalFailure(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	viewID, epoch := opened.GetViewId(), opened.GetBindingEpoch()
	f.service.mu.Lock()
	f.service.views[viewID].forceAllowed = true
	f.service.mu.Unlock()
	stream, status, message := f.bridge.admitStream(viewID, epoch, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", []string{root})
	if stream == nil {
		t.Fatalf("host admission: %d %s", status, message)
	}
	path := opened.GetWorkspacePath()
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0o700); err != nil {
		t.Fatal(err)
	}
	blocker := filepath.Join(path, "blocker")
	if err := os.WriteFile(blocker, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	force := viewCommandForTest(protocol.IdeAction_CLOSE_VIEW, opened, true)
	result := f.service.HandleCommand(ctx, force) // The host never answers.
	if result.GetOk() || result.GetCode() != "CLEANUP_FAILED" || f.manager.closeCalls != 1 {
		t.Fatalf("force close = %v; native close calls = %d", result, f.manager.closeCalls)
	}
	select {
	case frame := <-stream.messages:
		var command BridgeCommand
		if err := json.Unmarshal(frame, &command); err != nil || command.Op != "snapshot" {
			t.Fatalf("unexpected bridge command: %q (%v)", frame, err)
		}
	default:
		t.Fatal("no best-effort snapshot attempted")
	}
	if len(stream.messages) != 0 || f.bridge.IsConnected(viewID, epoch) || f.service.CanStartUpdate() {
		t.Fatal("force close queried the host again, left it bound, or freed capacity before cleanup")
	}
	if err := os.Remove(blocker); err != nil {
		t.Fatal(err)
	}
	result = f.service.HandleCommand(ctx, force)
	if !result.GetOk() || f.manager.closeCalls != 1 || !f.service.CanStartUpdate() {
		t.Fatalf("cleanup continuation = %v; native close calls = %d", result, f.manager.closeCalls)
	}
}

func TestOverlappingExitNotificationsReleaseCrashRecoveryLatch(t *testing.T) {
	f := newExpiryFixture(t)
	opened, _ := f.openRoot()
	gate, started := make(chan struct{}), make(chan struct{})
	f.manager.mu.Lock()
	f.manager.stopGate, f.manager.stopStarted = gate, started
	generation := f.manager.generation
	f.manager.mu.Unlock()
	f.service.processExited(generation)
	f.service.mu.Lock()
	done := f.service.crashRecovery
	f.service.mu.Unlock()
	select {
	case <-started:
	case <-time.After(time.Second):
		close(gate)
		t.Fatal("crash recovery did not enter Stop")
	}
	f.service.processExitFailed(generation+1, context.Canceled)
	close(gate)
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("overlapping crash recovery did not finish")
	}
	if !f.service.CanStartUpdate() || f.service.GetViewState(opened.GetViewId()) != nil {
		t.Fatal("crash recovery leaked its latch or the invalidated view")
	}
	f.manager.mu.Lock()
	calls := f.manager.stopCalls
	f.manager.mu.Unlock()
	if calls != 2 {
		t.Fatalf("Stop calls = %d, want one per observed exit", calls)
	}
}

func TestReleasedViewExpiresWithLocalDraftProof(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	f.host(opened, root, cleanSnapshot())
	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: opened.EventNodeId,
		ConnectionId: opened.ConnectionId, ExpectedDaemonInstanceId: stringPointer("99999999-9999-4999-8999-999999999999"),
	}
	if reply := f.service.HandleCommand(context.Background(), release); !reply.GetOk() || f.service.GetViewState(opened.GetViewId()) == nil {
		t.Fatalf("release must retain the view: %v", reply)
	}
	f.clock.Advance(viewLeaseDuration)
	if state := f.service.GetViewState(opened.GetViewId()); state != nil {
		t.Fatalf("expiry did not reclaim disconnected view with complete local draft proof: %v", state)
	}
}

func TestRevocationCanContinueAfterNativeCloseFailure(t *testing.T) {
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	f.host(opened, root, cleanSnapshot())
	f.manager.mu.Lock()
	f.manager.closeFailures = 1
	f.manager.mu.Unlock()
	ctx := context.Background()
	revoke := viewCommandForTest(protocol.IdeAction_REVOKE_VIEW_ACCESS, opened, false)
	if reply := f.service.HandleCommand(ctx, revoke); reply.GetOk() || reply.GetCode() != "CLEANUP_FAILED" {
		t.Fatalf("unconfirmed close was reported as complete: %v", reply)
	}
	if state := f.service.GetViewState(opened.GetViewId()); state.GetState() != protocol.IdeViewState_CLOSING || !state.GetBindingReleased() {
		t.Fatalf("native close failure did not preserve the fence: %v", state)
	}
	// The first attempt proved the view had no drafts. Continuation needs native
	// cleanup, not another host response.
	f.bridge.Revoke(opened.GetViewId(), opened.GetBindingEpoch())
	if reply := f.service.HandleCommand(ctx, revoke); !reply.GetOk() || f.service.GetViewState(opened.GetViewId()) != nil {
		t.Fatalf("revocation could not continue cleanup: %v", reply)
	}
}

func TestDirectoryConfirmationAfterConnectionRelease(t *testing.T) {
	testDirectoryConfirmationAndRelease(t, false)
}

func TestConnectionReleaseAfterDirectoryConfirmation(t *testing.T) {
	testDirectoryConfirmationAndRelease(t, true)
}

func testDirectoryConfirmationAndRelease(t *testing.T, confirmFirst bool) {
	t.Helper()
	f := newExpiryFixture(t)
	opened, root := f.openRoot()
	viewID, epoch := opened.GetViewId(), opened.GetBindingEpoch()
	next, err := CanonicalDirectory(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	oldHost := "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	stream, status, message := f.bridge.admitStream(viewID, epoch, oldHost, []string{root})
	if stream == nil {
		t.Fatalf("host admission: %d %s", status, message)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	change := viewCommandForTest(protocol.IdeAction_CHANGE_DIRECTORY, opened, false)
	change.Directory = stringPointer(next)
	changed := make(chan *protocol.IdeResult, 1)
	go func() { changed <- f.service.HandleCommand(ctx, change) }()
	select {
	case <-stream.messages:
	case <-ctx.Done():
		t.Fatal("directory change was not delivered")
	}
	release := func() {
		if reply := f.service.HandleCommand(ctx, &protocol.IdeCommand{
			Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: opened.EventNodeId,
			ConnectionId: opened.ConnectionId, ExpectedDaemonInstanceId: change.ExpectedDaemonInstanceId,
		}); !reply.GetOk() {
			t.Fatalf("release = %v", reply)
		}
	}
	confirm := func() {
		if target, status, message := f.bridge.admitStream(viewID, epoch, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", []string{next}); target == nil {
			t.Fatalf("target admission: %d %s", status, message)
		}
	}
	awaitChange := func(wantCode string) {
		select {
		case reply := <-changed:
			if reply.GetOk() || reply.GetCode() != wantCode {
				t.Fatalf("released change = %v, want %s", reply, wantCode)
			}
		case <-ctx.Done():
			t.Fatal("released change did not settle")
		}
	}
	if confirmFirst {
		func() {
			// Keep the on-disk commit behind release even though the bridge has confirmed.
			f.service.workspaceMu.Lock()
			defer f.service.workspaceMu.Unlock()
			confirm()
			release()
		}()
		awaitChange("VIEW_GONE")
	} else {
		release()
		awaitChange("OUTCOME_UNKNOWN")
		reconciled := make(chan struct{})
		f.bridge.OnDirectoryReconciled(func(id string, epoch int64, operation, directory string) {
			f.service.reconcileDirectoryChange(id, epoch, operation, directory)
			close(reconciled)
		})
		confirm()
		select {
		case <-reconciled:
		case <-ctx.Done():
			t.Fatal("confirmed directory did not reconcile")
		}
	}
	if state := f.service.GetViewState(viewID); state.GetDirectory() != next || !state.GetBindingReleased() {
		t.Fatalf("released view did not persist the confirmed directory: %v", state)
	}
	assertWorkspaceFolder(t, opened.GetWorkspacePath(), next)
	resume := openCommandForTest(next, viewID, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
	resume.Mode = protocol.IdeOpenMode_RESUME
	resume.ExpectedBindingEpoch = int64Pointer(epoch)
	resume.ConnectionId = stringPointer("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2")
	if result := f.service.HandleCommand(ctx, resume); !result.GetOk() || result.GetBindingEpoch() <= epoch {
		t.Fatalf("resume in the confirmed directory = %v", result)
	}
}
