package runtime

import (
	"context"
	"errors"
	"fmt"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// TestRuntimeCorrelatesResourceTickets verifies upload-ticket responses are matched to both invocation and transfer.
func TestRuntimeCorrelatesResourceTickets(t *testing.T) {
	connection := newTestConnection()
	r, err := NewRuntime(RuntimeOptions{
		EnvironmentID: "env", Connections: fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, "env"),
	})
	if err != nil {
		t.Fatal(err)
	}
	attachReadyResourceTestConnection(t, r, connection)
	invocationID := "123e4567-e89b-42d3-a456-426614174000"
	seedResourceInvocationOwner(t, r, invocationID)
	transferID := "123e4567-e89b-42d3-a456-426614174001"
	requestDone := make(chan error, 1)
	go func() {
		_, err := r.RequestTicket(context.Background(), invocationID, &protocol.ResourceUploadRequest{TransferId: stringPtr(transferID)})
		requestDone <- err
	}()
	deadline := time.After(time.Second)
	for !connection.sent(protocol.MessageType_RESOURCE_UPLOAD_REQUEST) {
		select {
		case <-deadline:
			t.Fatal("upload ticket request was not sent")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	response := &protocol.Envelope{
		MessageType:  protocol.MessageType_RESOURCE_UPLOAD_TICKET,
		InvocationId: stringPtr(invocationID),
		Payload:      &protocol.Envelope_ResourceUploadTicket{ResourceUploadTicket: &protocol.ResourceUploadTicket{TransferId: stringPtr(transferID)}},
	}
	wrongCorrelation := &protocol.Envelope{
		MessageType:  protocol.MessageType_RESOURCE_UPLOAD_TICKET,
		InvocationId: stringPtr("123e4567-e89b-42d3-a456-426614174002"),
		Payload:      &protocol.Envelope_ResourceUploadTicket{ResourceUploadTicket: &protocol.ResourceUploadTicket{TransferId: stringPtr(transferID)}},
	}
	if err := r.routeResourceTicket(r.connection, wrongCorrelation); err == nil {
		t.Fatal("ticket for another invocation was accepted")
	}
	if err := r.routeResourceTicket(r.connection, response); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-requestDone:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("correlated upload ticket did not release the request")
	}
}

// A timed-out request can still get responses, including while a same-key retry is sending.
func TestRuntimeResourceTicketLateAndRepeated(t *testing.T) {
	connection := &resourceTestConnection{testConnection: newTestConnection(), sends: make(chan struct{}), results: make(chan error)}
	r := newResourceTestRuntime(t, connection)
	const invocation, transfer = "invocation", "123e4567-e89b-42d3-a456-426614174001"
	seedResourceInvocationOwner(t, r, invocation)
	response := testUploadTicketReply(invocation, transfer)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	first := requestTestUploadTicket(r, ctx, invocation, transfer)
	awaitResourceTest(t, connection.sends)
	cancel()
	connection.results <- nil
	if err := awaitResourceTest(t, first); !errors.Is(err, context.Canceled) {
		t.Fatalf("first request = %v, want canceled", err)
	}
	if err := r.routeResourceTicket(r.connection, response); err != nil {
		t.Fatalf("late reply: %v", err)
	}

	retry := requestTestUploadTicket(r, context.Background(), invocation, transfer)
	awaitResourceTest(t, connection.sends)
	// The peer may respond before Send returns, and there is no attempt ID on the wire.
	for range 2 {
		if err := r.routeResourceTicket(r.connection, response); err != nil {
			t.Fatalf("retry reply: %v", err)
		}
	}
	connection.results <- nil
	if err := awaitResourceTest(t, retry); err != nil {
		t.Fatal(err)
	}
	// Exercise the receive loop: if duplicates still ended the session, the next transfer's
	// reply would never reach its waiter.
	serveCtx, stop := context.WithCancel(context.Background())
	defer stop()
	active := r.connection
	served := make(chan error, 1)
	go func() { served <- r.serveConnection(serveCtx, active) }()
	connection.push(response)
	const nextTransfer = "123e4567-e89b-42d3-a456-426614174002"
	followUp := requestTestUploadTicket(r, context.Background(), invocation, nextTransfer)
	awaitResourceTest(t, connection.sends)
	connection.push(testUploadTicketReply(invocation, nextTransfer))
	connection.results <- nil
	if err := awaitResourceTest(t, followUp); err != nil {
		t.Fatal(err)
	}
	stop()
	if err := awaitResourceTest(t, served); !errors.Is(err, context.Canceled) {
		t.Fatalf("receive loop ended before cancellation: %v", err)
	}
}

func TestRuntimeResourceRequestsRequireNegotiatedJournalOwner(t *testing.T) {
	connection := &resourceCapabilityTestConnection{testConnection: newTestConnection(), enabledCapability: "fs.read"}
	r := newResourceTestRuntime(t, connection)
	const invocation, transfer = "invocation", "transfer"
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()

	if _, err := r.RequestTicket(ctx, invocation, &protocol.ResourceUploadRequest{TransferId: stringPtr(transfer)}); err == nil || err.Error() != "invocation ownership is not recorded" {
		t.Fatalf("request without journal owner = %v", err)
	}
	if _, err := r.Commit(ctx, invocation, transfer, "upload"); err == nil || err.Error() != "invocation ownership is not recorded" {
		t.Fatalf("commit without journal owner = %v", err)
	}
	if started := r.journal.Start(invocation, "fs.write"); started.Err != nil {
		t.Fatal(started.Err)
	}
	if _, err := r.RequestTicket(ctx, invocation, &protocol.ResourceUploadRequest{TransferId: stringPtr(transfer)}); !errors.Is(err, errCapabilityDisabled) {
		t.Fatalf("request for non-negotiated journal owner = %v", err)
	}
	if _, err := r.Commit(ctx, invocation, transfer, "upload"); !errors.Is(err, errCapabilityDisabled) {
		t.Fatalf("commit for non-negotiated journal owner = %v", err)
	}
	if connection.sent(protocol.MessageType_RESOURCE_UPLOAD_REQUEST) || connection.sent(protocol.MessageType_RESOURCE_UPLOAD_COMMIT) {
		t.Fatal("request without exact negotiated journal ownership was sent")
	}
}

type resourceCapabilityTestConnection struct {
	*testConnection
	enabledCapability string
}

func (c *resourceCapabilityTestConnection) CapabilityEnabled(capability string) bool {
	return capability == c.enabledCapability
}

// Only sent exchanges leave history, and neither pending nor finished exchanges cross generations.
func TestRuntimeResourceTicketGenerationAndSendErrors(t *testing.T) {
	connection := newTestConnection()
	r := newResourceTestRuntime(t, connection)
	old := r.connection
	const invocation, transfer = "invocation", "123e4567-e89b-42d3-a456-426614174001"
	seedResourceInvocationOwner(t, r, invocation)
	response := testUploadTicketReply(invocation, transfer)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := r.RequestTicket(ctx, invocation, &protocol.ResourceUploadRequest{TransferId: stringPtr(transfer)}); !errors.Is(err, context.Canceled) {
		t.Fatalf("pre-canceled request: %v", err)
	}
	if connection.sent(protocol.MessageType_RESOURCE_UPLOAD_REQUEST) || r.routeResourceTicket(old, response) == nil {
		t.Fatal("pre-canceled request was sent or left reply history")
	}

	next := &resourceTestConnection{testConnection: newTestConnection(), sends: make(chan struct{}), results: make(chan error)}
	if err := r.dropConnection(old); err != nil {
		t.Fatal(err)
	}
	active := attachReadyResourceTestConnection(t, r, next)
	failed := requestTestUploadTicket(r, context.Background(), invocation, transfer)
	awaitResourceTest(t, next.sends)
	writeErr := errors.New("fake control write failed")
	next.results <- writeErr
	if err := awaitResourceTest(t, failed); !errors.Is(err, writeErr) || !r.isActiveConnection(active) {
		t.Fatalf("resource business write failure retired generation: %v", err)
	}
	if err := r.dropConnection(active); err != nil {
		t.Fatal(err)
	}

	next = &resourceTestConnection{testConnection: newTestConnection(), sends: make(chan struct{}), results: make(chan error)}
	active = attachReadyResourceTestConnection(t, r, next)
	finished := requestTestUploadTicket(r, context.Background(), invocation, transfer)
	awaitResourceTest(t, next.sends)
	if err := r.routeResourceTicket(active, response); err != nil {
		t.Fatal(err)
	}
	next.results <- nil
	if err := awaitResourceTest(t, finished); err != nil {
		t.Fatal(err)
	}
	pending := requestTestUploadTicket(r, context.Background(), invocation, transfer)
	awaitResourceTest(t, next.sends)
	next.results <- nil
	if err := r.dropConnection(active); err != nil {
		t.Fatal(err)
	}
	if err := awaitResourceTest(t, pending); !errors.Is(err, errControlDisconnected) {
		t.Fatalf("retired generation waiter: %v", err)
	}
	current := attachReadyResourceTestConnection(t, r, newTestConnection())
	if r.routeResourceTicket(active, response) == nil || r.routeResourceTicket(current, response) == nil {
		t.Fatal("retired generation's exchange was accepted")
	}
}

// The history is bounded by distinct keys and never matches a different response type or payload.
func TestRuntimeResourceTicketHistoryBound(t *testing.T) {
	r := newResourceTestRuntime(t, newTestConnection())
	active := r.connection
	const invocation = "invocation"
	transfer := func(i int) string { return fmt.Sprintf("123e4567-e89b-42d3-a456-%012d", i) }
	for i := 0; i <= maxRecentResourceExchanges; i++ {
		active.resources.remember(resourceExchangeKey{protocol.MessageType_RESOURCE_UPLOAD_TICKET, invocation, transfer(i)})
	}
	if len(active.resources.recent) != maxRecentResourceExchanges || r.routeResourceTicket(active, testUploadTicketReply(invocation, transfer(0))) == nil {
		t.Fatal("oldest key was not evicted")
	}
	latest := testUploadTicketReply(invocation, transfer(maxRecentResourceExchanges))
	if err := r.routeResourceTicket(active, latest); err != nil {
		t.Fatal(err)
	}
	latest.MessageType = protocol.MessageType_RESOURCE_UPLOAD_COMMIT
	if r.routeResourceTicket(active, latest) == nil {
		t.Fatal("unrelated response type accepted")
	}
	latest.MessageType = protocol.MessageType_RESOURCE_UPLOAD_TICKET
	latest.Payload = &protocol.Envelope_ResourceUploadRequest{ResourceUploadRequest: &protocol.ResourceUploadRequest{TransferId: stringPtr(transfer(maxRecentResourceExchanges))}}
	if r.routeResourceTicket(active, latest) == nil {
		t.Fatal("mismatched payload accepted")
	}
}

func testUploadTicketReply(invocation, transfer string) *protocol.Envelope {
	return &protocol.Envelope{
		MessageType: protocol.MessageType_RESOURCE_UPLOAD_TICKET, InvocationId: stringPtr(invocation),
		Payload: &protocol.Envelope_ResourceUploadTicket{ResourceUploadTicket: &protocol.ResourceUploadTicket{
			TransferId: stringPtr(transfer), State: protocol.TicketState_TICKET_FAILED, Message: stringPtr("test ticket failure"),
		}},
	}
}

func newResourceTestRuntime(t *testing.T, connection Connection) *Runtime {
	t.Helper()
	r, err := NewRuntime(RuntimeOptions{
		EnvironmentID: "env", Connections: fixedConnectionFactory{connection: connection},
		EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, "env"),
	})
	if err != nil {
		t.Fatal(err)
	}
	attachReadyResourceTestConnection(t, r, connection)
	t.Cleanup(func() { _ = r.closeActiveConnection() })
	return r
}

