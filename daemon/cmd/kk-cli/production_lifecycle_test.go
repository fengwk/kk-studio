package main

import (
	"bytes"
	"encoding/base64"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/native"
)

const productionLifecycleTimeout = 20 * time.Second

func installLifecycleCard(home string) error {
	id := "123e4567-e89b-42d3-a456-426614174000"
	root := filepath.Join(home, ".kk-studio")
	cards := filepath.Join(root, "environments")
	directory := filepath.Join(cards, id)
	for _, path := range []string{root, cards, directory} {
		if err := native.EnsurePrivateDirectory(path); err != nil {
			return err
		}
	}
	publicKey := base64.StdEncoding.EncodeToString(make([]byte, 32))
	metadata := `{"studioOrigin":"http://127.0.0.1:1","environmentId":"` + id + `","environmentName":"Lifecycle","studioPublicKey":"` + publicKey + `"}`
	if err := native.WritePrivateFile(filepath.Join(directory, "daemon.json"), []byte(metadata)); err != nil {
		return err
	}
	return native.WritePrivateFile(filepath.Join(directory, "daemon.token"), []byte("lifecycle-card-token"))
}

// TestProductionRuntimeProcessLifecycle exercises the compiled daemon: information commands,
// private startup state, the single-runtime directory lock, SIGTERM shutdown and lock release.
// It also proves a second daemon fails immediately instead of sharing the data directory.
func TestProductionRuntimeProcessLifecycle(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("the compiled-daemon lifecycle fixture requires POSIX SIGTERM semantics")
	}
	binary := buildCLIForTest(t)
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	if err := installLifecycleCard(home); err != nil {
		t.Fatal(err)
	}
	const environmentID = "123e4567-e89b-42d3-a456-426614174000"
	cardRoot := filepath.Join(home, ".kk-studio", "environments")
	dataDir := filepath.Join(cardRoot, environmentID)

	for _, tc := range []struct {
		name string
		args []string
		want string
	}{
		{"version", []string{"--version"}, "kk-cli " + config.DaemonVersion},
		{"help", []string{"--help"}, "Usage:"},
		{"daemon-check-name", []string{"daemon", "check", "Lifecycle", "--card-root", cardRoot}, ""},
		{"daemon-check-uuid", []string{"daemon", "check", environmentID, "--card-root", cardRoot}, ""},
	} {
		output, err := exec.Command(binary, tc.args...).CombinedOutput()
		if err != nil {
			t.Fatalf("%s command failed: %v, output=%q", tc.name, err, output)
		}
		if tc.want != "" && !strings.Contains(string(output), tc.want) {
			t.Fatalf("%s output=%q, want substring %q", tc.name, output, tc.want)
		}
	}

	for _, selector := range []string{"missing-lifecycle-card", "323e4567-e89b-42d3-a456-426614174003"} {
		missing := exec.Command(binary, "daemon", "check", selector, "--card-root", cardRoot)
		var stderr bytes.Buffer
		missing.Stderr = &stderr
		err := missing.Run()
		var exit *exec.ExitError
		if !errors.As(err, &exit) || exit.ExitCode() != 1 {
			t.Fatalf("daemon check selector %q error=%v stderr=%q, want exit code 1", selector, err, stderr.String())
		}
	}

	first := exec.Command(binary, "daemon", "start", "Lifecycle", "--card-root", cardRoot, "--runtime-dir", filepath.Dir(binary))
	first.Dir = dataDir
	var firstStderr bytes.Buffer
	first.Stderr = &firstStderr
	if err := first.Start(); err != nil {
		t.Fatal(err)
	}
	firstDone := make(chan error, 1)
	go func() { firstDone <- first.Wait() }()
	exited := false
	stopFirst := func() {
		if exited {
			return
		}
		exited = true
		stopDaemonProcess(t, first, firstDone)
	}
	defer stopFirst()

	waitForDaemonLock(t, dataDir, firstDone, &firstStderr, &exited)
	if output, err := exec.Command(binary, "daemon", "check", environmentID, "--card-root", cardRoot).CombinedOutput(); err != nil {
		t.Fatalf("check failed on a running daemon: %v, output=%q", err, output)
	}
	if info, err := os.Stat(dataDir); err != nil || info.Mode().Perm() != 0o700 {
		t.Fatalf("private card data directory mode = %v, err=%v", info, err)
	}

	second := exec.Command(binary, "daemon", "start", environmentID, "--card-root", cardRoot, "--runtime-dir", filepath.Dir(binary))
	var secondStderr bytes.Buffer
	second.Stderr = &secondStderr
	err := second.Run()
	var exitError *exec.ExitError
	if !errors.As(err, &exitError) || exitError.ExitCode() != 1 {
		t.Fatalf("second daemon error = %v, stderr=%q, want exit code 1", err, secondStderr.String())
	}
	if !strings.Contains(secondStderr.String(), "this environment card already has a running daemon") {
		t.Fatalf("second daemon stderr=%q, want the environment-card lock diagnostic", secondStderr.String())
	}

	if err := first.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-firstDone:
		exited = true
		if err != nil {
			t.Fatalf("daemon exited with error after SIGTERM: %v, stderr=%q", err, firstStderr.String())
		}
	case <-time.After(productionLifecycleTimeout):
		t.Fatalf("daemon did not exit after SIGTERM, stderr=%q", firstStderr.String())
	}
	lock, err := native.AcquireDirectoryLock(dataDir, native.DaemonLockFileName)
	if err != nil {
		t.Fatalf("daemon lock was not released after shutdown: %v", err)
	}
	if err := lock.Close(); err != nil {
		t.Fatal(err)
	}
}

