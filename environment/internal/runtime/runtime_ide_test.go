package runtime

import (
	"context"
	"fmt"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// IDE command admission stays bounded and returns a correlated BUSY receipt at capacity.
func TestRuntimeIDECommandInFlightLimit(t *testing.T) {
	ide := &blockingIDEAdmission{entered: make(chan struct{}, maxInFlightIDECommands), release: make(chan struct{}), canUpdate: true}
	options := runtimeOptionsForTest(t)
	options.IDE = ide
	r, connection := newReadyRuntimeForTest(t, options)
	defer r.ideWG.Wait()
	defer close(ide.release)
	for index := 1; index <= maxInFlightIDECommands; index++ {
		if err := r.handle(context.Background(), ideCommandFrame(index, protocol.IdeAction_LIST_VIEWS, nil)); err != nil {
			t.Fatalf("accept IDE command %d: %v", index, err)
		}
	}
	for range maxInFlightIDECommands {
		select {
		case <-ide.entered:
		case <-time.After(time.Second):
			t.Fatal("admitted IDE commands did not start")
		}
	}
	overflow := ideCommandFrame(maxInFlightIDECommands+1, protocol.IdeAction_LIST_VIEWS, nil)
	if err := r.handle(context.Background(), overflow); err != nil {
		t.Fatal(err)
	}
	frames := connection.frames()
	if countFrames(frames, protocol.MessageType_IDE_RESULT) != 1 {
		t.Fatalf("expected only one IDE result while admitted commands are blocked: %v", frames)
	}
	for _, frame := range frames {
		if frame.MessageType == protocol.MessageType_IDE_RESULT && (frame.GetInvocationId() != overflow.GetInvocationId() || frame.GetIdeResult().GetCode() != "BUSY" || frame.GetIdeResult().GetMessage() != "too many in-flight IDE commands") {
			t.Fatalf("unexpected overflow receipt: %v", frame)
		}
	}
	if got := ide.calls.Load(); got != maxInFlightIDECommands {
		t.Fatalf("executed commands at capacity = %d, want %d", got, maxInFlightIDECommands)
	}
}

// RELEASE_CONNECTION ingress waits for every earlier OPEN on the same physical event connection.
func TestRuntimeReleaseConnectionWaitsForAdmittedOpen(t *testing.T) {
	ide := &blockingIDEAdmission{
		entered: make(chan struct{}, 2), release: make(chan struct{}),
		commandReceived: make(chan *protocol.IdeCommand, 2), canUpdate: true,
	}
	options := runtimeOptionsForTest(t)
	options.IDE = ide
	options.IDECommandTimeout = 5 * time.Second
	r, _ := newReadyRuntimeForTest(t, options)
	open := &protocol.IdeCommand{
		Action: protocol.IdeAction_OPEN_VIEW, EventNodeId: stringPtr("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
		ConnectionId: stringPtr("cccccccc-cccc-4ccc-8ccc-cccccccccccc"),
	}
	if err := r.handle(context.Background(), &protocol.Envelope{
		MessageType: protocol.MessageType_IDE_COMMAND, InvocationId: stringPtr(testIDEInvocationID(1)),
		Payload: &protocol.Envelope_IdeCommand{IdeCommand: open},
	}); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-ide.commandReceived:
		if got.GetAction() != protocol.IdeAction_OPEN_VIEW {
			t.Fatalf("first command action = %s", got.GetAction())
		}
	case <-time.After(time.Second):
		t.Fatal("OPEN_VIEW did not start")
	}
	release := &protocol.IdeCommand{
		Action: protocol.IdeAction_RELEASE_CONNECTION, EventNodeId: open.EventNodeId,
		ConnectionId: open.ConnectionId,
	}
	if err := r.handle(context.Background(), &protocol.Envelope{
		MessageType: protocol.MessageType_IDE_COMMAND, InvocationId: stringPtr(testIDEInvocationID(2)),
		Payload: &protocol.Envelope_IdeCommand{IdeCommand: release},
	}); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-ide.commandReceived:
		t.Fatalf("%s ran before the earlier OPEN completed", got.GetAction())
	case <-time.After(50 * time.Millisecond):
	}
	close(ide.release)
	select {
	case got := <-ide.commandReceived:
		if got.GetAction() != protocol.IdeAction_RELEASE_CONNECTION {
			t.Fatalf("second command action = %s", got.GetAction())
		}
	case <-time.After(time.Second):
		t.Fatal("RELEASE_CONNECTION did not start after OPEN completed")
	}
	r.ideWG.Wait()
}

