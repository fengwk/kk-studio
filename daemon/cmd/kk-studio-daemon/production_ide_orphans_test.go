package main

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/ide"
	"github.com/fengwk/kk-studio/daemon/internal/native"
)

const (
	orphanDiagnostic = "Possible IDE orphan descriptors retained"
	orphanViewID     = "123e4567-e89b-42d3-a456-426614174000"
)

// The single-instance lock gates the diagnostic, but does not authorize file deletion.
func TestPrepareDataDirectoryPreservesUnprovenIDEOrphans(t *testing.T) {
	cfg := config.DaemonConfig{DataDir: t.TempDir(), EnvironmentID: e2eEnvironmentID}
	files := map[string]string{
		filepath.Join(cfg.DataDir, "ide", "views", orphanViewID+".code-workspace"): ide.WorkspaceFileContent(""),
		filepath.Join(cfg.DataDir, "ide", "recovery", orphanViewID+".json"):        "recovery fixture",
		filepath.Join(cfg.DataDir, "ide", "code-server", "user-data", "draft"):     "editor draft fixture",
	}
	for path, body := range files {
		if err := native.EnsurePrivateDirectory(filepath.Dir(path)); err != nil {
			t.Fatal(err)
		}
		if err := native.WritePrivateFile(path, []byte(body)); err != nil {
			t.Fatal(err)
		}
	}

	logs := captureIDEOrphanLogs(t)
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
		if !errors.Is(err, native.ErrDirectoryLockBusy) || strings.Contains(logs.String(), orphanDiagnostic) {
			t.Fatalf("startup with a busy lock: err=%v logs=%q", err, logs.String())
		}
	}()
	logs.Reset()
	_, cleanup, err := prepareDataDirectory(context.Background(), cfg, &runErr)
	if err != nil {
		t.Fatal(err)
	}
	cleanup()
	if runErr != nil || !strings.Contains(logs.String(), orphanDiagnostic) || strings.Contains(logs.String(), orphanViewID) {
		t.Fatalf("expected a category-only diagnostic, got err=%v logs=%q", runErr, logs.String())
	}
	for path, want := range files {
		got, err := os.ReadFile(path)
		if err != nil || string(got) != want {
			t.Errorf("IDE file %q was not preserved: %v", path, err)
		}
	}
}

// Missing, empty and unmanaged views directories must not produce orphan diagnostics.
func TestPrepareDataDirectoryQuietWithoutIDEOrphan(t *testing.T) {
	logs := captureIDEOrphanLogs(t)
	for _, fixture := range []string{"missing", "empty", "unmanaged"} {
		t.Run(fixture, func(t *testing.T) {
			logs.Reset()
			cfg := config.DaemonConfig{DataDir: t.TempDir(), EnvironmentID: e2eEnvironmentID}
			views := filepath.Join(cfg.DataDir, "ide", "views")
			if fixture != "missing" {
				if err := native.EnsurePrivateDirectory(views); err != nil {
					t.Fatal(err)
				}
			}
			if fixture == "unmanaged" {
				if err := native.EnsurePrivateDirectory(filepath.Join(views, orphanViewID+".code-workspace")); err != nil {
					t.Fatal(err)
				}
				if err := native.WritePrivateFile(filepath.Join(views, "unmanaged.code-workspace"), nil); err != nil {
					t.Fatal(err)
				}
			}
			var runErr error
			_, cleanup, err := prepareDataDirectory(context.Background(), cfg, &runErr)
			if err != nil {
				t.Fatal(err)
			}
			cleanup()
			if runErr != nil || strings.Contains(logs.String(), orphanDiagnostic) {
				t.Fatalf("unexpected orphan diagnostic: err=%v logs=%q", runErr, logs.String())
			}
		})
	}
}

// A canonical name is not a candidate if a directory component or the entry itself is a link.
func TestIDEOrphanProbeDoesNotFollowLinks(t *testing.T) {
	for _, linked := range []string{"ide", "views", "descriptor"} {
		t.Run(linked, func(t *testing.T) {
			dataDir := t.TempDir()
			outsideIDE := filepath.Join(t.TempDir(), "ide")
			outsideViews := filepath.Join(outsideIDE, "views")
			if err := native.EnsurePrivateDirectory(outsideViews); err != nil {
				t.Fatal(err)
			}
			name := orphanViewID + ".code-workspace"
			outsideFile := filepath.Join(outsideViews, name)
			if err := native.WritePrivateFile(outsideFile, nil); err != nil {
				t.Fatal(err)
			}
			ideDir := filepath.Join(dataDir, "ide")
			views := filepath.Join(ideDir, "views")
			target, link := outsideIDE, ideDir
			switch linked {
			case "views":
				target, link = outsideViews, views
			case "descriptor":
				target, link = outsideFile, filepath.Join(views, name)
			}
			if err := native.EnsurePrivateDirectory(filepath.Dir(link)); err != nil {
				t.Fatal(err)
			}
			if err := native.EnsurePrivateDirectory(dataDir); err != nil {
				t.Fatal(err)
			}
			if err := os.Symlink(target, link); err != nil {
				const privilegeNotHeld = syscall.Errno(1314) // Windows ERROR_PRIVILEGE_NOT_HELD.
				if runtime.GOOS == "windows" && (errors.Is(err, os.ErrPermission) || errors.Is(err, privilegeNotHeld)) {
					t.Skipf("symlink creation requires additional privileges: %v", err)
				}
				t.Fatal(err)
			}
			if hasPossibleIDEOrphan(dataDir) {
				t.Fatal("orphan probe accepted a link")
			}
		})
	}
}

func captureIDEOrphanLogs(t *testing.T) *bytes.Buffer {
	t.Helper()
	var logs bytes.Buffer
	originalLogger := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&logs, nil)))
	t.Cleanup(func() { slog.SetDefault(originalLogger) })
	return &logs
}
