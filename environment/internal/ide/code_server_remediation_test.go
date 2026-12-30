package ide

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

// Verifies InspectView, CloseView, and ListViews never trigger cold startup when no session exists.
func TestReadOnlyAndCloseManagementDoNotColdStart(t *testing.T) {
	const viewID = "11111111-1111-4111-8111-111111111111"
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{startErr: errors.New("cold startup refused")}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	defer manager.Close(ctx)

	if _, err := manager.InspectView(ctx, viewID, 1); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("InspectView without session error=%v", err)
	}
	if _, err := manager.CloseView(ctx, viewID, 1, ManagedViewCloseDiscard); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("CloseView without session error=%v", err)
	}
	if _, err := manager.ListViews(ctx); FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("ListViews without session error=%v", err)
	}
	supervisor.mu.Lock()
	attempts := len(supervisor.specs)
	supervisor.mu.Unlock()
	if attempts != 0 {
		t.Fatalf("management queries without session triggered %d cold start attempts, want 0", attempts)
	}
}

type blockingManagementManager struct {
	fakeCodeServerManager
	closeViewEntered chan struct{}
	closeViewCtx     chan context.Context
	listViewsEntered chan struct{}
	listViewsCtx     chan context.Context
}

func (m *blockingManagementManager) CloseView(ctx context.Context, viewID string, epoch int64, mode ManagedViewCloseMode) (*ManagedViewCloseResult, error) {
	if m.closeViewEntered != nil {
		select {
		case m.closeViewCtx <- ctx:
		default:
		}
		select {
		case <-m.closeViewEntered:
		default:
			close(m.closeViewEntered)
		}
		<-ctx.Done()
		return nil, ErrCancelled
	}
	return m.fakeCodeServerManager.CloseView(ctx, viewID, epoch, mode)
}

func (m *blockingManagementManager) ListViews(ctx context.Context) ([]ManagedViewInspection, error) {
	if m.listViewsEntered != nil {
		select {
		case m.listViewsCtx <- ctx:
		default:
		}
		select {
		case <-m.listViewsEntered:
		default:
			close(m.listViewsEntered)
		}
		<-ctx.Done()
		return nil, ErrCancelled
	}
	return m.fakeCodeServerManager.ListViews(ctx)
}

type drainingManager struct {
	fakeCodeServerManager
	entered, cancelled, release chan struct{}
	closes                      int
}

func (m *drainingManager) Stop(ctx context.Context) error {
	close(m.entered)
	<-ctx.Done()
	close(m.cancelled)
	<-m.release
	return ctx.Err()
}

func (m *drainingManager) Close(ctx context.Context) error {
	m.closes++
	return ctx.Err()
}

