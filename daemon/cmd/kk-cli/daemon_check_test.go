package main

import (
	"context"
	"encoding/base64"
	"errors"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// Exercise the compiled preflight and startup against the same private config cache.
func TestDaemonCheckValidatesCacheWithoutWrites(t *testing.T) {
	binary := buildCLIForTest(t)
	const environment = "123e4567-e89b-42d3-a456-426614174000"
	const otherEnvironment = "323e4567-e89b-42d3-a456-426614174003"
	for _, test := range []struct {
		name string
		want string
	}{
		{"valid", ""},
		{"corrupt", "configuration cache is invalid"},
		{"wrong environment", "configuration cache belongs to a different environment"},
		{"wrong permissions", "cannot inspect configuration cache"},
		{"pending rebind", "environment card rebind is pending"},
	} {
		t.Run(test.name, func(t *testing.T) {
			if test.name == "wrong permissions" && runtime.GOOS == "windows" {
				t.Skip("Windows ACLs are not represented by POSIX mode bits")
			}
			home := t.TempDir()
			if err := installLifecycleCard(home); err != nil {
				t.Fatal(err)
			}
			root := filepath.Join(home, ".kk-studio", "environments")
			dir := filepath.Join(root, environment)
			initial, err := config.LoadCardConfig(dir, filepath.Dir(binary), environment, "http://127.0.0.1:1", base64.StdEncoding.EncodeToString(make([]byte, 32)))
			if err != nil {
				t.Fatal(err)
			}
			id := environment
			if test.name == "wrong environment" {
				id = otherEnvironment
			}
			data, err := config.EncodeConfigurationCache(id, 0, &protocol.DaemonConfiguration{})
			if err != nil {
				t.Fatal(err)
			}
			if test.name == "corrupt" {
				data = []byte("{corrupt")
			}
			if err := native.WritePrivateFile(initial.ConfigPath, data); err != nil {
				t.Fatal(err)
			}
			switch test.name {
			case "wrong permissions":
				if err := os.Chmod(initial.ConfigPath, 0644); err != nil {
					t.Fatal(err)
				}
			case "pending rebind":
				stageInterruptedRebind(t, dir)
			}

			before := snapshotCardTree(t, root)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			check := exec.CommandContext(ctx, binary, "daemon", "check", "Lifecycle", "--card-root", root)
			output, err := check.CombinedOutput()
			if test.want == "" {
				if err != nil {
					t.Errorf("check error = %v, output = %q", err, output)
				}
			} else {
				assertDaemonConfigDiagnostic(t, "check", output, err, test.want)
			}
			if !reflect.DeepEqual(before, snapshotCardTree(t, root)) {
				t.Error("check modified the card tree")
			}
			if test.want != "" && test.name != "pending rebind" {
				start := exec.CommandContext(ctx, binary, "daemon", "start", environment, "--card-root", root)
				output, err := start.CombinedOutput()
				assertDaemonConfigDiagnostic(t, "start", output, err, test.want)
				if _, err := os.Stat(filepath.Join(dir, "temp-manifest-v2")); !errors.Is(err, os.ErrNotExist) {
					t.Errorf("start reached runtime setup: %v", err)
				}
			}
		})
	}
}

func assertDaemonConfigDiagnostic(t *testing.T, action string, output []byte, err error, want string) {
	t.Helper()
	var exited *exec.ExitError
	if !errors.As(err, &exited) || exited.ExitCode() != 1 || !strings.Contains(string(output), want) {
		t.Errorf("daemon %s: error = %v, output = %q; want exit 1 and %q", action, err, output, want)
	}
}

func stageInterruptedRebind(t *testing.T, dir string) {
	t.Helper()
	pending := filepath.Join(dir, ".rebind")
	if err := native.EnsurePrivateDirectory(pending); err != nil {
		t.Fatal(err)
	}
	for _, file := range []struct{ from, to string }{
		{"daemon.json", "daemon.json"}, {"daemon.token", "previous.token"},
	} {
		data, err := os.ReadFile(filepath.Join(dir, file.from))
		if err != nil {
			t.Fatal(err)
		}
		if err := native.WritePrivateFile(filepath.Join(pending, file.to), data); err != nil {
			t.Fatal(err)
		}
	}
	if err := native.WritePrivateFile(filepath.Join(dir, "daemon.token"), []byte("pending-test-credential")); err != nil {
		t.Fatal(err)
	}
}

type cardTreeEntry struct {
	mode     fs.FileMode
	modified time.Time
	contents []byte
}

func snapshotCardTree(t *testing.T, root string) map[string]cardTreeEntry {
	t.Helper()
	out := make(map[string]cardTreeEntry)
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		item := cardTreeEntry{mode: info.Mode(), modified: info.ModTime()}
		if !d.IsDir() {
			item.contents, err = os.ReadFile(path)
			if err != nil {
				return err
			}
		}
		out[path] = item
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return out
}