// stopDaemonProcess forwards SIGTERM so the h2-connect bootstrap parent can relay it to the
// daemon child, then escalates to Kill if the process tree does not converge.
func stopDaemonProcess(t *testing.T, command *exec.Cmd, done <-chan error) {
	t.Helper()
	if command.Process == nil {
		return
	}
	if err := command.Process.Signal(syscall.SIGTERM); err != nil {
		_ = command.Process.Kill()
	} else {
		select {
		case <-done:
			return
		case <-time.After(5 * time.Second):
			_ = command.Process.Kill()
		}
	}
	select {
	case <-done:
	case <-time.After(productionLifecycleTimeout):
		t.Errorf("daemon process tree did not stop after the test cleanup")
	}
}

func buildCLIForTest(t *testing.T) string {
	t.Helper()
	goTool, err := exec.LookPath("go")
	if err != nil {
		t.Skipf("the Go toolchain is unavailable: %v", err)
	}
	// Windows resolves a child process only through an executable extension.
	name := "kk-cli"
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	binary := filepath.Join(t.TempDir(), name)
	build := exec.Command(goTool, "build", "-o", binary, ".")
	build.Env = append(os.Environ(), "CGO_ENABLED=0")
	var output bytes.Buffer
	build.Stdout, build.Stderr = &output, &output
	if err := build.Run(); err != nil {
		t.Fatalf("build daemon: %v\n%s", err, output.String())
	}
	return binary
}

// waitForDaemonLock waits until the daemon holds its directory lock, then checks the lock is busy.
// The daemon opens its Temp manifest only after it acquires the lock. Watching
// the manifest directory avoids racing the daemon for the lock during startup.
// An early exit consumes done, so it marks the process as exited for the caller's cleanup.
func waitForDaemonLock(t *testing.T, dataDir string, done <-chan error, stderr *bytes.Buffer, exited *bool) {
	t.Helper()
	deadline := time.NewTimer(productionLifecycleTimeout)
	defer deadline.Stop()
	ticker := time.NewTicker(50 * time.Millisecond)
	defer ticker.Stop()
	manifest := filepath.Join(dataDir, "temp-manifest-v2")
	for {
		_, err := os.Stat(manifest)
		if err == nil {
			break
		}
		if !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("inspect Temp manifest directory: %v", err)
		}
		select {
		case err := <-done:
			*exited = true
			t.Fatalf("daemon exited before acquiring its lock: %v, stderr=%q", err, stderr.String())
		case <-deadline.C:
			t.Fatalf("daemon did not acquire its lock, stderr=%q", stderr.String())
		case <-ticker.C:
		}
	}
	lock, err := native.AcquireDirectoryLock(dataDir, native.DaemonLockFileName)
	if err == nil {
		_ = lock.Close()
		t.Fatal("the running daemon does not hold its directory lock")
	}
	if !errors.Is(err, native.ErrDirectoryLockBusy) {
		t.Fatalf("inspect daemon lock: %v", err)
	}
}