func attachReadyResourceTestConnection(t *testing.T, r *Runtime, connection Connection) *activeConnection {
	t.Helper()
	active := r.attachConnection(connection)
	if err := r.gate.Bind("env"); err != nil {
		t.Fatal(err)
	}
	r.gate.MarkReady()
	r.mu.Lock()
	r.bound, r.ready = true, true
	r.mu.Unlock()
	close(active.readySent)
	return active
}

type resourceTestConnection struct {
	*testConnection
	sends   chan struct{}
	results chan error
}

func (c *resourceTestConnection) send(ctx context.Context, _ *protocol.Envelope) error {
	select {
	case c.sends <- struct{}{}:
	case <-c.closed:
		return errors.New("connection closed")
	case <-ctx.Done():
		return ctx.Err()
	}
	select {
	case err := <-c.results:
		return err
	case <-c.closed:
		return errors.New("connection closed")
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (c *resourceTestConnection) SendManagement(ctx context.Context, envelope *protocol.Envelope) error {
	return c.testConnection.SendManagement(ctx, envelope)
}
func (c *resourceTestConnection) SendBusiness(ctx context.Context, envelope *protocol.Envelope) error {
	return c.send(ctx, envelope)
}
func (c *resourceTestConnection) Send(ctx context.Context, envelope *protocol.Envelope) error {
	return c.send(ctx, envelope)
}

func requestTestUploadTicket(r *Runtime, ctx context.Context, invocation, transfer string) <-chan error {
	done := make(chan error, 1)
	if started := r.journal.Start(invocation, "resource-test"); started.Err != nil {
		done <- started.Err
		return done
	}
	go func() {
		_, err := r.RequestTicket(ctx, invocation, &protocol.ResourceUploadRequest{TransferId: stringPtr(transfer)})
		done <- err
	}()
	return done
}

func seedResourceInvocationOwner(t *testing.T, r *Runtime, invocation string) {
	t.Helper()
	if started := r.journal.Start(invocation, "resource-test"); started.Err != nil {
		t.Fatal(started.Err)
	}
}

func awaitResourceTest[T any](t *testing.T, result <-chan T) T {
	t.Helper()
	select {
	case value := <-result:
		return value
	case <-time.After(time.Second):
		t.Fatal("resource exchange did not advance")
		var zero T
		return zero
	}
}
