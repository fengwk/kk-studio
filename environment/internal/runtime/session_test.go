package runtime

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

type testConnection struct {
	management      chan *protocol.Envelope
	business        chan *protocol.Envelope
	failures        chan error
	closed          chan struct{}
	closeOnce       sync.Once
	mu              sync.Mutex
	out             []*protocol.Envelope
	negotiated      chan struct{}
	ideLeaseHandler func(string, uint64)
}

type fixedConnectionFactory struct{ connection Connection }

func (f fixedConnectionFactory) Connect(context.Context, ControlObserver) (Connection, error) {
	return f.connection, nil
}

type sequenceConnectionFactory struct {
	mu          sync.Mutex
	connections []Connection
}

func (f *sequenceConnectionFactory) Connect(ctx context.Context, _ ControlObserver) (Connection, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.connections) == 0 {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		return nil, errors.New("no test connection remains")
	}
	connection := f.connections[0]
	f.connections = f.connections[1:]
	return connection, nil
}

func imageTierPtr(value protocol.ImageInputTier) *protocol.ImageInputTier { return &value }

func newTestConnection() *testConnection {
	negotiated := make(chan struct{})
	close(negotiated)
	connection := &testConnection{
		management: make(chan *protocol.Envelope, 16), business: make(chan *protocol.Envelope, 16),
		failures: make(chan error, 1), closed: make(chan struct{}), negotiated: negotiated,
	}
	return connection
}

func (c *testConnection) push(envelope *protocol.Envelope) {
	lane := c.management
	if envelope != nil && !isManagementTestMessage(envelope.MessageType) {
		lane = c.business
	}
	lane <- envelope
}

func isManagementTestMessage(kind protocol.MessageType) bool {
	switch kind {
	case protocol.MessageType_SETTINGS, protocol.MessageType_READY, protocol.MessageType_HEARTBEAT,
		protocol.MessageType_RUNTIME_STATUS, protocol.MessageType_ENVIRONMENT_CONFIG, protocol.MessageType_UPDATE,
		protocol.MessageType_UPDATE_RESULT, protocol.MessageType_ERROR,
		protocol.MessageType_P2P_SIGNAL, protocol.MessageType_GRANT_UPDATE, protocol.MessageType_GRANT_ACK:
		return true
	default:
		return false
	}
}

func (c *testConnection) receive(ctx context.Context, lane <-chan *protocol.Envelope) (*protocol.Envelope, error) {
	select {
	case e := <-lane:
		return e, nil
	case err := <-c.failures:
		return nil, err
	case <-c.closed:
		return nil, errors.New("connection closed")
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *testConnection) ReceiveManagement(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.management)
}
func (c *testConnection) ReceiveBusiness(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case e := <-c.business:
		return e, nil
	case <-c.closed:
		return nil, errors.New("connection closed")
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *testConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case e := <-c.management:
		return e, nil
	case e := <-c.business:
		return e, nil
	case err := <-c.failures:
		return nil, err
	case <-c.closed:
		return nil, errors.New("connection closed")
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *testConnection) Negotiated() <-chan struct{}   { return c.negotiated }
func (c *testConnection) CapabilityEnabled(string) bool { return true }
func (c *testConnection) SetIDELeaseHandler(handler func(string, uint64)) {
	c.mu.Lock()
	c.ideLeaseHandler = handler
	c.mu.Unlock()
}
func (c *testConnection) applyIDELeaseGrant(view string, epoch uint64) {
	c.mu.Lock()
	handler := c.ideLeaseHandler
	c.mu.Unlock()
	if handler != nil {
		handler(view, epoch)
	}
}
func (c *testConnection) fail(err error) { c.failures <- err }
func (c *testConnection) send(_ context.Context, e *protocol.Envelope) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.out = append(c.out, e)
	return nil
}
func (c *testConnection) SendManagement(ctx context.Context, e *protocol.Envelope) error {
	return c.send(ctx, e)
}
func (c *testConnection) SendBusiness(ctx context.Context, e *protocol.Envelope) error {
	return c.send(ctx, e)
}
func (c *testConnection) Send(ctx context.Context, e *protocol.Envelope) error { return c.send(ctx, e) }

// connectionContext binds the attached generation the way serveConnection does for business handlers.
func connectionContext(r *Runtime) context.Context {
	r.mu.RLock()
	active := r.connection
	r.mu.RUnlock()
	return context.WithValue(context.Background(), connectionContextKey{}, active)
}
func (c *testConnection) Close() error {
	c.closeOnce.Do(func() { close(c.closed) })
	return nil
}
func (c *testConnection) sent(t protocol.MessageType) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	for _, e := range c.out {
		if e.MessageType == t {
			return true
		}
	}
	return false
}

