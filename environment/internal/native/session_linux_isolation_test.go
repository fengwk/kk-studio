//go:build linux

package native

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

const linuxSessionLeaderFixtureEnv = "KK_STUDIO_NATIVE_SESSION_LEADER_FIXTURE"

// Verifies terminating scope A never kills scope B's helper while B is still starting
// and has not yet registered in s.processes.
func TestLinuxSupervisor_TerminateDoesNotKillConcurrentStartingHelper(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(ctx)
	posix := supervisor.(*PosixSupervisor)

	spec := ProcessSpec{Executable: "/bin/sleep", Args: []string{"30"}}
	procA, err := supervisor.Start(ctx, spec)
	if err != nil {
		t.Fatal(err)
	}

	helperStarted := make(chan int, 1)
	releaseB := make(chan struct{})
	defer func() {
		select {
		case <-releaseB:
		default:
			close(releaseB)
		}
	}()
	posix.startHelper = func(cmd *exec.Cmd) error {
		if err := cmd.Start(); err != nil {
			return err
		}
		helperStarted <- cmd.Process.Pid
		select {
		case <-releaseB:
		case <-ctx.Done():
		}
		return nil
	}

	type startOutcome struct {
		proc ManagedProcess
		err  error
	}
	bDone := make(chan startOutcome, 1)
	go func() {
		proc, err := supervisor.Start(ctx, spec)
		bDone <- startOutcome{proc: proc, err: err}
	}()

	var bHelperPID int
	select {
	case bHelperPID = <-helperStarted:
	case out := <-bDone:
		t.Fatalf("Start(B) returned before helper gate: proc=%v err=%v", out.proc, out.err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}

	if err := unix.Kill(bHelperPID, 0); err != nil {
		t.Fatalf("B helper %d not alive before Terminate(A): %v", bHelperPID, err)
	}

	if err := procA.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(A) error = %v", err)
	}

	if err := unix.Kill(bHelperPID, 0); err != nil {
		t.Fatalf("Terminate(A) killed concurrent starting helper B (pid %d): %v", bHelperPID, err)
	}

	close(releaseB)
	out := <-bDone
	if out.err != nil {
		t.Fatalf("Start(B) failed after Terminate(A): %v", out.err)
	}
	if err := out.proc.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(B) error = %v", err)
	}
}

// TestLinuxSupervisorSessionLeaderFixture runs inside its own session (ownerPID == ownerSession)
// to mirror PID 1 / setsid daemon conditions without requiring root or containers.
func TestLinuxSupervisorSessionLeaderFixture(t *testing.T) {
	if os.Getenv(linuxSessionLeaderFixtureEnv) != "1" {
		return
	}
	sid, err := unix.Getsid(os.Getpid())
	if err != nil {
		t.Fatalf("getsid(self): %v", err)
	}
	if sid != os.Getpid() {
		t.Fatalf("fixture pid=%d sid=%d; expected session leader", os.Getpid(), sid)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(ctx)

	procA, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sleep", Args: []string{"30"}})
	if err != nil {
		t.Fatal(err)
	}

	unrelated := exec.Command("/bin/sleep", "30")
	if err := unrelated.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = unrelated.Process.Kill()
		_ = unrelated.Wait()
	}()

	unrelatedSID, err := unix.Getsid(unrelated.Process.Pid)
	if err != nil || unrelatedSID != sid {
		t.Fatalf("unrelated child sid=%d err=%v, want shared session %d", unrelatedSID, err, sid)
	}

	if err := procA.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(A) in session-leader daemon failed: %v", err)
	}
	if err := unix.Kill(unrelated.Process.Pid, 0); err != nil {
		t.Fatalf("Terminate(A) killed unrelated same-session child %d: %v", unrelated.Process.Pid, err)
	}
}

