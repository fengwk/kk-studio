package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

// Startup removes only this Environment's leftovers, after it owns daemon.lock and before it can
// start a process. A Daemon that finds the card running removes nothing.
func TestDaemonStartupCleansOwnLeftoversUnderDaemonLock(t *testing.T) {
	temp, home := t.TempDir(), t.TempDir()
	for _, name := range []string{"TMPDIR", "TMP", "TEMP"} {
		t.Setenv(name, temp)
	}
	if err := installLifecycleCard(home); err != nil {
		t.Fatal(err)
	}
	cardRoot := filepath.Join(home, ".kk-studio", "environments")
	dataDir := filepath.Join(cardRoot, e2eSelector)
	store, err := card.NewStoreAt(cardRoot)
	if err != nil {
		t.Fatal(err)
	}
	var own, foreign []string
	for _, kind := range []string{"kk-cli-process-scope-", "kk-studio-update-"} {
		own = append(own, filepath.Join(temp, native.EnvironmentTempPrefix(kind, e2eSelector, dataDir)+"1"))
		foreign = append(foreign, filepath.Join(temp, native.EnvironmentTempPrefix(kind, "123e4567-e89b-42d3-a456-426614174001."+e2eEnvironmentNumber, dataDir)+"1"))
	}
	own = append(own,
		filepath.Join(dataDir, "ide", "code-server", "extensions", "kk-studio-ide-bridge.staging-1"),
		filepath.Join(dataDir, "lsp", ".install-1"),
		filepath.Join(dataDir, "lsp", ".uninstall-2"),
	)
	for _, path := range append(append([]string(nil), own...), foreign...) {
		if err := native.EnsurePrivateDirectory(path); err != nil {
			t.Fatal(err)
		}
	}
	requireDirectories := func(paths []string, want bool) {
		t.Helper()
		for _, path := range paths {
			if _, err := os.Lstat(path); (err == nil) != want || err != nil && !errors.Is(err, os.ErrNotExist) {
				t.Errorf("%s present=%v (%v), want %v", path, err == nil, err, want)
			}
		}
	}

	lock, err := native.AcquireDirectoryLock(dataDir, native.DaemonLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	err = runCard(context.Background(), store, "Lifecycle", "", startProcessSupervision)
	if closeErr := lock.Close(); closeErr != nil {
		t.Fatal(closeErr)
	}
	if !errors.Is(err, card.ErrRunning) {
		t.Fatalf("second daemon error = %v", err)
	}
	requireDirectories(own, true)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	started := false
	if err := runCard(ctx, store, "Lifecycle", "", func(config.DaemonConfig, *error) (native.UpdateSupervisor, func(), error) {
		started = true
		requireDirectories(own, false)
		cancel()
		return inertSupervisor{}, func() {}, nil
	}); err != nil {
		t.Fatal(err)
	}
	if !started {
		t.Fatal("startup did not reach process supervision")
	}
	requireDirectories(foreign, true)
}