// Accepts an empty SETTINGS handshake and binds the environment.
func TestRuntimeSettingsAcceptEmptyHandshake(t *testing.T) {
	c := newTestConnection()
	options := runtimeOptionsForTest(t)
	options.Connections = fixedConnectionFactory{connection: c}
	r, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.handleSettings(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}}); err != nil {
		t.Fatal(err)
	}
	if !r.bound {
		t.Fatal("empty SETTINGS did not bind the environment")
	}
}

// Does not send READY until the first environment snapshot has finished applying.
func TestRuntimeSendsReadyAfterConfigurationApplication(t *testing.T) {
	c := newTestConnection()
	initial := freshRuntimeConfigForTest(t, testEnvironmentID)
	status := NewStatusTracker()
	started, release := make(chan struct{}), make(chan struct{})
	manager, err := NewEnvironmentConfigRuntime(EnvironmentConfigOptions{
		Initial: initial,
		Prepare: func(ctx context.Context, candidate config.DaemonConfig, _ *config.DaemonConfig) (PreparedConfiguration, error) {
			close(started)
			select {
			case <-release:
				return &testPreparedConfiguration{config: candidate}, nil
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		},
		Status: status,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}})
	wire := initialRuntimeConfig(t).ProtocolConfiguration()
	configMessage := &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(1), Config: wire}}}
	c.push(configMessage)
	c.push(configMessage)
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: testEnvironmentID, DaemonVersion: "1.0.0", Connections: fixedConnectionFactory{connection: c}, EnvironmentConfig: manager, Status: status})
	if err != nil {
		t.Fatal(err)
	}
	initialAuthority := r.AuthorityStatus()
	if initialAuthority.Ready || !initialAuthority.DisconnectedAt.IsZero() {
		t.Fatalf("initial authority status = %+v, want never-READY", initialAuthority)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	select {
	case <-started:
	case <-time.After(time.Second):
		cancel()
		t.Fatal("configuration application did not begin")
	}
	if c.sent(protocol.MessageType_READY) {
		cancel()
		t.Fatal("READY sent before configuration application completed")
	}
	close(release)
	deadline := time.After(time.Second)
	for !c.sent(protocol.MessageType_READY) {
		select {
		case <-deadline:
			cancel()
			t.Fatal("READY was not sent")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	select {
	case <-initialAuthority.Changed:
	case <-time.After(time.Second):
		cancel()
		t.Fatal("authority observer was not notified after READY")
	}
	if status := r.AuthorityStatus(); !status.Ready || !status.DisconnectedAt.IsZero() {
		cancel()
		t.Fatalf("authority status after READY = %+v", status)
	}
	for _, frame := range c.frames() {
		if frame.MessageType == protocol.MessageType_READY {
			ready := frame.GetReady()
			if ready.GetHostInfo() == nil || ready.GetRuntimeStatus().GetStatus().GetConfiguration().GetAppliedVersion() != 1 {
				cancel()
				t.Fatalf("READY omitted host or applied configuration status: %+v", ready)
			}
		}
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	authority := r.AuthorityStatus()
	if authority.Ready || authority.DisconnectedAt.IsZero() {
		t.Fatalf("authority status after READY connection closed = %+v", authority)
	}
}

// Increments the authority epoch only when a READY reconnect follows an expired grace period.
func TestRuntimeAuthorityEpochAcrossReconnectGrace(t *testing.T) {
	for _, tc := range []struct {
		name      string
		delay     time.Duration
		wantEpoch uint64
	}{
		{name: "within grace", delay: executionipc.AuthorityGracePeriod - time.Nanosecond, wantEpoch: 1},
		{name: "after grace", delay: executionipc.AuthorityGracePeriod, wantEpoch: 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			first, second := newTestConnection(), newTestConnection()
			queueHandshake(first)
			factory := &sequenceConnectionFactory{connections: []Connection{first, second}}
			r, err := NewRuntime(RuntimeOptions{EnvironmentID: testEnvironmentID, Connections: factory, InitialReconnectDelay: time.Millisecond, MaxReconnectDelay: 2 * time.Millisecond, EnvironmentConfig: managedRuntimeEnvironmentConfigForTest(t, testEnvironmentID)})
			if err != nil {
				t.Fatal(err)
			}
			initialTime := time.Unix(500, 0)
			var nowNanos atomic.Int64
			nowNanos.Store(initialTime.UnixNano())
			r.now = func() time.Time { return time.Unix(0, nowNanos.Load()) }
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			done := make(chan error, 1)
			go func() { done <- r.Run(ctx) }()
			ready := waitAuthorityStatus(t, r, func(status AuthorityStatus) bool { return status.Ready })
			if ready.Epoch != 1 {
				cancel()
				t.Fatalf("initial READY authority = %+v, want epoch 1", ready)
			}
			first.fail(errors.New("test disconnect"))
			disconnected := waitAuthorityStatus(t, r, func(status AuthorityStatus) bool { return !status.Ready && !status.DisconnectedAt.IsZero() })
			select {
			case <-ready.Changed:
			case <-time.After(time.Second):
				cancel()
				t.Fatal("authority observer was not notified on disconnect")
			}
			nowNanos.Store(initialTime.Add(tc.delay).UnixNano())
			queueHandshake(second)
			status := waitAuthorityStatus(t, r, func(status AuthorityStatus) bool { return status.Ready })
			if status.Epoch != tc.wantEpoch || !disconnected.DisconnectedAt.Equal(initialTime) {
				cancel()
				t.Fatalf("reconnected authority = %+v, disconnect snapshot=%+v, want READY epoch %d", status, disconnected, tc.wantEpoch)
			}
			cancel()
			if err := <-done; err != nil {
				t.Fatal(err)
			}
		})
	}
}

func waitAuthorityStatus(t *testing.T, r *Runtime, predicate func(AuthorityStatus) bool) AuthorityStatus {
	t.Helper()
	deadline := time.After(time.Second)
	for {
		status := r.AuthorityStatus()
		if predicate(status) {
			return status
		}
		select {
		case <-deadline:
			t.Fatalf("authority status did not reach expected state: %+v", status)
		case <-status.Changed:
		}
	}
}

// Rejects inbound envelopes that declare a different bound environment.
func TestRuntimeRejectsOtherEnvironmentScope(t *testing.T) {
	c := newTestConnection()
	options := runtimeOptionsForTest(t)
	options.Connections = fixedConnectionFactory{connection: c}
	r, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.handleSettings(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}}); err != nil {
		t.Fatal(err)
	}
	err = r.handle(context.Background(), &protocol.Envelope{MessageType: protocol.MessageType_HEARTBEAT, EnvironmentId: int64Ptr(testEnvironmentID + 1), Payload: &protocol.Envelope_Heartbeat{Heartbeat: &protocol.Heartbeat{}}})
	if err == nil || err.Error() != "envelope is bound to a different environment" {
		t.Fatalf("unexpected scope mismatch result: %v", err)
	}
}