// Verifies Terminate(A) never kills or misclassifies an unrelated child spawned after Start(A),
// both when the daemon is a session leader and when it shares a parent session.
func TestLinuxSupervisor_TerminateDoesNotTouchUnrelatedSubprocessStartedAfterA(t *testing.T) {
	t.Run("non_session_leader_shared_session", func(t *testing.T) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()

		supervisor, err := NewSupervisor()
		if err != nil {
			t.Fatal(err)
		}
		defer supervisor.Close(ctx)

		procA, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sleep", Args: []string{"30"}})
		if err != nil {
			t.Fatal(err)
		}

		// Spawned AFTER Start(A), so it is not in any pre-start baseline snapshot.
		unrelated := exec.Command("/bin/sleep", "30")
		if err := unrelated.Start(); err != nil {
			t.Fatal(err)
		}
		defer func() {
			_ = unrelated.Process.Kill()
			_ = unrelated.Wait()
		}()

		if err := procA.Terminate(ctx, 10*time.Millisecond); err != nil {
			t.Fatalf("Terminate(A) failed with unrelated child present: %v", err)
		}
		if err := unix.Kill(unrelated.Process.Pid, 0); err != nil {
			t.Fatalf("Terminate(A) killed unrelated child %d: %v", unrelated.Process.Pid, err)
		}
	})

	t.Run("session_leader_shared_session", func(t *testing.T) {
		cmd := exec.Command(os.Args[0], "-test.v", "-test.run=^TestLinuxSupervisorSessionLeaderFixture$")
		cmd.Env = append(os.Environ(), linuxSessionLeaderFixtureEnv+"=1")
		cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
		output, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("session-leader fixture failed: %v\n%s", err, output)
		}
	})
}

// Verifies that when two concurrent managed scopes both produce detached (setsid) orphans
// adopted directly by the daemon after helper death, terminating A reclaims only A's orphan
// while leaving B and B's orphan completely intact.
func TestLinuxSupervisor_TerminateReclaimsOnlyOwnAdoptedOrphans(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(ctx)

	startDetached := func(name string) (*posixProcess, int) {
		pidFile := filepath.Join(t.TempDir(), name+".pid")
		// Subshell exits immediately so the setsid child is reparented to the scope helper first,
		// then to the daemon once the helper is SIGKILLed.
		script := fmt.Sprintf("(setsid /bin/sleep 30 & echo $! > %s); /bin/sleep 30", strconv.Quote(pidFile))
		proc, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sh", Args: []string{"-c", script}})
		if err != nil {
			t.Fatalf("Start(%s): %v", name, err)
		}
		managed := proc.(*posixProcess)
		orphanPID := waitPIDFile(t, pidFile)
		t.Cleanup(func() { _ = unix.Kill(orphanPID, unix.SIGKILL) })
		return managed, orphanPID
	}

	procA, orphanA := startDetached("orphanA")
	procB, orphanB := startDetached("orphanB")

	// Kill both helpers so both detached orphans are adopted directly by the daemon (os.Getpid()).
	if err := unix.Kill(procA.pid, unix.SIGKILL); err != nil {
		t.Fatalf("SIGKILL helper A: %v", err)
	}
	if err := unix.Kill(procB.pid, unix.SIGKILL); err != nil {
		t.Fatalf("SIGKILL helper B: %v", err)
	}

	waitAdoptedBySelf := func(pid int, label string) {
		t.Helper()
		deadline := time.Now().Add(5 * time.Second)
		for time.Now().Before(deadline) {
			members, err := linuxProcessMembers()
			if err != nil {
				t.Fatal(err)
			}
			for _, m := range members {
				if m.PID == pid && m.Parent == os.Getpid() && m.isLive() {
					return
				}
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatalf("%s (pid %d) was not adopted by daemon pid %d", label, pid, os.Getpid())
	}

	waitAdoptedBySelf(orphanA, "orphanA")
	waitAdoptedBySelf(orphanB, "orphanB")

	if err := procA.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(A) error = %v", err)
	}
	waitPIDGone(t, orphanA, 2*time.Second)

	if err := unix.Kill(orphanB, 0); err != nil {
		t.Fatalf("Terminate(A) killed scope B's adopted orphan %d: %v", orphanB, err)
	}

	if err := procB.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(B) error = %v", err)
	}
	waitPIDGone(t, orphanB, 2*time.Second)
}