func TestFirstCloseOwnsIdleStopDrain(t *testing.T) {
	manager := &drainingManager{entered: make(chan struct{}), cancelled: make(chan struct{}), release: make(chan struct{})}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	s, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close(context.Background())
	release := sync.OnceFunc(func() { close(manager.release) })
	defer release()
	go s.idleTimerFired()
	select {
	case <-manager.entered:
	case <-time.After(time.Second):
		t.Fatal("idle stop did not start")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	first := make(chan error, 1)
	go func() { first <- s.Close(ctx) }()
	select {
	case <-manager.cancelled:
	case <-time.After(time.Second):
		t.Fatal("Close did not cancel idle stop")
	}
	cancel()
	if err := s.Close(ctx); err != ErrCancelled {
		t.Fatalf("cancelled waiter=%v", err)
	}
	select {
	case err := <-first:
		t.Fatalf("owner returned before drain: %v", err)
	default:
	}
	release()
	err = <-first
	if !errors.Is(err, context.Canceled) || s.Close(context.Background()) != err || manager.closes != 1 {
		t.Fatalf("owner error=%v manager closes=%d", err, manager.closes)
	}
}

// Verifies failed registration cleanup CloseView and resume ListViews derive bounded lifetime contexts.
func TestCleanupPathsHonorServiceLifetimeAndBudget(t *testing.T) {
	t.Run("registerOpenView CloseView cancels on Service.Close", func(t *testing.T) {
		bridge, err := NewBridge()
		if err != nil {
			t.Fatal(err)
		}
		defer bridge.Close(context.Background())
		manager := &blockingManagementManager{
			fakeCodeServerManager: fakeCodeServerManager{registerMode: "drift"},
			closeViewEntered:      make(chan struct{}),
			closeViewCtx:          make(chan context.Context, 1),
		}
		service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
			DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
		})
		if err != nil {
			t.Fatal(err)
		}
		opCtx, cancelOp := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancelOp()
		opDeadline, _ := opCtx.Deadline()
		cmdDone := make(chan *protocol.IdeResult, 1)
		go func() {
			cmdDone <- service.HandleCommand(opCtx, openCommandForTest(t.TempDir(), "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
		}()
		select {
		case <-manager.closeViewEntered:
		case <-time.After(time.Second):
			t.Fatal("CloseView cleanup was not entered")
		}
		gotCtx := <-manager.closeViewCtx
		gotDeadline, hasDeadline := gotCtx.Deadline()
		if !hasDeadline || gotDeadline.After(opDeadline.Add(50*time.Millisecond)) {
			t.Fatalf("CloseView ctx deadline=%v (has=%v) exceeded operation deadline=%v", gotDeadline, hasDeadline, opDeadline)
		}
		closeDone := make(chan error, 1)
		go func() { closeDone <- service.Close(context.Background()) }()
		select {
		case err := <-closeDone:
			if err != nil {
				t.Fatalf("Service.Close failed: %v", err)
			}
		case <-time.After(500 * time.Millisecond):
			t.Fatal("Service.Close blocked by unbounded CloseView context")
		}
		<-cmdDone
	})

	t.Run("reconcileResume ListViews cancels on Service.Close", func(t *testing.T) {
		bridge, err := NewBridge()
		if err != nil {
			t.Fatal(err)
		}
		defer bridge.Close(context.Background())
		manager := &blockingManagementManager{
			listViewsEntered: make(chan struct{}),
			listViewsCtx:     make(chan context.Context, 1),
		}
		service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
			DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
		})
		if err != nil {
			t.Fatal(err)
		}
		root := t.TempDir()
		opened := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
		if !opened.GetOk() {
			t.Fatalf("open reply=%v", opened)
		}
		expireBindingAuthorityForResume(t, service, opened.GetViewId())
		manager.mu.Lock()
		manager.registerMode = "before-error"
		manager.mu.Unlock()
		resume := openCommandForTest(root, opened.GetViewId(), "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
		resume.Mode = protocol.IdeOpenMode_RESUME
		resume.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
		opCtx, cancelOp := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancelOp()
		opDeadline, _ := opCtx.Deadline()
		cmdDone := make(chan *protocol.IdeResult, 1)
		go func() {
			cmdDone <- service.HandleCommand(opCtx, resume)
		}()
		select {
		case <-manager.listViewsEntered:
		case <-time.After(time.Second):
			t.Fatal("ListViews reconciliation was not entered")
		}
		gotCtx := <-manager.listViewsCtx
		gotDeadline, hasDeadline := gotCtx.Deadline()
		if !hasDeadline || gotDeadline.After(opDeadline.Add(50*time.Millisecond)) {
			t.Fatalf("ListViews ctx deadline=%v (has=%v) exceeded operation deadline=%v", gotDeadline, hasDeadline, opDeadline)
		}
		closeDone := make(chan error, 1)
		go func() { closeDone <- service.Close(context.Background()) }()
		select {
		case err := <-closeDone:
			if err != nil {
				t.Fatalf("Service.Close failed: %v", err)
			}
		case <-time.After(500 * time.Millisecond):
			t.Fatal("Service.Close blocked by unbounded ListViews context")
		}
		<-cmdDone
	})
}

// Verifies Close racing with EnsureStarted never publishes a session after close and reclaims started processes.
func TestEnsureStartedConcurrentCloseRace(t *testing.T) {
	for i := 0; i < 20; i++ {
		root := t.TempDir()
		installFakeDistribution(t, root)
		supervisor := &fakeSupervisor{}
		manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
		var wg sync.WaitGroup
		wg.Add(2)
		var session *CodeServerSession
		var startErr, closeErr error
		go func() {
			defer wg.Done()
			session, startErr = manager.EnsureStarted(context.Background())
		}()
		go func() {
			defer wg.Done()
			closeErr = manager.Close(context.Background())
		}()
		wg.Wait()
		if closeErr != nil {
			t.Fatalf("iteration %d: closeErr=%v", i, closeErr)
		}
		if manager.Session() != nil {
			t.Fatalf("iteration %d: closed manager still exposes session %+v (startErr=%v, returned=%+v)", i, manager.Session(), startErr, session)
		}
	}
}

