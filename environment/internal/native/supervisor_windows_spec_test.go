//go:build windows

package native

import (
	"context"
	"errors"
	"testing"
)

// TestWindowsSupervisor_RejectsStartAfterClose verifies the closed supervisor fails before launching.
func TestWindowsSupervisor_RejectsStartAfterClose(t *testing.T) {
	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	if err := supervisor.Close(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := supervisor.Start(context.Background(), ProcessSpec{Executable: "missing.exe"}); !errors.Is(err, errSupervisorClosed) {
		t.Fatalf("Start after Close error = %v, want %v", err, errSupervisorClosed)
	}
}

// TestWindowsSupervisor_PreCancelledStartDoesNotLaunch verifies cancellation blocks process creation.
func TestWindowsSupervisor_PreCancelledStartDoesNotLaunch(t *testing.T) {
	supervisor, err := NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer supervisor.Close(context.Background())
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := supervisor.Start(ctx, ProcessSpec{Executable: "missing.exe"}); !errors.Is(err, context.Canceled) {
		t.Fatalf("pre-cancelled Start error = %v, want %v", err, context.Canceled)
	}
}