// Verifies an env-scrubbed setsid descendant reparented to a live helper is still reclaimed on Terminate(A)
// without affecting a concurrent scope B.
func TestLinuxSupervisor_TerminateReclaimsEnvScrubbedDetachedDescendantUnderLiveHelper(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(ctx)

	pidFile := filepath.Join(t.TempDir(), "env-scrubbed.pid")
	script := fmt.Sprintf("(env -i setsid /bin/sleep 30 & echo $! > %s); /bin/sleep 30", strconv.Quote(pidFile))
	procA, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sh", Args: []string{"-c", script}})
	if err != nil {
		t.Fatal(err)
	}
	procB, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sleep", Args: []string{"30"}})
	if err != nil {
		t.Fatal(err)
	}
	scrubbedPID := waitPIDFile(t, pidFile)
	t.Cleanup(func() { _ = unix.Kill(scrubbedPID, unix.SIGKILL) })

	// Wait until the subshell exits and the env-scrubbed setsid child is adopted by helper A.
	helperAPID := procA.PID()
	deadline := time.Now().Add(5 * time.Second)
	adoptedByHelper := false
	for time.Now().Before(deadline) {
		members, err := linuxProcessMembers()
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range members {
			if m.PID == scrubbedPID && m.Parent == helperAPID && m.isLive() {
				adoptedByHelper = true
				break
			}
		}
		if adoptedByHelper {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if !adoptedByHelper {
		t.Fatalf("env-scrubbed child %d was not adopted by helper %d", scrubbedPID, helperAPID)
	}

	if err := procA.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(A) error = %v", err)
	}
	waitPIDGone(t, scrubbedPID, 2*time.Second)

	waitCtx, waitCancel := context.WithTimeout(ctx, 30*time.Millisecond)
	defer waitCancel()
	if _, err := procB.Wait(waitCtx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("concurrent scope B exited during Terminate(A): %v", err)
	}
	if err := procB.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(B) error = %v", err)
	}
}

func TestLinuxOwnedScopeFinalWait(t *testing.T) {
	testFinalScopeWait(t, true, func(api posixConvergenceAPI) error {
		scope := newLinuxOwnedScope(200, 200, "helper", "token-a")
		return scope.converge(context.Background(), 0, 0, linuxOwnedScopeAPI{
			ownerPID:    func() int { return 1 },
			ownerSID:    func(int) (int, error) { return 1, nil },
			snapshot:    func() ([]sessionMember, error) { return api.members(42) },
			readEnviron: func(int) ([]byte, error) { return []byte(ProcessScopeEnvVar + "=token-a\x00"), nil },
			wait4:       func(int, *unix.WaitStatus, int, *unix.Rusage) (int, error) { return 0, nil },
			kill:        api.kill, now: api.now, wait: api.wait,
		})
	})
}