// Verifies watchExit distinguishes real process exit from ProcessScopeNotConvergedError without masking zombies.
func TestWatchExitDistinguishesRealExitFromUnconvergedScope(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	waitErrCh := make(chan error, 1)
	supervisor := &waitErrorSupervisor{waitErr: waitErrCh, terminateErr: &native.ProcessScopeNotConvergedError{Cause: errors.New("still alive")}}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{URL: bridge.URL, Token: bridge.Secret})
	unexpectedExits := make(chan uint64, 4)
	manager.OnUnexpectedExit(func(gen uint64) { unexpectedExits <- gen })
	events := make(chan IdeServiceEvent, 16)
	service, err := NewService(fakeIDEConfig(root), supervisor, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999",
		Bridge:           bridge,
		Manager:          manager,
		MaxViews:         1,
		OnEvent:          func(e IdeServiceEvent) { events <- e },
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		supervisor.setTerminateErr(nil)
		_ = service.Close(context.Background())
	}()

	// Manually bring up code-server and an active view + stream via EnsureStarted + RegisterView?
	// Use fake HTTP management endpoint on supervisor's fake process so HandleCommand(OPEN_VIEW) works end-to-end.
	opened := service.HandleCommand(context.Background(), openCommandForTest(t.TempDir(), "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open failed: %v", opened)
	}
	upstream, err := service.ResolveView(context.Background(), transport.ViewRequest{
		ViewID: opened.GetViewId(), BindingEpoch: opened.GetBindingEpoch(), Mode: "http", Method: "GET", Path: "/",
	})
	if err != nil {
		t.Fatalf("ResolveView failed: %v", err)
	}

	// Inject ProcessScopeNotConvergedError from process.Wait().
	waitErrCh <- &native.ProcessScopeNotConvergedError{Cause: errors.New("helper did not prove cleanup")}

	// Stream must be aborted and views invalidated rather than silently ignored.
	select {
	case <-upstream.Context.Done():
	case <-time.After(time.Second):
		t.Fatal("unconverged wait error was silently ignored; active stream was not cancelled")
	}
	upstream.Release()

	// Must NOT masquerade as a clean/confirmed unexpected exit via OnUnexpectedExit.
	select {
	case gen := <-unexpectedExits:
		t.Fatalf("ProcessScopeNotConvergedError must not fire OnUnexpectedExit (got gen %d)", gen)
	case <-time.After(50 * time.Millisecond):
	}

	if manager.Session() != nil {
		t.Fatal("manager retained session after ProcessScopeNotConvergedError")
	}
	if service.CanStartUpdate() {
		t.Fatal("CanStartUpdate returned true while process scope is unconverged")
	}
	state := service.GetViewState(opened.GetViewId())
	if state == nil || state.GetState() != protocol.IdeViewState_CLOSING {
		t.Fatalf("view state=%v, want CLOSING while scope is unconverged", state)
	}

	// Opening another view must fail with CLEANUP_FAILED while Terminate still fails.
	second := service.HandleCommand(context.Background(), openCommandForTest(t.TempDir(), "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if second.GetOk() || second.GetCode() != "CLEANUP_FAILED" {
		t.Fatalf("replacement open during unconverged scope=%v, want CLEANUP_FAILED", second)
	}

	// Once Terminate genuinely converges, capacity is restored.
	supervisor.setTerminateErr(nil)
	recovered := service.HandleCommand(context.Background(), openCommandForTest(t.TempDir(), "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if !recovered.GetOk() {
		t.Fatalf("replacement open after convergence failed: %v", recovered)
	}
}

// Verifies Close racing with login completion never publishes a session and joins watchExit before returning.
func TestCloseDuringLoginAbandonsSessionAndJoinsWatchExit(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	loginEntered := make(chan struct{})
	releaseLogin := make(chan struct{})
	supervisor := &loginHookSupervisor{loginEntered: loginEntered, releaseLogin: releaseLogin}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})

	defer manager.Close(context.Background())
	release := sync.OnceFunc(func() { close(releaseLogin) })
	defer release()

	startRes := make(chan struct {
		session *CodeServerSession
		err     error
	}, 1)
	go func() {
		s, err := manager.EnsureStarted(context.Background())
		startRes <- struct {
			session *CodeServerSession
			err     error
		}{s, err}
	}()
	select {
	case <-loginEntered:
	case <-time.After(2 * time.Second):
		t.Fatal("startup did not reach login")
	}

	// Begin Close while login is in flight; release login so it returns HTTP 302 with cookie right as Close runs.
	closeDone := make(chan error, 1)
	go func() { closeDone <- manager.Close(context.Background()) }()
	deadline := time.Now().Add(time.Second)
	for {
		m := manager.(*codeServerManager)
		m.mu.Lock()
		closed := m.closed
		m.mu.Unlock()
		if closed {
			break
		}
		if !time.Now().Before(deadline) {
			t.Fatal("Close did not start during login")
		}
		time.Sleep(time.Millisecond)
	}
	release()

	if err := <-closeDone; err != nil {
		t.Fatalf("Close failed: %v", err)
	}
	started := <-startRes
	if started.session != nil || started.err == nil {
		t.Fatalf("EnsureStarted returned session after concurrent Close: session=%+v err=%v", started.session, started.err)
	}
	if manager.Session() != nil {
		t.Fatalf("closed manager still exposes session %+v", manager.Session())
	}
	m := manager.(*codeServerManager)
	m.mu.Lock()
	remainingWatchers := len(m.activeWatchers)
	m.mu.Unlock()
	if remainingWatchers != 0 {
		t.Fatalf("Close returned with %d active watchExit goroutines remaining", remainingWatchers)
	}
}

