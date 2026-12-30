package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const productionLifecycleTimeout = 20 * time.Second

func installLifecycleCard(home string) error {
	return installLifecycleCardAt(home, "http://127.0.0.1:1", make([]byte, 32))
}

func installLifecycleCardAt(home, origin string, publicKey []byte) error {
	root := filepath.Join(home, ".kk-studio")
	cards := filepath.Join(root, "environments")
	directory := filepath.Join(cards, e2eSelector)
	for _, path := range []string{root, cards, directory} {
		if err := native.EnsurePrivateDirectory(path); err != nil {
			return err
		}
	}
	metadata, err := json.Marshal(card.Metadata{
		StudioOrigin: origin, EnvironmentID: e2eEnvironmentID, DeploymentID: e2eDeploymentID,
		EnvironmentName: "Lifecycle", StudioPublicKey: base64.StdEncoding.EncodeToString(publicKey),
	})
	if err != nil {
		return err
	}
	if err := native.WritePrivateFile(filepath.Join(directory, "daemon.json"), metadata); err != nil {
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

	dialed := make(chan struct{})
	firstDial := sync.OnceFunc(func() { close(dialed) })
	studio := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/ws/daemon" && r.URL.Query().Get("environmentId") == e2eEnvironmentNumber {
			firstDial()
		}
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer studio.Close()
	if err := installLifecycleCardAt(home, studio.URL, make([]byte, 32)); err != nil {
		t.Fatal(err)
	}
	cardRoot := filepath.Join(home, ".kk-studio", "environments")
	dataDir := filepath.Join(cardRoot, e2eSelector)

	for _, tc := range []struct {
		name string
		args []string
		want string
	}{
		{"version", []string{"--version"}, "kk-cli " + config.DaemonVersion},
		{"help", []string{"--help"}, "Usage:"},
		{"daemon-check-name", []string{"daemon", "check", "Lifecycle", "--card-root", cardRoot}, ""},
		{"daemon-check-selector", []string{"daemon", "check", e2eSelector, "--card-root", cardRoot}, ""},
	} {
		output, err := exec.Command(binary, tc.args...).CombinedOutput()
		if err != nil {
			t.Fatalf("%s command failed: %v, output=%q", tc.name, err, output)
		}
		if tc.want != "" && !strings.Contains(string(output), tc.want) {
			t.Fatalf("%s output=%q, want substring %q", tc.name, output, tc.want)
		}
	}

	for _, selector := range []string{"missing-lifecycle-card", "323e4567-e89b-42d3-a456-426614174003." + e2eEnvironmentNumber} {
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
	defer func() {
		if !exited {
			stopDaemonProcess(t, first, firstDone)
		}
	}()

	// Temp storage opens before Bash sampling. Only the first control dial proves
	// startup finished and SIGTERM will exercise the running daemon's shutdown.
	select {
	case <-dialed:
	case err := <-firstDone:
		exited = true
		t.Fatalf("daemon exited before dialing Studio: %v, stderr=%q", err, firstStderr.String())
	case <-time.After(productionLifecycleTimeout):
		t.Fatal("daemon did not dial Studio")
	}
	if err := probeDirectoryLock(dataDir); !errors.Is(err, native.ErrDirectoryLockBusy) {
		t.Fatalf("running daemon lock = %v, want busy", err)
	}
	if info, err := os.Stat(filepath.Join(dataDir, "temp-manifest")); err != nil || !info.IsDir() {
		t.Fatalf("Temp manifest directory = %v, err=%v", info, err)
	}
	if output, err := exec.Command(binary, "daemon", "check", e2eSelector, "--card-root", cardRoot).CombinedOutput(); err != nil {
		t.Fatalf("check failed on a running daemon: %v, output=%q", err, output)
	}
	if info, err := os.Stat(dataDir); err != nil || info.Mode().Perm() != 0o700 {
		t.Fatalf("private card data directory mode = %v, err=%v", info, err)
	}

	second := exec.Command(binary, "daemon", "start", e2eSelector, "--card-root", cardRoot, "--runtime-dir", filepath.Dir(binary))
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
		t.Fatal("daemon did not exit after SIGTERM")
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
