//go:build linux || darwin

package native

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// State of a live scope is kept. Once the Daemon side of the owner pipe is gone, cleanup waits for
// the real helper to converge and removes the state.
func TestCleanupProcessStateWaitsForLiveScope(t *testing.T) {
	temp, dataDir := isolateTemp(t), t.TempDir()
	supervisor, err := NewEnvironmentSupervisor(leftoverEnvironment, dataDir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := supervisor.Close(context.Background()); err != nil {
			t.Error(err)
		}
	})
	process, err := supervisor.Start(context.Background(), ProcessSpec{Executable: "/bin/sleep", Args: []string{"60"}})
	if err != nil {
		t.Fatal(err)
	}
	managed := process.(*posixProcess)
	prefix := EnvironmentTempPrefix(stateDirPrefix, leftoverEnvironment, dataDir)
	if filepath.Dir(managed.stateDir) != temp || !strings.HasPrefix(filepath.Base(managed.stateDir), prefix) {
		t.Fatalf("state directory %s does not carry the environment prefix %s", managed.stateDir, prefix)
	}
	if err := cleanupProcessState(context.Background(), prefix, 0, processScopeInUse); err != nil {
		t.Fatal(err)
	}
	requirePresent(t, managed.stateDir, true)

	// The kernel closes this pipe when the Daemon is killed.
	if err := managed.owner.Close(); err != nil {
		t.Fatal(err)
	}
	if err := CleanupProcessState(context.Background(), leftoverEnvironment, dataDir); err != nil {
		t.Fatal(err)
	}
	requirePresent(t, managed.stateDir, false)
}

// Unreadable scope evidence does not prove that the state is idle.
func TestCleanupProcessStateKeepsInvalidScope(t *testing.T) {
	isolateTemp(t)
	dataDir := t.TempDir()
	directory, err := createStateDir(EnvironmentTempPrefix(stateDirPrefix, leftoverEnvironment, dataDir))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(directory, scopeFile), []byte("invalid"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := CleanupProcessState(context.Background(), leftoverEnvironment, dataDir); err == nil {
		t.Fatal("invalid scope evidence was not reported")
	}
	requirePresent(t, directory, true)
}