// Verifies a non-convergence Wait error invalidates views, sets crashUnconverged, and recovers only when Stop succeeds.
func TestWatchExitGenericWaitErrorTriggersRecoveryNotCleanExit(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	waitErrCh := make(chan error, 1)
	supervisor := &waitErrorSupervisor{waitErr: waitErrCh, terminateErr: errors.New("terminate temporarily failed")}
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{URL: bridge.URL, Token: bridge.Secret})
	unexpectedExits := make(chan uint64, 4)
	manager.OnUnexpectedExit(func(gen uint64) { unexpectedExits <- gen })
	service, err := NewService(fakeIDEConfig(root), supervisor, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager, MaxViews: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		supervisor.setTerminateErr(nil)
		_ = service.Close(context.Background())
	}()

	opened := service.HandleCommand(context.Background(), openCommandForTest(t.TempDir(), "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !opened.GetOk() {
		t.Fatalf("open failed: %v", opened)
	}
	waitErrCh <- errors.New("cannot wait for the process scope helper")

	// Wait for background recovery attempt to settle (it fails because terminateErr is set).
	deadline := time.Now().Add(time.Second)
	for {
		service.mu.Lock()
		unconverged := service.crashUnconverged
		recovering := service.crashRecovery != nil
		service.mu.Unlock()
		if unconverged && !recovering {
			break
		}
		if !time.Now().Before(deadline) {
			t.Fatal("failed recovery did not settle")
		}
		time.Sleep(5 * time.Millisecond)
	}
	select {
	case gen := <-unexpectedExits:
		t.Fatalf("Wait error must not fire OnUnexpectedExit (got gen %d)", gen)
	default:
	}
	if service.CanStartUpdate() {
		t.Fatal("CanStartUpdate returned true after failed wait recovery")
	}
	supervisor.setTerminateErr(nil)
	recovered := service.HandleCommand(context.Background(), openCommandForTest(t.TempDir(), "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if !recovered.GetOk() {
		t.Fatalf("open after Stop convergence failed: %v", recovered)
	}
}

type loginHookSupervisor struct {
	base         fakeSupervisor
	loginEntered chan struct{}
	releaseLogin chan struct{}
	once         sync.Once
}

func (s *loginHookSupervisor) Start(ctx context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	return s.base.start(ctx, spec, func(orig http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/login" {
				s.once.Do(func() { close(s.loginEntered) })
				<-s.releaseLogin
			}
			orig.ServeHTTP(w, r)
		})
	})
}

func (s *loginHookSupervisor) Close(ctx context.Context) error { return s.base.Close(ctx) }

