package ide

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
)

func leftoverConfig(t *testing.T) config.DaemonConfig {
	t.Helper()
	return config.DaemonConfig{EnvironmentID: "123e4567-e89b-42d3-a456-426614174000", DataDir: t.TempDir()}
}

func makeLeftover(t *testing.T, path string) string {
	t.Helper()
	if err := os.MkdirAll(path, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(path, "file"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func requireLeftover(t *testing.T, path string, want bool) {
	t.Helper()
	if _, err := os.Lstat(path); (err == nil) != want || err != nil && !errors.Is(err, os.ErrNotExist) {
		t.Errorf("%s present=%v (%v), want %v", path, err == nil, err, want)
	}
}

// An IPC directory is kept while its session socket is served and removed once the owner is gone.
func TestCleanupIPCDirectoriesKeepsServedAndForeignSockets(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows uses no IPC directory")
	}
	// Socket paths below t.TempDir can exceed the platform limit.
	parent, err := os.MkdirTemp("/tmp", "kk")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(parent) })
	cfg := leftoverConfig(t)
	other := cfg
	other.EnvironmentID = "123e4567-e89b-42d3-a456-426614174001"
	served := makeLeftover(t, filepath.Join(parent, ipcPrefix(cfg)+"1"))
	unstarted := makeLeftover(t, filepath.Join(parent, ipcPrefix(cfg)+"2"))
	foreign := makeLeftover(t, filepath.Join(parent, ipcPrefix(other)+"1"))
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: filepath.Join(served, sessionSocketName), Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	// A killed code-server leaves its socket file behind.
	listener.SetUnlinkOnClose(false)
	if err := cleanupIPCDirectories(parent, cfg); err != nil {
		t.Fatal(err)
	}
	requireLeftover(t, served, true)
	requireLeftover(t, unstarted, false)
	requireLeftover(t, foreign, true)
	if err := listener.Close(); err != nil {
		t.Fatal(err)
	}
	if err := cleanupIPCDirectories(parent, cfg); err != nil {
		t.Fatal(err)
	}
	requireLeftover(t, served, false)
	requireLeftover(t, foreign, true)
}

func TestIPCDirectoryNamesItsEnvironment(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows uses no IPC directory")
	}
	manager := &codeServerManager{cfg: leftoverConfig(t)}
	directory, err := manager.ensureIPCDirectory()
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(filepath.Base(directory), ipcPrefix(manager.cfg)) {
		t.Errorf("IPC directory %s does not carry its environment prefix", directory)
	}
	if err := manager.removeIPCDirectory(); err != nil {
		t.Fatal(err)
	}
}

// Staging is removed while installed extensions and similarly named entries stay.
func TestCleanupBridgeStaging(t *testing.T) {
	cfg := leftoverConfig(t)
	if err := cleanupBridgeStaging(cfg.DataDir); err != nil {
		t.Fatalf("missing extension storage: %v", err)
	}
	extensions := IDEPathsFor(cfg).ExtensionsDir
	staging := makeLeftover(t, filepath.Join(extensions, bridgeStagingPrefix+"1"))
	installed := makeLeftover(t, filepath.Join(extensions, bridgeExtensionName))
	named := makeLeftover(t, filepath.Join(extensions, bridgeStagingPrefix+"user"))
	if err := cleanupBridgeStaging(cfg.DataDir); err != nil {
		t.Fatal(err)
	}
	requireLeftover(t, staging, false)
	requireLeftover(t, installed, true)
	requireLeftover(t, named, true)
}

// A linked path component never leads the cleanup into another directory.
func TestCleanupBridgeStagingDoesNotFollowLinks(t *testing.T) {
	for _, linked := range []string{"ide", "code-server", "extensions"} {
		t.Run(linked, func(t *testing.T) {
			cfg := leftoverConfig(t)
			// The target stays inside the data directory, where os.Root alone would follow it.
			path := cfg.DataDir
			target := filepath.Join(cfg.DataDir, "elsewhere")
			staging := target
			reached := false
			for _, name := range []string{"ide", "code-server", "extensions"} {
				if reached {
					staging = filepath.Join(staging, name)
					continue
				}
				path = filepath.Join(path, name)
				reached = name == linked
			}
			staging = makeLeftover(t, filepath.Join(staging, bridgeStagingPrefix+"1"))
			if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
				t.Fatal(err)
			}
			relative, err := filepath.Rel(filepath.Dir(path), target)
			if err != nil {
				t.Fatal(err)
			}
			if err := os.Symlink(relative, path); err != nil {
				t.Skipf("symlinks unavailable: %v", err)
			}
			if err := cleanupBridgeStaging(cfg.DataDir); err == nil {
				t.Error("linked extension storage was accepted")
			}
			requireLeftover(t, staging, true)
		})
	}
}