// Dispatches a valid INVOKE and sends STARTED before its terminal result.
func TestRuntimeExecutesInvocation(t *testing.T) {
	c := newTestConnection()
	options := runtimeOptionsForTest(t)
	options.Connections = fixedConnectionFactory{connection: c}
	options.DaemonVersion = "1.0.0"
	initial := options.EnvironmentConfig.Current()
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}})
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: int64Ptr(testEnvironmentID), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(initial.ConfigVersion), Config: initial.ProtocolConfiguration()}}})
	c.push(&protocol.Envelope{MessageType: protocol.MessageType_INVOKE, EnvironmentId: int64Ptr(testEnvironmentID), InvocationId: stringPtr("123e4567-e89b-42d3-a456-426614174000"), Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{CapabilityId: stringPtr("echo"), ArgumentsJson: stringPtr(`{"ok":true}`), TimeoutMillis: int64Ptr(0), MaxOutputBytes: int64Ptr(1024), ImageInputTier: imageTierPtr(protocol.ImageInputTier_P720)}}})
	options.Capabilities = map[string]CapabilityExecutor{"echo": func(_ context.Context, call CapabilityCall, _ CapabilityContext) (CapabilityResult, error) {
		if !json.Valid(call.Arguments) {
			t.Fatal("arguments were not JSON")
		}
		if call.ImageInputTier != ImageInputTierP720 {
			t.Fatalf("image input tier = %q, want %q", call.ImageInputTier, ImageInputTierP720)
		}
		if call.MaxOutputBytes != 1024 {
			t.Fatalf("max output bytes = %d, want 1024", call.MaxOutputBytes)
		}
		return CapabilityResult{CallID: call.InvocationID, Details: json.RawMessage(`{"ok":true}`)}, nil
	}}
	r, err := NewRuntime(options)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	deadline := time.After(time.Second)
	for !c.sent(protocol.MessageType_COMPLETED) {
		select {
		case <-deadline:
			cancel()
			t.Fatal("COMPLETED was not sent")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	frames := c.frames()
	startedIndex, completedIndex := -1, -1
	for index, frame := range frames {
		if frame.MessageType == protocol.MessageType_STARTED && startedIndex < 0 {
			startedIndex = index
		}
		if frame.MessageType == protocol.MessageType_COMPLETED && completedIndex < 0 {
			completedIndex = index
		}
	}
	if startedIndex < 0 || completedIndex < 0 || startedIndex >= completedIndex {
		t.Fatalf("STARTED must precede COMPLETED: started=%d completed=%d", startedIndex, completedIndex)
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
