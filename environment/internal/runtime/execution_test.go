package runtime

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// The INVOKE boundary carries the Studio-authorized cwd into the capability call.
func TestAdmitInvokeCarriesExecutionCWD(t *testing.T) {
	r, err := NewRuntime(RuntimeOptions{
		EnvironmentID:     testEnvironmentID,
		Connections:       fixedConnectionFactory{connection: newTestConnection()},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
		Capabilities: map[string]CapabilityExecutor{"process.exec": func(context.Context, CapabilityCall, CapabilityContext) (CapabilityResult, error) {
			return CapabilityResult{}, nil
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	envelope := &protocol.Envelope{Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{
		CapabilityId: stringPtr("process.exec"), ArgumentsJson: stringPtr(`{"command":"true"}`),
		TimeoutMillis: int64Ptr(0), MaxOutputBytes: int64Ptr(1024), ImageInputTier: imageTierPtr(protocol.ImageInputTier_P720),
		Execution: &protocol.ExecutionIdentity{ExecutionId: 9007199254740993, ControlId: 9007199254740994, EnvironmentOwner: true, Cwd: "/session/project"},
	}}}
	call, _, admitted, err := r.admitInvoke(testInvocationID, envelope)
	if !admitted || err != nil {
		t.Fatalf("process invoke was not admitted: %v", err)
	}
	if !call.Execution.EnvironmentOwner || call.Execution.CWD != "/session/project" {
		t.Fatalf("capability execution cwd = %q", call.Execution.CWD)
	}
}

// Correlates an execution result with its fresh call ID and preserves execution identity.
func TestForwardExecutionCorrelatesStudioResult(t *testing.T) {
	connection := newTestConnection()
	r, err := NewRuntime(RuntimeOptions{
		EnvironmentID:     testEnvironmentID,
		Connections:       fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
	})
	if err != nil {
		t.Fatal(err)
	}
	active := r.attachConnection(connection)
	r.mu.Lock()
	r.ready, r.bound = true, true
	r.mu.Unlock()
	resultCh := make(chan json.RawMessage, 1)
	errorCh := make(chan error, 1)
	go func() {
		result, callErr := r.ForwardExecution(context.Background(), executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, EnvironmentOwner: true, CWD: "/session/cwd"}, executionipc.Request{Operation: executionipc.SpaceShow})
		resultCh <- result
		errorCh <- callErr
	}()
	deadline := time.After(time.Second)
	var sent *protocol.Envelope
	for sent == nil {
		select {
		case <-deadline:
			t.Fatal("execution call was not sent")
		default:
			connection.mu.Lock()
			if len(connection.out) > 0 {
				sent = connection.out[len(connection.out)-1]
			}
			connection.mu.Unlock()
			time.Sleep(time.Millisecond)
		}
	}
	if sent.GetExecutionCall().GetExecution().GetEnvironmentOwner() || sent.MessageType != protocol.MessageType_EXECUTION_CALL || sent.GetExecutionCall().GetExecution().GetExecutionId() != 9007199254740993 || sent.GetExecutionCall().GetExecution().GetControlId() != 9007199254740994 || sent.GetExecutionCall().GetExecution().GetCwd() != "/session/cwd" {
		t.Fatalf("execution call = %v", sent)
	}
	if err := r.handleExecutionResult(active, &protocol.Envelope{
		MessageType: protocol.MessageType_EXECUTION_RESULT, InvocationId: sent.InvocationId,
		Payload: &protocol.Envelope_ExecutionResult{ExecutionResult: &protocol.ExecutionResult{Outcome: &protocol.ExecutionResult_ResultJson{ResultJson: `{"ok":true}`}}},
	}); err != nil {
		t.Fatal(err)
	}
	select {
	case result := <-resultCh:
		if string(result) != `{"ok":true}` {
			t.Fatalf("result = %s", result)
		}
	case <-time.After(time.Second):
		t.Fatal("forwarded call did not complete")
	}
	if err := <-errorCh; err != nil {
		t.Fatal(err)
	}
	r.dropConnection(active)
}

// Disconnecting a control generation ends its outstanding execution call without replay.
func TestForwardExecutionStopsOnDisconnect(t *testing.T) {
	connection := newTestConnection()
	r, err := NewRuntime(RuntimeOptions{
		EnvironmentID:     testEnvironmentID,
		Connections:       fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID),
	})
	if err != nil {
		t.Fatal(err)
	}
	active := r.attachConnection(connection)
	r.mu.Lock()
	r.ready, r.bound = true, true
	r.mu.Unlock()
	done := make(chan error, 1)
	go func() {
		_, callErr := r.ForwardExecution(context.Background(), executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, EnvironmentOwner: true, CWD: "/session/cwd"}, executionipc.Request{Operation: executionipc.SpaceShow})
		done <- callErr
	}()
	deadline := time.After(time.Second)
	for !connection.sent(protocol.MessageType_EXECUTION_CALL) {
		select {
		case <-deadline:
			t.Fatal("execution call was not sent")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	if err := r.dropConnection(active); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("disconnected execution call succeeded")
		}
	case <-time.After(time.Second):
		t.Fatal("disconnected execution call remained blocked")
	}
}
