//go:build linux || darwin

package native

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

// The real re-exec path makes helperMain's launch, permit, exit, and cleanup branches observable.
func TestPOSIXHelper_ReexecPermitAndExitLifecycle(t *testing.T) {
	dir := stateTestDir(t)
	launch, err := json.Marshal(launchSpec{Cwd: t.TempDir(), Args: []string{"/bin/sh", "-c", "exit 21"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := publish(dir, launchFile, launch); err != nil {
		t.Fatal(err)
	}

	ownerReader, ownerWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer ownerWriter.Close()
	cmd := exec.Command(os.Args[0], "__native-helper", dir)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	cmd.ExtraFiles = []*os.File{ownerReader}
	if err := cmd.Start(); err != nil {
		_ = ownerReader.Close()
		t.Fatal(err)
	}
	_ = ownerReader.Close()
	defer func() {
		if cmd.Process != nil {
			_ = cmd.Process.Kill()
			_, _ = cmd.Process.Wait()
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for {
		if value, err := readState(dir, scopeFile); err == nil {
			if strings.TrimSpace(string(value)) != fmt.Sprint(cmd.Process.Pid) {
				t.Fatalf("helper scope = %q, want its PID %d", value, cmd.Process.Pid)
			}
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("helper did not publish its scope: %v", ctx.Err())
		case <-time.After(scopePollInterval):
		}
	}
	if err := publishText(dir, permitFile, "true"); err != nil {
		t.Fatal(err)
	}
	if err := cmd.Wait(); err != nil {
		t.Fatalf("helper exit = %v, want success", err)
	}

	exit, err := readExit(dir)
	if err != nil || exit == nil || exit.ExitCode == nil || *exit.ExitCode != 21 {
		t.Fatalf("published command exit = %+v, %v; want code 21", exit, err)
	}
	cleanup, err := readCleanup(dir)
	if err != nil || cleanup == nil || !*cleanup {
		t.Fatalf("published cleanup = %v, %v; want true", cleanup, err)
	}
	if _, err := os.Stat(filepath.Join(dir, errorFile)); !os.IsNotExist(err) {
		t.Fatalf("unexpected helper failure record: %v", err)
	}
}

func TestPOSIXHelper_RejectsInvalidPermitRecords(t *testing.T) {
	for _, test := range []struct {
		name      string
		permitDir bool
		permit    string
		wantPhase string
		wantClean bool
	}{
		{name: "false permit", permit: "false", wantPhase: "helper-permit-failure", wantClean: true},
		{name: "unreadable permit", permitDir: true, wantPhase: "helper-posix-failure"},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := stateTestDir(t)
			launch, err := json.Marshal(launchSpec{Cwd: t.TempDir(), Args: []string{"/bin/true"}})
			if err != nil {
				t.Fatal(err)
			}
			if err := publish(dir, launchFile, launch); err != nil {
				t.Fatal(err)
			}
			permitPath := filepath.Join(dir, permitFile)
			if test.permitDir {
				if err := os.Mkdir(permitPath, 0700); err != nil {
					t.Fatal(err)
				}
			} else if err := publishText(dir, permitFile, test.permit); err != nil {
				t.Fatal(err)
			}
			cmd, ownerWriter := startPOSIXHelperForTest(t, dir, nil)
			defer func() {
				_ = ownerWriter.Close()
				if cmd.Process != nil {
					_ = cmd.Process.Kill()
					_, _ = cmd.Process.Wait()
				}
			}()
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			waitForPOSIXHelperScope(t, ctx, dir, cmd.Process.Pid)
			if err := cmd.Wait(); err == nil {
				t.Fatal("helper accepted invalid permit record")
			}
			phase, err := readState(dir, errorFile)
			if err != nil || string(phase) != test.wantPhase {
				t.Fatalf("helper phase = %q, %v; want %q", phase, err, test.wantPhase)
			}
			cleanup, err := readCleanup(dir)
			if test.wantClean {
				if err != nil || cleanup == nil || !*cleanup {
					t.Fatalf("cleanup evidence = %v, %v; want true", cleanup, err)
				}
			} else if !os.IsNotExist(err) {
				t.Fatalf("cleanup evidence = %v, %v; want absent", cleanup, err)
			}
		})
	}
}

func startPOSIXHelperForTest(t *testing.T, dir string, stdin *os.File) (*exec.Cmd, *os.File) {
	t.Helper()
	ownerReader, ownerWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(os.Args[0], "__native-helper", dir)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	cmd.ExtraFiles = []*os.File{ownerReader}
	cmd.Stdin = stdin
	if err := cmd.Start(); err != nil {
		_ = ownerReader.Close()
		_ = ownerWriter.Close()
		t.Fatal(err)
	}
	_ = ownerReader.Close()
	return cmd, ownerWriter
}

func waitForPOSIXHelperScope(t *testing.T, ctx context.Context, dir string, pid int) {
	t.Helper()
	for {
		if value, err := readState(dir, scopeFile); err == nil {
			if strings.TrimSpace(string(value)) != fmt.Sprint(pid) {
				t.Fatalf("helper scope = %q, want its PID %d", value, pid)
			}
			return
		}
		select {
		case <-ctx.Done():
			t.Fatalf("helper did not publish its scope: %v", ctx.Err())
		case <-time.After(scopePollInterval):
		}
	}
}

func TestPOSIXHelper_OwnerDeathBeforePermitDoesNotRunCommand(t *testing.T) {
	dir := stateTestDir(t)
	marker := filepath.Join(t.TempDir(), "command-ran")
	launch, err := json.Marshal(launchSpec{Cwd: t.TempDir(), Args: []string{"/bin/sh", "-c", "touch \"$1\"", "helper-command", marker}})
	if err != nil {
		t.Fatal(err)
	}
	if err := publish(dir, launchFile, launch); err != nil {
		t.Fatal(err)
	}

	ownerReader, ownerWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(os.Args[0], "__native-helper", dir)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	cmd.ExtraFiles = []*os.File{ownerReader}
	if err := cmd.Start(); err != nil {
		_ = ownerReader.Close()
		_ = ownerWriter.Close()
		t.Fatal(err)
	}
	_ = ownerReader.Close()
	defer func() {
		_ = ownerWriter.Close()
		if cmd.Process != nil {
			_ = cmd.Process.Kill()
			_, _ = cmd.Process.Wait()
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for {
		if _, err := readState(dir, scopeFile); err == nil {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("helper did not publish its scope: %v", ctx.Err())
		case <-time.After(scopePollInterval):
		}
	}
	if err := ownerWriter.Close(); err != nil {
		t.Fatal(err)
	}
	if err := cmd.Wait(); err != nil {
		t.Fatalf("helper after owner death = %v, want clean convergence", err)
	}
	if _, err := os.Stat(marker); !os.IsNotExist(err) {
		t.Fatalf("command ran before permit; marker stat error = %v", err)
	}
	cleanup, err := readCleanup(dir)
	if err != nil || cleanup == nil || !*cleanup {
		t.Fatalf("published cleanup = %v, %v; want true", cleanup, err)
	}
	if _, err := os.Stat(filepath.Join(dir, exitFile)); !os.IsNotExist(err) {
		t.Fatalf("command exit record exists without permit: %v", err)
	}
}

func TestPOSIXDetachedCommandFixture(t *testing.T) {
	args := flag.Args()
	if len(args) != 2 || args[0] != "detached-command" {
		return
	}
	if _, err := unix.Setsid(); err != nil {
		t.Fatal(err)
	}
	signal.Ignore(syscall.SIGTERM)
	if err := publishText(args[1], "ready", strconv.Itoa(os.Getpid())); err != nil {
		t.Fatal(err)
	}
	// EOF releases this fixture on test failure even if owner cleanup is broken.
	if _, err := io.Copy(io.Discard, os.Stdin); err != nil {
		t.Fatal(err)
	}
}

func TestPOSIXHelper_OwnerCloseStopsDetachedCommand(t *testing.T) {
	dir := stateTestDir(t)
	launch, err := json.Marshal(launchSpec{Cwd: dir, Args: []string{
		os.Args[0], "-test.run=^TestPOSIXDetachedCommandFixture$", "-test.timeout=12s", "--", "detached-command", dir,
	}})
	if err != nil {
		t.Fatal(err)
	}
	if err := publish(dir, launchFile, launch); err != nil {
		t.Fatal(err)
	}
	reader, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	defer writer.Close()
	cmd, owner := startPOSIXHelperForTest(t, dir, reader)
	_ = reader.Close()
	done := make(chan struct{})
	var waitErr error
	go func() {
		waitErr = cmd.Wait()
		close(done)
	}()
	defer func() {
		_ = owner.Close()
		_ = writer.Close()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			_ = cmd.Process.Kill()
			<-done
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	waitForPOSIXHelperScope(t, ctx, dir, cmd.Process.Pid)
	if err := publishText(dir, permitFile, "true"); err != nil {
		t.Fatal(err)
	}
	var pid int
	for {
		if ready, err := readState(dir, "ready"); err == nil {
			pid, err = strconv.Atoi(string(ready))
			if err != nil || pid <= 0 {
				t.Fatalf("invalid fixture PID: %q", ready)
			}
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal("detached command did not start")
		case <-time.After(scopePollInterval):
		}
	}
	if sid, err := unix.Getsid(pid); err != nil || sid != pid {
		t.Fatalf("fixture session = %d, %v; want %d", sid, err, pid)
	}

	// An independent process must still accept input and exit normally after cleanup.
	other := exec.CommandContext(ctx, "/bin/cat")
	other.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	input, err := other.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	defer input.Close()
	if err := other.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = other.Process.Kill(); _ = other.Wait() }()

	if err := owner.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
		if waitErr != nil {
			t.Fatalf("helper exit after closing owner: %v", waitErr)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("helper did not exit after closing owner of detached command")
	}
	if _, err := io.WriteString(input, "alive\n"); err != nil {
		t.Fatal(err)
	}
	if err := input.Close(); err != nil {
		t.Fatal(err)
	}
	if err := other.Wait(); err != nil {
		t.Fatalf("unrelated process did not exit normally: %v", err)
	}
	if err := unix.Kill(pid, 0); !errors.Is(err, unix.ESRCH) {
		t.Fatalf("detached command was not reaped: %v", err)
	}
	if exit, err := readExit(dir); err != nil || exit == nil || exit.Signal == nil || *exit.Signal != syscall.SIGKILL.String() {
		t.Fatalf("command exit = %+v, %v; want SIGKILL", exit, err)
	}
	if cleanup, err := readCleanup(dir); err != nil || cleanup == nil || !*cleanup {
		t.Fatalf("cleanup = %v, %v; want true", cleanup, err)
	}
}

// Verifies the real helper fails closed when its configured 20-second permit budget expires.
func TestPOSIXHelper_PermitBudgetExpires(t *testing.T) {
	dir := stateTestDir(t)
	marker := filepath.Join(t.TempDir(), "command-started")
	launch, err := json.Marshal(launchSpec{Cwd: t.TempDir(), Args: []string{"/bin/sh", "-c", "touch \"$1\"", "helper-command", marker}})
	if err != nil {
		t.Fatal(err)
	}
	if err := publish(dir, launchFile, launch); err != nil {
		t.Fatal(err)
	}
	ownerReader, ownerWriter, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(os.Args[0], "__native-helper", dir)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	cmd.ExtraFiles = []*os.File{ownerReader}
	launched := time.Now()
	if err := cmd.Start(); err != nil {
		_ = ownerReader.Close()
		_ = ownerWriter.Close()
		t.Fatal(err)
	}
	_ = ownerReader.Close()
	defer func() {
		_ = ownerWriter.Close()
		if cmd.Process != nil {
			_ = cmd.Process.Kill()
			_, _ = cmd.Process.Wait()
		}
	}()
	deadline := time.Now().Add(5 * time.Second)
	for {
		if _, err := readState(dir, scopeFile); err == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("helper did not publish its scope")
		}
		time.Sleep(scopePollInterval)
	}
	started := time.Now()
	waited := make(chan error, 1)
	go func() { waited <- cmd.Wait() }()
	select {
	case err := <-waited:
		if err == nil {
			t.Fatal("helper accepted a missing permit")
		}
		cmd.Process = nil
	case <-time.After(scopeStartBudget + 5*time.Second):
		t.Fatal("helper did not enforce its permit deadline")
	}
	exited := time.Now()
	// The helper arms its budget right after publishing its scope. Launch precedes that moment and the
	// polled scope observation trails it, so each bounds one side of the budget.
	if waited := exited.Sub(launched); waited < scopeStartBudget {
		t.Fatalf("helper exited %s after launch, before its %s permit budget", waited, scopeStartBudget)
	}
	if waited := exited.Sub(started); waited > scopeStartBudget+5*time.Second {
		t.Fatalf("helper exited %s after publishing its scope, want at most %s", waited, scopeStartBudget+5*time.Second)
	}
	if err := ownerWriter.Close(); err != nil {
		t.Fatal(err)
	}
	if failure, err := readState(dir, errorFile); err != nil || string(failure) != "helper-permit-failure" {
		t.Fatalf("permit timeout failure = %q, %v", failure, err)
	}
	cleanup, err := readCleanup(dir)
	if err != nil || cleanup == nil || !*cleanup {
		t.Fatalf("permit timeout cleanup = %v, %v", cleanup, err)
	}
	if _, err := os.Stat(marker); !os.IsNotExist(err) {
		t.Fatalf("command ran without permit: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, exitFile)); !os.IsNotExist(err) {
		t.Fatalf("helper published a command exit without permit: %v", err)
	}
}