// Stress-tests concurrent Start, Terminate, Suspend and Resume followed by Close alongside unrelated children.
func TestLinuxSupervisor_ConcurrentLifecycleStress(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}

	unrelated := exec.Command("/bin/sleep", "30")
	if err := unrelated.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = unrelated.Process.Kill()
		_ = unrelated.Wait()
	}()

	var wg sync.WaitGroup
	errs := make(chan error, 64)
	for worker := range 4 {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for iter := range 5 {
				script := "setsid /bin/sleep 30 & /bin/sleep 30"
				if (id+iter)%2 == 0 {
					script = "printf ok"
				}
				proc, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sh", Args: []string{"-c", script}})
				if err != nil {
					if errors.Is(err, ErrSuspended) || strings.Contains(err.Error(), "closed") {
						time.Sleep(5 * time.Millisecond)
						continue
					}
					errs <- fmt.Errorf("worker %d iter %d start: %w", id, iter, err)
					return
				}
				if (id+iter)%2 == 0 {
					if _, err := proc.Wait(ctx); err != nil && !errors.Is(err, ErrScopeNotConverged) {
						errs <- fmt.Errorf("worker %d iter %d wait: %w", id, iter, err)
						return
					}
				} else {
					if err := proc.Terminate(ctx, 10*time.Millisecond); err != nil {
						errs <- fmt.Errorf("worker %d iter %d terminate: %w", id, iter, err)
						return
					}
				}
			}
		}(worker)
	}

	wg.Add(1)
	go func() {
		defer wg.Done()
		for range 2 {
			time.Sleep(25 * time.Millisecond)
			if err := supervisor.Suspend(ctx); err != nil {
				errs <- fmt.Errorf("suspend: %w", err)
				return
			}
			supervisor.Resume()
		}
	}()

	wg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}

	if err := supervisor.Close(ctx); err != nil {
		t.Fatalf("Close() error = %v", err)
	}
	if err := unix.Kill(unrelated.Process.Pid, 0); err != nil {
		t.Fatalf("unrelated child %d died during supervisor stress: %v", unrelated.Process.Pid, err)
	}
}

// Verifies a SIGSTOPped helper cannot wedge Terminate: descendants converge first,
// then the stuck helper is force-converged cleanly.
func TestLinuxSupervisor_TerminateRecoversFromStoppedHelper(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(ctx)

	pidFile := filepath.Join(t.TempDir(), "child.pid")
	script := fmt.Sprintf("echo $$ > %s; exec /bin/sleep 30", strconv.Quote(pidFile))
	proc, err := supervisor.Start(ctx, ProcessSpec{Executable: "/bin/sh", Args: []string{"-c", script}})
	if err != nil {
		t.Fatal(err)
	}
	childPID := waitPIDFile(t, pidFile)
	helperPID := proc.PID()
	t.Cleanup(func() {
		_ = unix.Kill(helperPID, unix.SIGKILL)
		_ = unix.Kill(childPID, unix.SIGKILL)
	})

	if err := unix.Kill(helperPID, unix.SIGSTOP); err != nil {
		t.Fatalf("SIGSTOP helper %d: %v", helperPID, err)
	}
	if err := proc.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate with SIGSTOPped helper failed: %v", err)
	}
	waitPIDGone(t, childPID, 2*time.Second)
	waitPIDGone(t, helperPID, 2*time.Second)
}

