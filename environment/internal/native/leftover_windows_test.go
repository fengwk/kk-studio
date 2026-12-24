//go:build windows

package native

import (
	"context"
	"testing"

	"golang.org/x/sys/windows"
)

// The named Job of a scope is the evidence that its helper is still alive.
func TestCleanupProcessStateKeepsScopeWithLiveJob(t *testing.T) {
	isolateTemp(t)
	dataDir := t.TempDir()
	prefix := EnvironmentTempPrefix(stateDirPrefix, leftoverEnvironment, dataDir)
	directory, err := createStateDir(prefix)
	if err != nil {
		t.Fatal(err)
	}
	job, err := createWindowsJob(jobNameFor(directory))
	if err != nil {
		t.Fatal(err)
	}
	cleanupErr := cleanupProcessState(context.Background(), prefix, 0, processScopeInUse)
	closeErr := windows.CloseHandle(job)
	if cleanupErr != nil || closeErr != nil {
		t.Fatal(cleanupErr, closeErr)
	}
	requirePresent(t, directory, true)
	if err := CleanupProcessState(context.Background(), leftoverEnvironment, dataDir); err != nil {
		t.Fatal(err)
	}
	requirePresent(t, directory, false)
}
