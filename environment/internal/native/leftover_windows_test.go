//go:build windows

package native

import (
	"context"
	"errors"
	"testing"

	"golang.org/x/sys/windows"
)

// A process the current user may not open belongs to someone else, so it is not the update job.
func TestOwnProcessExistsClassifiesOpenFailures(t *testing.T) {
	for _, tc := range []struct {
		name       string
		open, want error
	}{
		{"another user's process", windows.ERROR_ACCESS_DENIED, nil},
		{"no such process", windows.ERROR_INVALID_PARAMETER, nil},
		{"unknown failure", windows.ERROR_NOT_ENOUGH_MEMORY, windows.ERROR_NOT_ENOUGH_MEMORY},
	} {
		t.Run(tc.name, func(t *testing.T) {
			exists, err := ownProcessExists(42, func(uint32, bool, uint32) (windows.Handle, error) { return 0, tc.open })
			if exists || !errors.Is(err, tc.want) {
				t.Fatalf("ownProcessExists = %t, %v; want false, %v", exists, err, tc.want)
			}
		})
	}
}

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
