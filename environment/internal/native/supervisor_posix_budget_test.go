//go:build linux || darwin

package native

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

// Verifies POSIX timing constants stay aligned with the shared supervisor contract.
func TestPOSIXSupervisorBudgets(t *testing.T) {
	budgets := map[string]struct {
		got  time.Duration
		want time.Duration
	}{
		"default grace":     {got: defaultGracePeriod, want: time.Second},
		"force kill":        {got: posixForceKillBudget, want: time.Second},
		"helper grace":      {got: helperGracePeriod, want: 600 * time.Millisecond},
		"poll interval":     {got: scopePollInterval, want: 5 * time.Millisecond},
		"scope start":       {got: scopeStartBudget, want: 20 * time.Second},
		"scope convergence": {got: scopeConvergeBudget, want: 4 * time.Second},
	}
	for name, budget := range budgets {
		if budget.got != budget.want {
			t.Errorf("%s budget = %s, want %s", name, budget.got, budget.want)
		}
	}
}

// Verifies Close routes through the specified one-second default grace.
func TestPOSIXSupervisor_CloseUsesDefaultGrace(t *testing.T) {
	stdinReader, stdinWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	stdoutReader, stdoutWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	stderrReader, stderrWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	ownerReader, ownerWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	_ = stdinReader.Close()
	_ = stdoutWriter.Close()
	_ = stderrWriter.Close()
	_ = ownerReader.Close()
	done := make(chan struct{})
	close(done)
	supervisor := &PosixSupervisor{processes: make(map[int]*posixProcess)}
	process := &posixProcess{
		supervisor: supervisor,
		pid:        42,
		sid:        42,
		stateDir:   stateTestDir(t),
		stdin:      stdinWriter,
		stdout:     stdoutReader,
		stderr:     stderrReader,
		owner:      ownerWriter,
		done:       done,
	}
	var observed time.Duration
	process.convergeScope = func(_ context.Context, _ int, grace time.Duration) error {
		observed = grace
		return nil
	}
	supervisor.processes[process.pid] = process
	if err := supervisor.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
	if observed != defaultGracePeriod {
		t.Fatalf("Close grace = %s, want %s", observed, defaultGracePeriod)
	}
}

// Exercises the real convergence timer rather than the fake-clock boundary.
func TestPOSIXConvergence_RealBudgetExpires(t *testing.T) {
	api := nativePOSIXConvergenceAPI()
	api.members = func(int) ([]sessionMember, error) {
		return []sessionMember{{PID: 42, Parent: 1, Session: 42, Identity: "still-live", State: "S", Threads: 1}}, nil
	}
	api.kill = func(int, syscall.Signal) error { return nil }
	started := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), scopeConvergeBudget+time.Second)
	defer cancel()
	err := convergeSessionFencedWithAPI(ctx, 42, 0, 0, nil, api)
	elapsed := time.Since(started)
	if err == nil || !strings.Contains(err.Error(), "did not converge within its deadline") {
		t.Fatalf("convergence result = %v, want budget expiration", err)
	}
	if elapsed < scopeConvergeBudget || elapsed > scopeConvergeBudget+time.Second {
		t.Fatalf("real convergence elapsed = %s, want %s through %s", elapsed, scopeConvergeBudget, scopeConvergeBudget+time.Second)
	}
}

