package runtime

import (
	"context"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestExitReplayWaitsForReadyAndNegotiationOnCurrentGeneration(t *testing.T) {
	connection := newTestConnection()
	connection.negotiated = make(chan struct{})
	options := runtimeOptionsForTest(t)
	if err := options.Connections.(fixedConnectionFactory).connection.Close(); err != nil {
		t.Fatal(err)
	}
	options.Connections = fixedConnectionFactory{connection: connection}
	r, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	if started := r.journal.Start("pending-exit", "exec"); started.Err != nil {
		t.Fatal(started.Err)
	}
	if _, err := r.journal.ConfirmExitDurable("pending-exit"); err != nil {
		t.Fatal(err)
	}

	first := r.attachConnection(connection)
	r.mu.Lock()
	r.ready = true
	r.mu.Unlock()
	firstDone := make(chan struct{})
	go func() {
		r.serveBusiness(context.Background(), context.Background(), first)
		close(firstDone)
	}()

	// Retire the first generation before either gate opens. Late READY and negotiation signals
	// from it must not replay against a generation that no longer owns the runtime.
	if err := r.dropConnection(first); err != nil {
		t.Fatal(err)
	}
	select {
	case <-firstDone:
	case <-time.After(time.Second):
		t.Fatal("retired generation business loop did not stop")
	}
	close(first.readySent)
	close(connection.negotiated)
	assertNoExitReplay(t, connection)

	// The current generation still waits for negotiation even after READY.
	secondConnection := newTestConnection()
	secondConnection.negotiated = make(chan struct{})
	second := r.attachConnection(secondConnection)
	r.mu.Lock()
	r.ready = true
	r.mu.Unlock()
	secondDone := make(chan struct{})
	go func() {
		r.serveBusiness(context.Background(), context.Background(), second)
		close(secondDone)
	}()
	close(second.readySent)
	assertNoExitReplay(t, secondConnection)
	close(secondConnection.negotiated)
	secondConnection.waitFor(t, func(frames []*protocol.Envelope) bool {
		return countFrames(frames, protocol.MessageType_EXECUTION_EXITED) == 1
	})
	if frames := connection.frames(); countFrames(frames, protocol.MessageType_EXECUTION_EXITED) != 0 {
		t.Fatalf("retired generation replayed an exit: %v", frames)
	}
	if err := r.dropConnection(second); err != nil {
		t.Fatal(err)
	}
	select {
	case <-secondDone:
	case <-time.After(time.Second):
		t.Fatal("second generation business loop did not stop")
	}
}

// assertNoExitReplay is a bounded negative check; the caller's positive wait after
// negotiation proves that replay starts only once both signals have closed.
func assertNoExitReplay(t *testing.T, connection *testConnection) {
	t.Helper()
	time.Sleep(25 * time.Millisecond)
	if frames := connection.frames(); countFrames(frames, protocol.MessageType_EXECUTION_EXITED) != 0 {
		t.Fatalf("exit replay started before both READY and negotiation: %v", frames)
	}
}
