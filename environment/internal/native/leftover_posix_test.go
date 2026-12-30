//go:build linux || darwin

package native

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/synctest"
	"time"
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

func TestCleanupProcessStateCancelBusyScan(t *testing.T) {
	isolateTemp(t)
	prefix := EnvironmentTempPrefix(stateDirPrefix, leftoverEnvironment, t.TempDir())
	busy, err := createStateDir(prefix)
	if err != nil {
		t.Fatal(err)
	}
	broken, err := createStateDir(prefix)
	if err != nil {
		t.Fatal(err)
	}
	failure := errors.New("inspection failed")
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		started := time.Now()
		err := cleanupProcessState(ctx, prefix, time.Minute, func(path string) (bool, error) {
			if path == busy {
				time.AfterFunc(leftoverScopePoll/2, cancel)
				return true, nil
			}
			return false, failure
		})
		if ctx.Err() == nil || !errors.Is(err, failure) || time.Since(started) != leftoverScopePoll/2 {
			t.Fatalf("cancelled cleanup took %s, context %v, scan error %v", time.Since(started), ctx.Err(), err)
		}
	})
	requirePresent(t, busy, true)
	requirePresent(t, broken, true)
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
