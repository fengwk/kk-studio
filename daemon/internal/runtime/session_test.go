package runtime

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

type testConnection struct {
	in        chan *protocol.Envelope
	failures  chan error
	closed    chan struct{}
	closeOnce sync.Once
	mu        sync.Mutex
	out       []*protocol.Envelope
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
	return &testConnection{in: make(chan *protocol.Envelope, 16), failures: make(chan error, 1), closed: make(chan struct{})}
}
func (c *testConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case e := <-c.in:
		return e, nil
	case err := <-c.failures:
		return nil, err
	case <-c.closed:
		return nil, errors.New("connection closed")
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *testConnection) fail(err error) { c.failures <- err }
func (c *testConnection) Send(_ context.Context, e *protocol.Envelope) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.out = append(c.out, e)
	return nil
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

// (ADAPT) rejects SETTINGS missing the current ResourceBudgets contract.
func TestRuntimeSettingsRequireResourceBudgets(t *testing.T) {
	c := newTestConnection()
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: "env", Connections: fixedConnectionFactory{connection: c}, ApplyConfig: func(_ context.Context, _ int64, _ *protocol.DaemonConfiguration) (config.DaemonConfig, error) {
		return config.DaemonConfig{}, nil
	}})
	if err != nil {
		t.Fatal(err)
	}
	if err := r.handleSettings(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}}); err == nil {
		t.Fatal("expected missing resource budget rejection")
	}
}

// Does not send READY until the first environment snapshot has finished applying.
func TestRuntimeSendsReadyAfterConfigurationApplication(t *testing.T) {
	c := newTestConnection()
	c.in <- &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{}}}}
	configMessage := &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(1), Config: &protocol.DaemonConfiguration{Lsp: &protocol.LspConfiguration{}}}}}
	c.in <- configMessage
	c.in <- configMessage
	started, release := make(chan struct{}), make(chan struct{})
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: "env", DaemonVersion: "1.0.0", Connections: fixedConnectionFactory{connection: c}, ApplyConfig: func(_ context.Context, v int64, _ *protocol.DaemonConfiguration) (config.DaemonConfig, error) {
		close(started)
		<-release
		return config.DaemonConfig{EnvironmentID: "env", ConfigVersion: v}, nil
	}})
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
	status := r.AuthorityStatus()
	if status.Ready || status.DisconnectedAt.IsZero() {
		t.Fatalf("authority status after READY connection closed = %+v", status)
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
			r, err := NewRuntime(RuntimeOptions{EnvironmentID: "env", Connections: factory, InitialReconnectDelay: time.Millisecond, MaxReconnectDelay: 2 * time.Millisecond, ApplyConfig: func(_ context.Context, version int64, _ *protocol.DaemonConfiguration) (config.DaemonConfig, error) {
				return config.DaemonConfig{EnvironmentID: "env", ConfigVersion: version}, nil
			}})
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
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: "env", Connections: fixedConnectionFactory{connection: c}, ApplyConfig: func(_ context.Context, _ int64, _ *protocol.DaemonConfiguration) (config.DaemonConfig, error) {
		return config.DaemonConfig{}, nil
	}})
	if err != nil {
		t.Fatal(err)
	}
	if err := r.handleSettings(&protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{}}}}); err != nil {
		t.Fatal(err)
	}
	err = r.handle(context.Background(), &protocol.Envelope{MessageType: protocol.MessageType_HEARTBEAT, EnvironmentId: stringPtr("another-env"), Payload: &protocol.Envelope_Heartbeat{Heartbeat: &protocol.Heartbeat{}}})
	if err == nil || err.Error() != "envelope is bound to a different environment" {
		t.Fatalf("unexpected scope mismatch result: %v", err)
	}
}

// Dispatches a valid INVOKE and sends STARTED before its terminal result.
func TestRuntimeExecutesInvocation(t *testing.T) {
	c := newTestConnection()
	c.in <- &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{ResourceBudgets: &protocol.ResourceBudgets{}}}}
	c.in <- &protocol.Envelope{MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: stringPtr("env"), Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: int64Ptr(1), Config: &protocol.DaemonConfiguration{Lsp: &protocol.LspConfiguration{}}}}}
	c.in <- &protocol.Envelope{MessageType: protocol.MessageType_INVOKE, EnvironmentId: stringPtr("env"), InvocationId: stringPtr("123e4567-e89b-42d3-a456-426614174000"), Payload: &protocol.Envelope_Invoke{Invoke: &protocol.Invoke{CapabilityId: stringPtr("echo"), ArgumentsJson: stringPtr(`{"ok":true}`), TimeoutMillis: int64Ptr(0), MaxOutputBytes: int64Ptr(1024), ImageInputTier: imageTierPtr(protocol.ImageInputTier_P720)}}}
	r, err := NewRuntime(RuntimeOptions{EnvironmentID: "env", DaemonVersion: "1.0.0", Connections: fixedConnectionFactory{connection: c}, ApplyConfig: func(_ context.Context, v int64, _ *protocol.DaemonConfiguration) (config.DaemonConfig, error) {
		return config.DaemonConfig{EnvironmentID: "env", ConfigVersion: v}, nil
	}, Capabilities: map[string]CapabilityExecutor{"echo": func(_ context.Context, call CapabilityCall, _ CapabilityContext) (CapabilityResult, error) {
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
	}}})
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
