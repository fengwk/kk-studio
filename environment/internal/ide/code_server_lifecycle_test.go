package ide

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// Verifies inherited environment is preserved and bridge credentials are injected on each launch.
func TestLaunchEnvironment(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	t.Setenv("http_proxy", "http://host.invalid:1")
	const documentsEnv = "KK_STUDIO_IDE_BRIDGE_DOCUMENTS_TOKEN"
	t.Setenv(documentsEnv, "inherited-test-value")
	supervisor := &fakeSupervisor{}
	cfg := fakeIDEConfig(root)
	service, err := NewService(cfg, supervisor, ServiceOptions{DaemonInstanceID: "11111111-1111-4111-8111-111111111111"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = service.Close(context.Background()) })
	manager := service.manager
	if _, err := manager.EnsureStarted(context.Background()); err != nil {
		t.Fatal(err)
	}
	if err := manager.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := manager.EnsureStarted(context.Background()); err != nil {
		t.Fatal(err)
	}
	supervisor.mu.Lock()
	specs := append([]native.ProcessSpec(nil), supervisor.specs...)
	supervisor.mu.Unlock()
	if len(specs) != 2 {
		t.Fatalf("launches=%d", len(specs))
	}
	for index, spec := range specs {
		environment := make(map[string]string)
		for _, entry := range spec.Env {
			key, value, ok := strings.Cut(entry, "=")
			if ok {
				environment[key] = value
			}
		}
		legacy := environment["KK_STUDIO_IDE_BRIDGE_TOKEN"]
		documents := environment[documentsEnv]
		management := environment["KK_STUDIO_IDE_MANAGEMENT_TOKEN"]
		if environment["http_proxy"] != "http://host.invalid:1" || environment["KK_STUDIO_IDE_BRIDGE_URL"] != service.bridge.URL ||
			legacy != service.bridge.Secret || documents == "" || documents != service.bridge.documentsSecret || management == "" ||
			environment["KK_STUDIO_CODE_SERVER_DATA_DIR"] != IDEPathsFor(cfg).RuntimeDir {
			t.Fatalf("launch %d environment missing inherited or bridge values", index)
		}
		if legacy == documents || management == legacy || management == documents || strings.Contains(strings.Join(spec.Args, "\x00"), documents) {
			t.Fatalf("launch %d did not isolate the document credential to its environment variable", index)
		}
	}
	if os.Getenv(documentsEnv) != "inherited-test-value" {
		t.Fatal("managed launch changed the Daemon environment")
	}
	// prepareStart enforces owner-only ACLs through EnsurePrivateDirectory; POSIX mode bits are checked only where they represent that contract.
	info, err := os.Lstat(IDEPathsFor(cfg).RuntimeDir)
	if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		t.Fatalf("managed runtime data directory is not a real directory: info=%v err=%v", info, err)
	}
	if runtime.GOOS != "windows" && info.Mode().Perm()&0o077 != 0 {
		t.Fatalf("managed runtime data directory permissions: info=%v", info)
	}
	if err := service.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
}

// Verifies failed termination preserves the IPC directory until a close retry converges.
func TestStartupTerminationFailure(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{loginStatus: http.StatusUnauthorized, terminateErr: errors.New("cannot terminate")}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	if _, err := manager.EnsureStarted(context.Background()); SafeMessage(err) != "code-server startup failed (code-server login failed) and could not be terminated" {
		t.Fatalf("startup error=%v", err)
	}
	var directory string
	if runtime.GOOS != "windows" {
		directory = filepath.Dir(supervisor.lastSessionSocket(t))
		if _, err := os.Stat(directory); err != nil {
			t.Errorf("IPC directory not preserved after startup: %v", err)
		}
	}
	if err := manager.Close(context.Background()); err == nil || err.Error() != "cannot terminate" {
		t.Fatalf("close termination error=%v", err)
	}
	if directory != "" {
		if _, err := os.Stat(directory); err != nil {
			t.Errorf("IPC directory not preserved after failed close: %v", err)
		}
	}
	supervisor.mu.Lock()
	process := supervisor.proc
	supervisor.mu.Unlock()
	process.terminateErr = nil
	if err := manager.Close(context.Background()); err != nil {
		t.Fatalf("convergent close retry: %v", err)
	}
	if directory != "" {
		if _, err := os.Stat(directory); !os.IsNotExist(err) {
			t.Fatalf("IPC directory remains after close retry: %v", err)
		}
	}
}

