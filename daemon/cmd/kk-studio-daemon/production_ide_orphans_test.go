package main

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/ide"
	"github.com/fengwk/kk-studio/daemon/internal/native"
)

// The single-instance lock gates startup, but acquiring it cannot certify previous process exit.
func TestPrepareDataDirectoryPreservesUnprovenIDEOrphans(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir()}
	const viewID = "123e4567-e89b-42d3-a456-426614174000"
	files := map[string]string{
		filepath.Join(cfg.DataDir, "ide", "views", viewID+".code-workspace"):   ide.WorkspaceFileContent(""),
		filepath.Join(cfg.DataDir, "ide", "recovery", viewID+".json"):          "recovery fixture",
		filepath.Join(cfg.DataDir, "ide", "code-server", "user-data", "draft"): "editor draft fixture",
	}
	for path, body := range files {
		if err := native.EnsurePrivateDirectory(filepath.Dir(path)); err != nil {
			t.Fatal(err)
		}
		if err := native.WritePrivateFile(path, []byte(body)); err != nil {
			t.Fatal(err)
		}
	}

	var logs bytes.Buffer
	originalLogger := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&logs, &slog.HandlerOptions{Level: slog.LevelInfo})))
	t.Cleanup(func() { slog.SetDefault(originalLogger) })

	const diagnostic = "previous process exit is not proven"
	var runErr error
	func() {
		lock, err := native.AcquireDirectoryLock(cfg.DataDir, native.DaemonLockFileName)
		if err != nil {
			t.Fatal(err)
		}
		defer func() {
			if err := lock.Close(); err != nil {
				t.Error(err)
			}
		}()
		_, cleanup, err := prepareDataDirectory(context.Background(), cfg, &runErr)
		if cleanup != nil {
			cleanup()
		}
		if !errors.Is(err, native.ErrDirectoryLockBusy) || strings.Contains(logs.String(), diagnostic) {
			t.Fatalf("startup with a busy lock: err=%v logs=%q", err, logs.String())
		}
	}()
	logs.Reset()
	_, cleanup, err := prepareDataDirectory(context.Background(), cfg, &runErr)
	if err != nil {
		t.Fatal(err)
	}
	cleanup()
	if runErr != nil || !strings.Contains(logs.String(), diagnostic) {
		t.Fatalf("expected an observable skip, got err=%v logs=%q", runErr, logs.String())
	}
	for path, want := range files {
		got, err := os.ReadFile(path)
		if err != nil || string(got) != want {
			t.Errorf("IDE file %q was not preserved: %v", path, err)
		}
	}
}