// Verifies stale generation exit callbacks do not kill or invalidate a newer generation.
func TestStaleGenerationExitCallbackIgnored(t *testing.T) {
	bridge, err := NewBridge()
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close(context.Background())
	manager := &fakeCodeServerManager{}
	service, err := NewService(config.DaemonConfig{DataDir: t.TempDir()}, nil, ServiceOptions{
		DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Bridge: bridge, Manager: manager,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close(context.Background())

	root := t.TempDir()
	first := service.HandleCommand(context.Background(), openCommandForTest(root, "11111111-1111-4111-8111-111111111111", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
	if !first.GetOk() {
		t.Fatalf("first open=%v", first)
	}
	// Simulate generation 1 stopped and generation 2 started.
	if err := manager.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}
	second := service.HandleCommand(context.Background(), openCommandForTest(root, "22222222-2222-4222-8222-222222222222", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
	if !second.GetOk() {
		t.Fatalf("second open=%v", second)
	}
	manager.mu.Lock()
	stopsBefore := manager.stopCalls
	listeners := append([]func(uint64){}, manager.listeners...)
	manager.mu.Unlock()

	// Deliver stale generation 1 exit callback while generation 2 is active.
	for _, listener := range listeners {
		listener(1)
	}
	time.Sleep(30 * time.Millisecond)

	manager.mu.Lock()
	stopsAfter := manager.stopCalls
	manager.mu.Unlock()
	if stopsAfter != stopsBefore {
		t.Fatalf("stale generation 1 exit triggered Stop (before=%d after=%d)", stopsBefore, stopsAfter)
	}
	if state := service.GetViewState(second.GetViewId()); state == nil || state.GetState() != protocol.IdeViewState_OPEN {
		t.Fatalf("stale generation 1 exit invalidated generation 2 view: %v", state)
	}
}

type waitErrorSupervisor struct {
	mu           sync.Mutex
	base         fakeSupervisor
	waitErr      chan error
	terminateErr error
	proc         *waitErrorProcess
}

func (s *waitErrorSupervisor) setTerminateErr(err error) {
	s.mu.Lock()
	s.terminateErr = err
	if s.proc != nil {
		s.proc.mu.Lock()
		s.proc.terminateErr = err
		s.proc.mu.Unlock()
	}
	s.mu.Unlock()
}

func (s *waitErrorSupervisor) Start(ctx context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	raw, err := s.base.start(ctx, spec, wrapWithFakeManagement)
	if err != nil {
		return nil, err
	}
	fp := raw.(*fakeProcess)
	s.mu.Lock()
	proc := &waitErrorProcess{fakeProcess: fp, waitErr: s.waitErr, terminateErr: s.terminateErr}
	s.proc = proc
	s.mu.Unlock()
	return proc, nil
}

func (s *waitErrorSupervisor) Close(ctx context.Context) error { return s.base.Close(ctx) }

type waitErrorProcess struct {
	*fakeProcess
	mu           sync.Mutex
	waitErr      chan error
	terminateErr error
}

func (p *waitErrorProcess) Wait(ctx context.Context) (native.ProcessExit, error) {
	select {
	case err := <-p.waitErr:
		return native.ProcessExit{}, err
	case result := <-p.exit:
		return result, nil
	case <-ctx.Done():
		return native.ProcessExit{}, ctx.Err()
	}
}

func (p *waitErrorProcess) Terminate(ctx context.Context, grace time.Duration) error {
	p.mu.Lock()
	err := p.terminateErr
	p.mu.Unlock()
	if err != nil {
		return err
	}
	return p.fakeProcess.Terminate(ctx, grace)
}

func wrapWithFakeManagement(next http.Handler) http.Handler {
	var mu sync.Mutex
	views := make(map[string]ManagedViewInspection)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == managementBase {
			mu.Lock()
			list := make([]ManagedViewInspection, 0, len(views))
			for _, v := range views {
				list = append(list, v)
			}
			mu.Unlock()
			_ = json.NewEncoder(w).Encode(map[string]any{"views": list})
			return
		}
		if strings.HasPrefix(r.URL.Path, managementBase+"/") {
			viewID := strings.TrimPrefix(r.URL.Path, managementBase+"/")
			switch r.Method {
			case http.MethodPost:
				var payload struct {
					BindingEpoch  string `json:"bindingEpoch"`
					WorkspacePath string `json:"workspacePath"`
				}
				_ = json.NewDecoder(r.Body).Decode(&payload)
				v := ManagedViewInspection{ViewID: viewID, BindingEpoch: payload.BindingEpoch, WorkspacePath: payload.WorkspacePath, State: ManagedViewOpen}
				mu.Lock()
				views[viewID] = v
				mu.Unlock()
				_ = json.NewEncoder(w).Encode(v)
				return
			case http.MethodDelete:
				mu.Lock()
				v := views[viewID]
				delete(views, viewID)
				mu.Unlock()
				v.State = ManagedViewClosed
				res := ManagedViewCloseResult{ManagedViewInspection: v}
				res.Cleanup.Complete = true
				_ = json.NewEncoder(w).Encode(res)
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}