// Verifies a 5s grace period (> 4s default convergence budget) still reaches SIGKILL and preserves
// the full 1s force-kill convergence budget afterward.
func TestPOSIXConvergence_FiveSecondGraceEscalatesToSIGKILLWithForceBudget(t *testing.T) {
	const fiveSecondGrace = 5 * time.Second
	start := time.Unix(500, 0)
	current := start
	active := []sessionMember{{PID: 42, Parent: 1, Session: 42, Identity: "sigterm-ignoring", State: "S", Threads: 1}}
	var firstKillAt time.Duration
	killed := false
	reapedAfterKill := false
	api := posixConvergenceAPI{
		members: func(int) ([]sessionMember, error) {
			if reapedAfterKill {
				return nil, nil
			}
			return active, nil
		},
		kill: func(_ int, sig syscall.Signal) error {
			elapsed := current.Sub(start)
			if elapsed < fiveSecondGrace && sig != syscall.SIGTERM {
				t.Fatalf("signal at %s = %v, want SIGTERM before %s grace", elapsed, sig, fiveSecondGrace)
			}
			if elapsed >= fiveSecondGrace && sig == syscall.SIGKILL && !killed {
				killed = true
				firstKillAt = elapsed
			}
			return nil
		},
		now: func() time.Time { return current },
		wait: func(_ context.Context, interval time.Duration) error {
			if killed {
				// Simulate the process remaining alive for half of posixForceKillBudget after SIGKILL.
				current = current.Add(posixForceKillBudget / 2)
				reapedAfterKill = true
				return nil
			}
			// Jump forward in 1s increments so 4s passes while still inside 5s grace.
			step := time.Second
			if interval > step {
				step = interval
			}
			current = current.Add(step)
			return nil
		},
	}
	if err := convergeSessionFencedWithAPI(context.Background(), 42, fiveSecondGrace, 0, nil, api); err != nil {
		t.Fatalf("5s grace convergence failed: %v", err)
	}
	if !killed {
		t.Fatal("SIGKILL was never sent after 5s grace expired")
	}
	if firstKillAt < fiveSecondGrace {
		t.Fatalf("first SIGKILL sent at %s, before %s grace", firstKillAt, fiveSecondGrace)
	}
	if total := current.Sub(start); total != fiveSecondGrace+posixForceKillBudget/2 {
		t.Fatalf("converged at %s, want %s", total, fiveSecondGrace+posixForceKillBudget/2)
	}
}

// Verifies a real SIGTERM-ignoring process is not permanently wedged when an earlier Terminate is
// interrupted by cancellation or a short context timeout, and subsequently converges via SIGKILL.
func TestPOSIXSupervisor_TerminateConvergesSIGTERMIgnoringChildAfterShortTimeout(t *testing.T) {
	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(context.Background())

	pidFile := filepath.Join(t.TempDir(), "ignoring.pid")
	script := "trap '' TERM; echo $$ > " + strconv.Quote(pidFile) + "; while :; do sleep 1; done"
	process, err := supervisor.Start(context.Background(), ProcessSpec{
		Executable: "/bin/sh",
		Args:       []string{"-c", script},
	})
	if err != nil {
		t.Fatal(err)
	}
	childPID := waitPIDFile(t, pidFile)
	defer func() { _ = syscall.Kill(childPID, syscall.SIGKILL) }()

	// Mirror code-server's background Wait watcher racing an interrupted Terminate.
	waitDone := make(chan error, 1)
	go func() {
		_, waitErr := process.Wait(context.Background())
		waitDone <- waitErr
	}()

	cancelledCtx, cancelNow := context.WithCancel(context.Background())
	cancelNow()
	if err := process.Terminate(cancelledCtx, 5*time.Second); !errors.Is(err, ErrScopeNotConverged) || !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled Terminate error = %v, want ErrScopeNotConverged + Canceled", err)
	}

	shortCtx, cancelShort := context.WithTimeout(context.Background(), 35*time.Millisecond)
	defer cancelShort()
	if err := process.Terminate(shortCtx, 5*time.Second); !errors.Is(err, ErrScopeNotConverged) || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("short-timeout Terminate error = %v, want ErrScopeNotConverged + DeadlineExceeded", err)
	}
	// Allow the concurrent Wait goroutine to observe the helper exit if it already died on SIGTERM.
	select {
	case <-waitDone:
	case <-time.After(20 * time.Millisecond):
	}
	if err := syscall.Kill(childPID, 0); err != nil {
		t.Fatalf("SIGTERM-ignoring child exited before grace elapsed: %v", err)
	}

	fullCtx, cancelFull := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancelFull()
	started := time.Now()
	const retryGrace = 120 * time.Millisecond
	if err := process.Terminate(fullCtx, retryGrace); err != nil {
		t.Fatalf("full retry Terminate failed: %v", err)
	}
	if elapsed := time.Since(started); elapsed < retryGrace {
		t.Fatalf("Terminate finished in %s, shorter than %s grace", elapsed, retryGrace)
	}
	if err := syscall.Kill(childPID, 0); !errors.Is(err, syscall.ESRCH) {
		t.Fatalf("SIGTERM-ignoring child %d still alive after Terminate: %v", childPID, err)
	}
}