// Runtime installs the grant callback on the active connection before it begins receiving updates.
func TestRuntimeRegistersIDELeaseHandlerOnConnection(t *testing.T) {
	ide := &blockingIDEAdmission{leaseApplied: make(chan ideLeaseEvent, 1)}
	options := runtimeOptionsForTest(t)
	options.IDE = ide
	r, connection := newReadyRuntimeForTest(t, options)
	connection.applyIDELeaseGrant("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 42)
	select {
	case got := <-ide.leaseApplied:
		if got.view != "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb" || got.epoch != 42 {
			t.Fatalf("applied grant = %+v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("applied IDE grant did not reach the IDE service")
	}
	if err := r.dropConnection(r.connection); err != nil {
		t.Fatal(err)
	}
	connection.applyIDELeaseGrant("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 43)
	if len(ide.leaseApplied) != 0 {
		t.Fatal("retired connection renewed an IDE lease")
	}
}

// IDE commands preserve binding identity when routed from their protocol envelope.
func TestRuntimePassesIDECommandBindingFields(t *testing.T) {
	ide := &blockingIDEAdmission{
		entered:         make(chan struct{}, 1),
		release:         make(chan struct{}),
		commandReceived: make(chan *protocol.IdeCommand, 1),
		canUpdate:       true,
	}
	options := runtimeOptionsForTest(t)
	options.IDE = ide
	r, _ := newReadyRuntimeForTest(t, options)
	command := &protocol.IdeCommand{
		Action:                   protocol.IdeAction_OPEN_VIEW,
		BrowserSessionId:         stringPtr("browser-session"),
		BindingEpoch:             int64Ptr(7),
		ExpectedBindingEpoch:     int64Ptr(8),
		ExpectedDaemonInstanceId: stringPtr("daemon-instance"),
	}
	if err := r.handle(context.Background(), &protocol.Envelope{
		MessageType: protocol.MessageType_IDE_COMMAND, InvocationId: stringPtr(testIDEInvocationID(1)),
		Payload: &protocol.Envelope_IdeCommand{IdeCommand: command},
	}); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-ide.commandReceived:
		if got.GetAction() != command.GetAction() || got.GetBrowserSessionId() != "browser-session" || got.GetBindingEpoch() != 7 || got.GetExpectedBindingEpoch() != 8 || got.GetExpectedDaemonInstanceId() != "daemon-instance" {
			t.Fatalf("routed IDE command = %v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("IDE service did not receive the command")
	}
	close(ide.release)
	r.ideWG.Wait()
}

// IDE commands use the configured deadline, except normal CLOSE_VIEW which may wait for a person.
func TestRuntimeIDECommandTimeoutExcludesNormalClose(t *testing.T) {
	ide := &blockingIDEAdmission{entered: make(chan struct{}, 2), release: make(chan struct{}), canUpdate: true}
	options := runtimeOptionsForTest(t)
	options.IDE = ide
	options.IDECommandTimeout = 20 * time.Millisecond
	r, connection := newReadyRuntimeForTest(t, options)
	if err := r.handle(context.Background(), ideCommandFrame(1, protocol.IdeAction_LIST_VIEWS, nil)); err != nil {
		t.Fatal(err)
	}
	select {
	case <-ide.entered:
	case <-time.After(time.Second):
		t.Fatal("timed IDE command did not start")
	}
	connection.waitFor(t, func(frames []*protocol.Envelope) bool {
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_IDE_RESULT && frame.GetInvocationId() == testIDEInvocationID(1) && frame.GetIdeResult().GetCode() == "BUSY" {
				return true
			}
		}
		return false
	})
	r.ideWG.Wait()

	discard := false
	if err := r.handle(context.Background(), ideCommandFrame(2, protocol.IdeAction_CLOSE_VIEW, &discard)); err != nil {
		t.Fatal(err)
	}
	select {
	case <-ide.entered:
	case <-time.After(time.Second):
		t.Fatal("normal close command did not start")
	}
	time.Sleep(50 * time.Millisecond)
	if got := r.options.IDECommandCount(); got != 1 {
		t.Fatalf("normal close was timed out; active command count = %d", got)
	}
	if reason := r.updateBusyReason(); reason != "IDE command is in progress" {
		t.Fatalf("update busy reason during native close = %q", reason)
	}
	close(ide.release)
	r.ideWG.Wait()
	if got := r.options.IDECommandCount(); got != 0 {
		t.Fatalf("native close returned but active command count = %d", got)
	}
	if reason := r.updateBusyReason(); reason != "" {
		t.Fatalf("update remained blocked after native close returned: %q", reason)
	}
}

// An absent production IDE service is represented by a correlated IDE_RESULT, not a generic ERROR.
func TestRuntimeIDECommandReportsUnavailableService(t *testing.T) {
	r, connection := newReadyRuntimeForTest(t, runtimeOptionsForTest(t))
	id := testIDEInvocationID(1)
	if err := r.handle(context.Background(), ideCommandFrame(1, protocol.IdeAction_LIST_VIEWS, nil)); err != nil {
		t.Fatal(err)
	}
	connection.waitFor(t, func(frames []*protocol.Envelope) bool {
		for _, frame := range frames {
			if frame.MessageType == protocol.MessageType_IDE_RESULT && frame.GetInvocationId() == id {
				return frame.GetIdeResult().GetCode() == "UNAVAILABLE" && frame.GetIdeResult().GetMessage() == "IDE service is unavailable"
			}
		}
		return false
	})
}

func ideCommandFrame(index int, action protocol.IdeAction, discard *bool) *protocol.Envelope {
	return &protocol.Envelope{
		MessageType:  protocol.MessageType_IDE_COMMAND,
		InvocationId: stringPtr(testIDEInvocationID(index)),
		Payload:      &protocol.Envelope_IdeCommand{IdeCommand: &protocol.IdeCommand{Action: action, Discard: discard}},
	}
}

func testIDEInvocationID(index int) string {
	return fmt.Sprintf("00000000-0000-4000-8000-%012d", index)
}