// Verifies a reset login connection triggers IPC cleanup before the startup error returns.
func TestLoginReset(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{resetLogin: true}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	if _, err := manager.EnsureStarted(context.Background()); SafeMessage(err) != "code-server login failed" {
		t.Fatalf("login reset error=%v", err)
	}
	if runtime.GOOS != "windows" {
		if _, err := os.Stat(filepath.Dir(supervisor.lastSessionSocket(t))); !os.IsNotExist(err) {
			t.Errorf("IPC directory remains after login failed: %v", err)
		}
	}
	if err := manager.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
}

// Verifies native Start errors allow cleanup only when the supervisor proves convergence.
func TestNativeStartFailureIPC(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Unix session socket is not used on Windows")
	}
	for _, test := range []struct {
		name     string
		startErr error
		retain   bool
	}{
		{"converged", errors.New("native start failed"), false},
		{"unproven", &native.ProcessScopeNotConvergedError{Cause: errors.New("native start failed")}, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			root := t.TempDir()
			installFakeDistribution(t, root)
			supervisor := &fakeSupervisor{startErr: test.startErr, loginStatus: http.StatusUnauthorized}
			manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
			if _, err := manager.EnsureStarted(context.Background()); SafeMessage(err) != "code-server could not be started" {
				t.Fatalf("native startup error=%v", err)
			}
			directory := filepath.Dir(supervisor.lastSessionSocket(t))
			t.Cleanup(func() {
				if err := os.RemoveAll(directory); err != nil {
					t.Error(err)
				}
			})
			if test.retain {
				if _, err := os.Stat(directory); err != nil {
					t.Fatalf("IPC directory not preserved for the unproven attempt: %v", err)
				}
				supervisor.startErr = nil
				if _, err := manager.EnsureStarted(context.Background()); SafeMessage(err) != "code-server login failed" {
					t.Fatalf("replacement startup error=%v", err)
				}
				if next := filepath.Dir(supervisor.lastSessionSocket(t)); next == directory {
					t.Error("replacement reused the unproven attempt's IPC directory")
				}
			} else if _, err := os.Stat(directory); !os.IsNotExist(err) {
				t.Errorf("IPC directory remains after convergent native start failure: %v", err)
			}
			if err := manager.Close(context.Background()); err != nil {
				t.Fatal(err)
			}
			if test.retain {
				if _, err := os.Stat(directory); err != nil {
					t.Fatalf("later cleanup touched the unproven attempt's IPC directory: %v", err)
				}
			}
		})
	}
}

// Verifies an already-cancelled caller never starts a supervised process.
func TestAlreadyCancelledStartup(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := manager.EnsureStarted(ctx); !errors.Is(err, ErrCancelled) {
		t.Fatalf("cancelled startup error=%v", err)
	}
	if supervisor.count() != 0 {
		t.Fatalf("spawned %d processes", supervisor.count())
	}
	if err := manager.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
}

// Verifies a cancelled startup waiter leaves the shared launch running for another caller.
func TestSharedStartupCancellation(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	startGate := make(chan struct{})
	startEntered := make(chan struct{})
	supervisor := &fakeSupervisor{startHook: func(context.Context) { close(startEntered); <-startGate }}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	firstResult := make(chan error, 1)
	go func() { _, err := manager.EnsureStarted(context.Background()); firstResult <- err }()
	waitForSupervisorEntry(t, startEntered, firstResult, "shared startup did not begin")
	waiter := newSignaledCancelContext()
	secondResult := make(chan error, 1)
	go func() { _, err := manager.EnsureStarted(waiter); secondResult <- err }()
	select {
	case <-waiter.entered:
	case <-time.After(time.Second):
		t.Fatal("second caller did not join startup")
	}
	waiter.cancel()
	if err := <-secondResult; !errors.Is(err, ErrCancelled) {
		t.Fatalf("cancelled waiter error=%v", err)
	}
	close(startGate)
	if err := <-firstResult; err != nil {
		t.Fatalf("shared startup error=%v", err)
	}
	if supervisor.count() != 1 {
		t.Fatalf("launches=%d", supervisor.count())
	}
	if err := manager.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
}

type delayedWaiter struct {
	context.Context
	entered, release, rejoined chan struct{}
	once                       sync.Once
}

func (w *delayedWaiter) Done() <-chan struct{} {
	select {
	case <-w.entered:
		w.once.Do(func() { close(w.rejoined) })
	default:
		close(w.entered)
		<-w.release
	}
	return w.Context.Done()
}

