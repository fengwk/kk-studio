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

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/ide"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	orphanDiagnostic = "Possible IDE orphan descriptors retained"
	orphanViewID     = "123e4567-e89b-42d3-a456-426614174000"
)

// The runtime reports a possible orphan without deleting descriptors or editor data.
func TestProductionRuntimeReportsAndPreservesUnprovenIDEOrphans(t *testing.T) {
	if _, err := config.ReleaseKey(runtime.GOOS, runtime.GOARCH); err != nil {
		t.Skip(err)
	}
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
	lock, err := native.AcquireDirectoryLock(cfg.DataDir, native.DaemonLockFileName)
	if err != nil {
		t.Fatal(err)
	}
	err = (productionRuntime{}).run(context.Background(), cfg, func(*error) (native.UpdateSupervisor, func(), error) {
		return inertSupervisor{}, func() {}, nil
	})
	if err == nil || !strings.Contains(err.Error(), "descendant tracking") {
		t.Fatalf("expected startup to stop at the missing descendant tracker, got %v", err)
	}
	if err := lock.Close(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(logs.String(), orphanDiagnostic) || strings.Contains(logs.String(), orphanViewID) {
		t.Fatalf("expected a category-only diagnostic, got err=%v logs=%q", err, logs.String())
	}
	for path, want := range files {
		got, err := os.ReadFile(path)
		if err != nil || string(got) != want {
			t.Errorf("IDE file %q was not preserved: %v", path, err)
		}
	}
}

// Missing, empty and unmanaged views directories are not possible orphan descriptors.
func TestIDEOrphanProbeQuietWithoutManagedDescriptor(t *testing.T) {
	for _, fixture := range []string{"missing", "empty", "unmanaged"} {
		t.Run(fixture, func(t *testing.T) {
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
			if hasPossibleIDEOrphan(cfg.DataDir) {
				t.Fatal("orphan probe accepted a directory without a managed descriptor")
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