// Unit-tests linuxOwnedScope fencing: PID reuse protection, NUL-delimited token matching,
// EACCES/ENOENT tolerance on unrelated children, fail-closed on unexpected I/O errors,
// and non-expansion of the daemon's own session.
func TestLinuxOwnedScope_FencingAndErrorHandling(t *testing.T) {
	t.Run("exact_nul_delimited_token_and_error_handling", func(t *testing.T) {
		token := "secret-token-a"
		ioErr := errors.New("injected proc io error")
		for _, tc := range []struct {
			name    string
			data    []byte
			readErr error
			want    bool
			wantErr error
		}{
			{name: "exact match", data: []byte("A=1\x00" + ProcessScopeEnvVar + "=" + token + "\x00B=2\x00"), want: true},
			{name: "substring mismatch", data: []byte("OTHER=" + ProcessScopeEnvVar + "=" + token + "\x00"), want: false},
			{name: "different token", data: []byte(ProcessScopeEnvVar + "=secret-token-b\x00"), want: false},
			{name: "permission denied ignored", readErr: os.ErrPermission, want: false},
			{name: "vanished process ignored", readErr: unix.ESRCH, want: false},
			{name: "unexpected io error fails closed", readErr: ioErr, wantErr: ioErr},
		} {
			t.Run(tc.name, func(t *testing.T) {
				got, err := hasScopeToken(42, token, func(int) ([]byte, error) {
					return tc.data, tc.readErr
				})
				if !errors.Is(err, tc.wantErr) || got != tc.want {
					t.Fatalf("hasScopeToken() = %t, %v; want %t, %v", got, err, tc.want, tc.wantErr)
				}
			})
		}
	})

	t.Run("pid_reuse_never_signaled_and_owner_session_never_expanded", func(t *testing.T) {
		ownerPID, ownerSID := 100, 100
		scope := newLinuxOwnedScope(200, 200, "helper-200", "token-a")
		all1 := []sessionMember{
			{PID: ownerPID, Parent: 1, Session: ownerSID, Identity: "owner", State: "S", Threads: 1},
			// Unrelated child in daemon session.
			{PID: 101, Parent: ownerPID, Session: ownerSID, Identity: "unrel", State: "S", Threads: 1},
			// Unrelated non-dumpable child (EACCES on environ).
			{PID: 102, Parent: ownerPID, Session: 102, Identity: "nodump", State: "S", Threads: 1},
			// Adopted orphan belonging to scope A (matches token-a).
			{PID: 301, Parent: ownerPID, Session: 301, Identity: "orphan-a-v1", State: "S", Threads: 1},
		}
		// Between discovery and pre-signal verification, PID 301 was reused by an unrelated process!
		all2 := []sessionMember{
			{PID: ownerPID, Parent: 1, Session: ownerSID, Identity: "owner", State: "S", Threads: 1},
			{PID: 101, Parent: ownerPID, Session: ownerSID, Identity: "unrel", State: "S", Threads: 1},
			{PID: 102, Parent: ownerPID, Session: 102, Identity: "nodump", State: "S", Threads: 1},
			{PID: 301, Parent: ownerPID, Session: 301, Identity: "reused-v2", State: "S", Threads: 1},
		}
		snapshots := [][]sessionMember{all1, all2, all2}
		snapIdx := 0
		var signaled []int
		environReads := map[int]int{}
		api := linuxOwnedScopeAPI{
			ownerPID: func() int { return ownerPID },
			ownerSID: func(int) (int, error) { return ownerSID, nil },
			snapshot: func() ([]sessionMember, error) {
				s := snapshots[snapIdx]
				if snapIdx+1 < len(snapshots) {
					snapIdx++
				}
				return s, nil
			},
			readEnviron: func(pid int) ([]byte, error) {
				environReads[pid]++
				switch pid {
				case 101:
					return []byte("PATH=/bin\x00"), nil
				case 102:
					return nil, os.ErrPermission
				case 301:
					if snapIdx <= 1 {
						return []byte(ProcessScopeEnvVar + "=token-a\x00"), nil
					}
					return []byte("PATH=/bin\x00"), nil
				default:
					return nil, os.ErrNotExist
				}
			},
			kill: func(pid int, _ syscall.Signal) error {
				signaled = append(signaled, pid)
				return nil
			},
			wait4: func(int, *unix.WaitStatus, int, *unix.Rusage) (int, error) { return 0, unix.ECHILD },
			now:   func() time.Time { return time.Unix(100, 0) },
			wait:  func(context.Context, time.Duration) error { return nil },
		}
		if err := scope.converge(context.Background(), 0, 0, api); err != nil {
			t.Fatalf("converge() error = %v", err)
		}
		if len(signaled) != 0 {
			t.Fatalf("reused/unrelated PIDs were signaled: %v", signaled)
		}
		// PID 101 and 102 must only be inspected once (cached in nonMatching for unchanged identity).
		if environReads[101] != 1 || environReads[102] != 1 {
			t.Fatalf("unexpected repeated environ reads for unchanged unrelated children: %v", environReads)
		}
	})
}