// A delayed waiter follows the current launch, not a stale attempt's failure.
func TestSharedStartupDelayedWaiter(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	first, second := make(chan struct{}), make(chan struct{})
	allowFirst := sync.OnceFunc(func() { close(first) })
	allowSecond := sync.OnceFunc(func() { close(second) })
	supervisor := &fakeSupervisor{loginStatus: http.StatusUnauthorized, startHook: func(context.Context) { <-first }}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	defer manager.Close(context.Background())
	defer allowFirst()
	defer allowSecond()
	waiter := &delayedWaiter{Context: t.Context(), entered: make(chan struct{}), release: make(chan struct{}), rejoined: make(chan struct{})}
	release := sync.OnceFunc(func() { close(waiter.release) })
	defer release()
	late := make(chan *CodeServerSession, 1)
	go func() { session, _ := manager.EnsureStarted(waiter); late <- session }()
	select {
	case <-waiter.entered:
	case <-time.After(startupTimeout):
		t.Fatal("waiter did not enter A")
	}
	observer := newSignaledCancelContext()
	defer observer.cancel()
	failed := make(chan error, 1)
	go func() { _, err := manager.EnsureStarted(observer); failed <- err }()
	waitForSupervisorEntry(t, observer.entered, failed, "observer did not join A")
	allowFirst()
	if err := <-failed; FailureCode(err) != "UNAVAILABLE" {
		t.Fatalf("A failure=%v", err)
	}
	started := make(chan struct{})
	supervisor.loginStatus = 0
	supervisor.startHook = func(context.Context) { close(started); <-second }
	ready := make(chan error, 1)
	go func() { _, err := manager.EnsureStarted(t.Context()); ready <- err }()
	waitForSupervisorEntry(t, started, ready, "B did not start")
	release()
	select {
	case <-waiter.rejoined:
	case <-late:
		t.Fatal("waiter returned before B was ready")
	case <-time.After(startupTimeout):
		t.Fatal("waiter did not join B")
	}
	allowSecond()
	if err := <-ready; err != nil {
		t.Fatal(err)
	}
	if got := <-late; got == nil || *got != *manager.Session() || supervisor.count() != 2 {
		t.Fatal("late waiter did not share the second launch")
	}
}

type beforeRegisterManager struct {
	CodeServerManager
	beforeStart, beforeSession, beforeRegister func()
}

func (m *beforeRegisterManager) EnsureStarted(ctx context.Context) (*CodeServerSession, error) {
	if m.beforeStart != nil {
		m.beforeStart()
	}
	return m.CodeServerManager.EnsureStarted(ctx)
}

func (m *beforeRegisterManager) Session() *CodeServerSession {
	if hook := m.beforeSession; hook != nil {
		m.beforeSession = nil // The exit callback also reads Session.
		hook()
	}
	return m.CodeServerManager.Session()
}

func (m *beforeRegisterManager) RegisterView(ctx context.Context, generation uint64, id string, epoch int64, workspace string) (*ManagedViewInspection, error) {
	if m.beforeRegister != nil {
		m.beforeRegister()
	}
	return m.CodeServerManager.RegisterView(ctx, generation, id, epoch, workspace)
}

