//go:build darwin

package native

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"syscall"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

const macManagedChildPIDFile = "KK_STUDIO_NATIVE_MAC_MANAGED_CHILD_PID_FILE"

// TestMacTrackedDescendantFixture is re-executed as the supervised command.
func TestMacTrackedDescendantFixture(t *testing.T) {
	pidFile := os.Getenv(macManagedChildPIDFile)
	if pidFile == "" {
		return
	}
	child := exec.Command("/bin/sleep", "30")
	child.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := child.Start(); err != nil {
		t.Fatalf("start managed child: %v", err)
	}
	if err := os.WriteFile(pidFile, []byte(strconv.Itoa(child.Process.Pid)), 0600); err != nil {
		_ = child.Process.Kill()
		_ = child.Wait()
		t.Fatal(err)
	}
	_ = child.Wait()
}

// A visible descendant belongs to the managed command even in another session.
// Only a process outside that tree must survive termination.
func TestMacSupervisor_StopsTrackedDescendantAndPreservesUnrelatedProcess(t *testing.T) {
	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(context.Background())
	unrelated := exec.Command("/bin/sleep", "30")
	if err := unrelated.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = unrelated.Process.Kill()
		_ = unrelated.Wait()
	}()
	pidFile := filepath.Join(t.TempDir(), "child.pid")
	process, err := supervisor.Start(context.Background(), ProcessSpec{
		Executable:               os.Args[0],
		Args:                     []string{"-test.run=^TestMacTrackedDescendantFixture$"},
		Env:                      []string{macManagedChildPIDFile + "=" + pidFile},
		TrackDetachedDescendants: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	childPID := waitPIDFile(t, pidFile)
	if err := unix.Kill(childPID, 0); err != nil {
		t.Fatalf("managed child unavailable before termination: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := process.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("terminate managed session: %v", err)
	}
	awaitProcessGone(t, childPID, time.Second)
	// A zero-signal probe alone also succeeds for an unreaped zombie.
	members, err := darwinProcessMembers()
	if err != nil {
		t.Fatal(err)
	}
	for _, member := range members {
		if member.PID == unrelated.Process.Pid && member.isLive() {
			return
		}
	}
	t.Fatal("unrelated process was terminated")
}
