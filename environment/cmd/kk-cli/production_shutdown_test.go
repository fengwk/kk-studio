package main

import (
	"context"
	"errors"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

// The directory lock protects the whole daemon lifetime, so a second daemon must still fail to take
// over the environment while the process supervisor is stopping managed children.
func TestProductionShutdownReleasesDirectoryLockAfterProcessSupervision(t *testing.T) {
	home := t.TempDir()
	if err := installLifecycleCard(home); err != nil {
		t.Fatal(err)
	}
	cardRoot := filepath.Join(home, ".kk-studio", "environments")
	directory := filepath.Join(cardRoot, "123e4567-e89b-42d3-a456-426614174000")
	store, err := card.NewStoreAt(cardRoot)
	if err != nil {
		t.Fatal(err)
	}
	var probeErr error
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	startSupervision := func(config.DaemonConfig, *error) (native.UpdateSupervisor, func(), error) {
		cancel()
		return inertSupervisor{}, func() { probeErr = probeDirectoryLock(directory) }, nil
	}
	// The daemon is asked to stop once supervision and the card lock are held, so its cleanup can
	// probe the lock before it is released.
	if err := runCard(ctx, store, "Lifecycle", "", startSupervision); err != nil {
		t.Fatal(err)
	}
	if !errors.Is(probeErr, native.ErrDirectoryLockBusy) {
		t.Fatalf("directory lock probe during process supervision shutdown = %v, want the lock to still be held", probeErr)
	}
	takeover, err := native.AcquireDirectoryLock(directory, native.DaemonLockFileName)
	if err != nil {
		t.Fatalf("directory lock was not released after shutdown: %v", err)
	}
	if err := takeover.Close(); err != nil {
		t.Fatal(err)
	}
}

// probeDirectoryLock reports the takeover error a second daemon would observe.
func probeDirectoryLock(directory string) error {
	lock, err := native.AcquireDirectoryLock(directory, native.DaemonLockFileName)
	if err != nil {
		return err
	}
	return lock.Close()
}

// inertSupervisor stands in for process supervision: the fixture fails startup before any managed
// process could start.
type inertSupervisor struct{}

func (inertSupervisor) Start(context.Context, native.ProcessSpec) (native.ManagedProcess, error) {
	return nil, errors.New("the shutdown fixture starts no managed process")
}
func (inertSupervisor) Close(context.Context) error   { return nil }
func (inertSupervisor) Suspend(context.Context) error { return nil }
func (inertSupervisor) Resume()                       {}
