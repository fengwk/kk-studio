package runtime

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/update"
)

// Validates update command framing, version idempotency, and protected-execution rejection.
func TestRuntimeHandleUpdateAdmissionEdges(t *testing.T) {
	r, connection := newReadyRuntimeForTest(t, runtimeOptionsForTest(t))
	handle := func(envelope *protocol.Envelope, want protocol.MessageType) *protocol.Envelope {
		t.Helper()
		before := len(connection.frames())
		if err := r.handleUpdate(context.Background(), envelope); err != nil {
			t.Fatal(err)
		}
		frames := connection.frames()[before:]
		if len(frames) != 1 || frames[0].MessageType != want {
			t.Fatalf("want one %v, got %v", want, frames)
		}
		return frames[0]
	}
	unknown := updateEnvelope("123e4567-e89b-42d3-a456-426614174001", "2.0.0")
	unknown.GetUpdate().ProtoReflect().SetUnknown([]byte{0x20, 0x01})
	for _, envelope := range []*protocol.Envelope{{}, updateEnvelope("bad", "2.0.0"), unknown} {
		if msg := handle(envelope, protocol.MessageType_ERROR).GetError().GetMessage(); msg != "invalid update command" {
			t.Fatalf("invalid command %v: message = %q", envelope, msg)
		}
	}
	valid := updateEnvelope(testUpdateOperationID, "1.0.0")
	r.options.DaemonVersion = "1.0.0"
	if handle(valid, protocol.MessageType_RUNTIME_STATUS).GetRuntimeStatus().GetRuntimeStatus().GetStatus() == nil {
		t.Fatal("same-version response missing status")
	}
	r.options.Update = &testUpdateRunner{}
	r.options.DaemonVersion = "0.9.0"
	r.callsMu.Lock()
	r.calls["protected"] = &runningCall{cancel: func() {}}
	r.callsMu.Unlock()
	result := handle(updateEnvelope(testUpdateOperationID, "2.0.0"), protocol.MessageType_UPDATE_RESULT).GetUpdateResult()
	if result.GetOperationId() != testUpdateOperationID || result.GetPhase() != protocol.UpdatePhase_UPDATE_FAILED || result.GetMessage() != "update is busy: protected execution is still running" {
		t.Fatalf("busy update receipt = %v", result)
	}
	r.callsMu.Lock()
	delete(r.calls, "protected")
	r.callsMu.Unlock()
}

// Exercises runner stop, error, and non-PREPARED completion paths.
func TestRuntimeExecuteUpdateFailureBranches(t *testing.T) {
	cases := []struct {
		name    string
		runner  *testUpdateRunner
		wantMsg string
	}{
		{"stop error", &testUpdateRunner{stopError: errors.New("IDE shutdown failed")}, "IDE shutdown failed"},
		{"blank stop error", &testUpdateRunner{stopError: errors.New("  ")}, "managed update failed"},
		{"runner error", &testUpdateRunner{runError: errors.New("installer failed")}, "installer failed"},
		{"blank failed outcome", &testUpdateRunner{outcome: update.Outcome{Phase: update.PhaseFailed}}, "managed update failed"},
		{"unexpected phase", &testUpdateRunner{outcome: update.Outcome{Phase: update.PhaseAccepted}}, "managed update failed"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			o := runtimeOptionsForTest(t)
			o.Update = tc.runner
			r, connection := newReadyRuntimeForTest(t, o)
			command := updateCommandForTest()
			if _, err := r.updateOps.Decide(command, "1.0.0", true, ""); err != nil {
				t.Fatal(err)
			}
			if err := r.status.BeginUpdate(command.TargetVersion); err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(context.Background())
			r.wg.Add(1)
			go r.runUpdate(ctx, cancel, command, config.DaemonConfig{DeploymentID: testDeploymentID, EnvironmentID: testEnvironmentID})
			r.wg.Wait()
			frames := connection.frames()
			var message string
			for _, frame := range frames {
				if frame.MessageType == protocol.MessageType_UPDATE_RESULT && frame.GetUpdateResult().GetPhase() == protocol.UpdatePhase_UPDATE_FAILED {
					message = frame.GetUpdateResult().GetMessage()
				}
			}
			if message != tc.wantMsg {
				t.Fatalf("failed update message=%q, want %q; frames=%+v", message, tc.wantMsg, frames)
			}
			if _, active := r.updateOps.Active(); active {
				t.Fatal("failed update retained admission")
			}
			if resumes := tc.runner.resumeCalls.Load(); resumes != 1 {
				t.Fatalf("resumes after update failure = %d, want 1", resumes)
			}
			if tc.runner.stopError != nil && tc.runner.runCalls.Load() != 0 {
				t.Fatal("installer ran despite a failed stop")
			}
		})
	}
}

// Resends the latest receipt and releases a prepared permit exactly through the permit boundary.
func TestRuntimeResendsUpdateReceiptsAndReportsPermitErrors(t *testing.T) {
	r, connection := newReadyRuntimeForTest(t, runtimeOptionsForTest(t))
	if err := r.resendUpdateReceipt(); err != nil {
		t.Fatal(err)
	}
	command := updateCommandForTest()
	if _, err := r.updateOps.Decide(command, "1.0.0", true, ""); err != nil {
		t.Fatal(err)
	}
	if err := r.resendUpdateReceipt(); err != nil {
		t.Fatal(err)
	}
	if _, ok := r.updateOps.Complete(command.OperationID, update.PhasePrepared, "ready"); !ok {
		t.Fatal("could not retain prepared operation")
	}
	permitErr := errors.New("permit write failed")
	var reports atomic.Int32
	r.options.ReportError = func(err error) {
		if errors.Is(err, permitErr) {
			reports.Add(1)
		}
	}
	r.updatePermit = func() error { return permitErr }
	if err := r.resendUpdateReceipt(); err != nil {
		t.Fatal(err)
	}
	if reports.Load() != 1 || countUpdatePhase(connection.frames(), protocol.UpdatePhase_UPDATE_PREPARED) != 1 {
		t.Fatalf("permit reports=%d frames=%+v", reports.Load(), connection.frames())
	}
	if err := r.sendUpdateReceipt(update.Receipt{Phase: update.Phase("invalid")}); err == nil || err.Error() != "invalid update receipt phase" {
		t.Fatalf("invalid receipt phase error = %v", err)
	}
	if firstError(nil, nil) != nil || firstError(nil, permitErr) != permitErr {
		t.Fatal("firstError did not preserve the first failure")
	}
}