// Recovery may complete before or after selecting the session for registration.
func TestCreateExitBeforeRegistration(t *testing.T) {
	for _, name := range []string{"stopped", "replaced", "create before session", "resume before session"} {
		replace := name != "stopped"
		t.Run(name, func(t *testing.T) {
			root := t.TempDir()
			installFakeDistribution(t, root)
			var posts atomic.Int32
			supervisor := &fakeSupervisor{managementHandler: func(w http.ResponseWriter, r *http.Request) {
				if r.Method != http.MethodPost {
					w.WriteHeader(http.StatusMethodNotAllowed)
					return
				}
				var view ManagedViewInspection
				if err := json.NewDecoder(r.Body).Decode(&view); err != nil {
					t.Error(err)
					return
				}
				view.ViewID, view.State = expiryTestViewID, ManagedViewOpen
				posts.Add(1)
				_ = json.NewEncoder(w).Encode(view)
			}}
			cfg := fakeIDEConfig(root)
			manager := NewCodeServerManager(cfg, supervisor, BridgeCredentials{})
			exited := make(chan struct{})
			var service *Service
			wrapped := &beforeRegisterManager{CodeServerManager: manager}
			exit := func() {
				supervisor.mu.Lock()
				proc := supervisor.proc
				supervisor.mu.Unlock()
				proc.exit <- native.ProcessExit{Code: intPointer(7)}
				ctx, cancel := context.WithTimeout(t.Context(), startupTimeout)
				defer cancel()
				select {
				case <-exited:
				case <-ctx.Done():
					t.Fatal("exit callback blocked")
				}
				if err := service.awaitReady(ctx); err != nil {
					t.Fatal(err)
				}
				if replace {
					if _, err := manager.EnsureStarted(ctx); err != nil {
						t.Fatal(err)
					}
				}
			}
			var err error
			service, err = NewService(cfg, supervisor, ServiceOptions{DaemonInstanceID: "99999999-9999-4999-8999-999999999999", Manager: wrapped})
			if err != nil {
				t.Fatal(err)
			}
			defer service.Close(context.Background())
			manager.OnUnexpectedExit(func(uint64) { close(exited) })
			directory, err := CanonicalDirectory(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			command := openCommandForTest(directory, expiryTestViewID, expiryTestClaimID)
			switch name {
			case "create before session":
				if _, err := manager.EnsureStarted(t.Context()); err != nil {
					t.Fatal(err)
				}
				wrapped.beforeStart = exit
			case "resume before session":
				opened := service.HandleCommand(t.Context(), command)
				if !opened.GetOk() || posts.Load() != 1 {
					t.Fatalf("initial open: %s", opened.GetCode())
				}
				posts.Store(0)
				expireBindingAuthorityForResume(t, service, expiryTestViewID)
				command = openCommandForTest(directory, expiryTestViewID, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
				command.Mode = protocol.IdeOpenMode_RESUME
				command.ExpectedBindingEpoch = int64Pointer(opened.GetBindingEpoch())
				wrapped.beforeSession = exit
			default:
				wrapped.beforeRegister = exit
			}
			result := service.HandleCommand(t.Context(), command)
			assertWorkspaceFolder(t, filepath.Join(service.paths.ViewsDir, expiryTestViewID+".code-workspace"), directory)
			if result.GetOk() || result.GetCode() != "BUSY" || service.HasActiveViews() {
				t.Fatalf("stale open: %s active=%v", result.GetCode(), service.HasActiveViews())
			}
			want := 1
			if replace {
				want++
			}
			if supervisor.count() != want || posts.Load() != 0 {
				t.Fatalf("launches=%d want %d, replacement registrations=%d want 0", supervisor.count(), want, posts.Load())
			}
		})
	}
}

// Verifies close cancels and joins startup before making the manager permanently closed.
func TestCloseDuringStartup(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	startEntered := make(chan struct{})
	supervisor := &fakeSupervisor{startHook: func(ctx context.Context) { close(startEntered); <-ctx.Done() }}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	startResult := make(chan error, 1)
	go func() { _, err := manager.EnsureStarted(context.Background()); startResult <- err }()
	waitForSupervisorEntry(t, startEntered, startResult, "startup did not enter supervisor")
	closeResult := make(chan error, 1)
	go func() { closeResult <- manager.Close(context.Background()) }()
	select {
	case err := <-closeResult:
		if err != nil {
			t.Fatalf("close during startup=%v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("close did not join startup")
	}
	if err := <-startResult; err == nil {
		t.Fatal("in-flight startup unexpectedly succeeded")
	}
	if _, err := manager.EnsureStarted(context.Background()); SafeMessage(err) != "ide service is closed" {
		t.Fatalf("start after close=%v", err)
	}
}

// Verifies an exited process scope is terminated before a replacement process starts.
func TestConvergeExitedScope(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{}).(*codeServerManager)
	first, err := manager.EnsureStarted(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	supervisor.mu.Lock()
	oldProcess := supervisor.proc
	supervisor.mu.Unlock()
	oldProcess.exit <- native.ProcessExit{Code: intPointer(7)}
	deadline := time.Now().Add(time.Second)
	for manager.Session() != nil && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	second, err := manager.EnsureStarted(context.Background())
	if err != nil || second.PID == first.PID {
		t.Fatalf("replacement session=%+v err=%v", second, err)
	}
	if oldProcess.terminateCalls == 0 {
		t.Fatal("exited process scope was not converged before restart")
	}
	if err := manager.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
}

// Verifies intentional stops stay quiet while unexpected exits notify exactly once.
func TestUnexpectedExitNotification(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{}).(*codeServerManager)
	exits := make(chan uint64, 4)
	manager.OnUnexpectedExit(func(generation uint64) { exits <- generation })
	first, err := manager.EnsureStarted(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if err := manager.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}
	select {
	case generation := <-exits:
		t.Fatalf("intentional stop notified generation %d", generation)
	case <-time.After(10 * time.Millisecond):
	}
	second, err := manager.EnsureStarted(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	supervisor.mu.Lock()
	process := supervisor.proc
	supervisor.mu.Unlock()
	process.exit <- native.ProcessExit{Code: intPointer(9)}
	select {
	case generation := <-exits:
		if generation != second.Generation {
			t.Fatalf("notified generation=%d want %d (first=%d)", generation, second.Generation, first.Generation)
		}
	case <-time.After(time.Second):
		t.Fatal("unexpected exit not notified")
	}
	select {
	case generation := <-exits:
		t.Fatalf("duplicate exit notification for %d", generation)
	case <-time.After(10 * time.Millisecond):
	}
	if err := manager.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
}

// Verifies concurrent close callers share termination and cancellation only detaches the waiter.
func TestConcurrentStopWaiterCancellation(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	gate := make(chan struct{})
	entered := make(chan struct{})
	supervisor := &fakeSupervisor{terminateGate: gate, terminateEntered: entered}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{})
	if _, err := manager.EnsureStarted(context.Background()); err != nil {
		t.Fatal(err)
	}
	firstResult := make(chan error, 1)
	go func() { firstResult <- manager.Stop(context.Background()) }()
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("first stop did not enter termination")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if err := manager.Close(ctx); !errors.Is(err, ErrCancelled) {
		t.Fatalf("cancelled close waiter=%v", err)
	}
	close(gate)
	if err := <-firstResult; err != nil {
		t.Fatalf("shared stop=%v", err)
	}
	if err := manager.Close(context.Background()); err != nil {
		t.Fatalf("final close=%v", err)
	}
}

// Verifies close surfaces termination failures and preserves private IPC diagnostics for retry.
func TestTerminationFailureOnClose(t *testing.T) {
	root := t.TempDir()
	installFakeDistribution(t, root)
	supervisor := &fakeSupervisor{}
	manager := NewCodeServerManager(fakeIDEConfig(root), supervisor, BridgeCredentials{}).(*codeServerManager)
	if _, err := manager.EnsureStarted(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := manager.ListViews(context.Background()); err == nil || err.Error() != "managed view rejected (UNAVAILABLE)" {
		t.Fatalf("missing management API error=%v", err)
	}
	supervisor.mu.Lock()
	process := supervisor.proc
	supervisor.mu.Unlock()
	supervisor.terminateErr = errors.New("cannot terminate")
	process.terminateErr = supervisor.terminateErr
	if err := manager.Close(context.Background()); err == nil || err.Error() != "cannot terminate" {
		t.Fatalf("close error=%v", err)
	}
	if runtime.GOOS != "windows" {
		if _, err := os.Stat(filepath.Dir(supervisor.lastSessionSocket(t))); err != nil {
			t.Fatalf("IPC directory was removed after failed termination: %v", err)
		}
	}
	process.terminateErr = nil
	if err := manager.Close(context.Background()); err != nil {
		t.Fatalf("close retry=%v", err)
	}
}

type signaledCancelContext struct {
	context.Context
	entered chan struct{}
	cancel  context.CancelFunc
	once    sync.Once
}

func newSignaledCancelContext() *signaledCancelContext {
	ctx, cancel := context.WithCancel(context.Background())
	return &signaledCancelContext{Context: ctx, entered: make(chan struct{}), cancel: cancel}
}
func (ctx *signaledCancelContext) Done() <-chan struct{} {
	ctx.once.Do(func() { close(ctx.entered) })
	return ctx.Context.Done()
}

// waitForSupervisorEntry waits until a startup attempt reaches the supervisor. The
// deadline is the production startup budget instead of a scheduling guess, because a
// loaded runner can spend seconds in storage preparation before the supervisor handoff.
func waitForSupervisorEntry(t *testing.T, entered <-chan struct{}, result <-chan error, message string) {
	t.Helper()
	timer := time.NewTimer(startupTimeout)
	defer timer.Stop()
	select {
	case <-entered:
	case err := <-result:
		t.Fatalf("%s: startup ended before entering the supervisor: %v", message, err)
	case <-timer.C:
		t.Fatalf("%s", message)
	}
}
