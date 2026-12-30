package ide

import (
	"errors"
	"fmt"
	"io/fs"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"syscall"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const (
	// Unix socket paths are length-limited, so the session socket does not use TMPDIR.
	ipcParentDirectory  = "/tmp"
	ipcDirectoryKind    = "kk-studio-ide-"
	sessionSocketName   = "session.sock"
	bridgeStagingPrefix = bridgeExtensionName + ".staging-"
	socketProbeTimeout  = time.Second
)

// CleanupLeftovers removes IPC and extension staging directories left by an interrupted Daemon.
// The caller holds daemon.lock and has not started the IDE service.
func CleanupLeftovers(cfg config.DaemonConfig) error {
	err := cleanupBridgeStaging(cfg.DataDir)
	if runtime.GOOS != "windows" {
		err = errors.Join(err, cleanupIPCDirectories(ipcParentDirectory, cfg))
	}
	return err
}

func ipcPrefix(cfg config.DaemonConfig) string {
	return native.EnvironmentTempPrefix(ipcDirectoryKind, strconv.FormatInt(cfg.EnvironmentID, 10), cfg.DataDir)
}

func cleanupIPCDirectories(parent string, cfg config.DaemonConfig) error {
	root, err := os.OpenRoot(parent)
	if err != nil {
		return err
	}
	defer root.Close()
	_, err = native.RemoveLeftoverDirectories(root, ipcPrefix(cfg), sessionSocketListening)
	return err
}

// sessionSocketListening reports whether a surviving code-server still serves its session socket.
func sessionSocketListening(directory string) (bool, error) {
	socket := filepath.Join(directory, sessionSocketName)
	info, err := os.Lstat(socket)
	if errors.Is(err, fs.ErrNotExist) || err == nil && info.Mode().Type() != fs.ModeSocket {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	connection, err := net.DialTimeout("unix", socket, socketProbeTimeout)
	if errors.Is(err, syscall.ECONNREFUSED) || errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return true, connection.Close()
}

// cleanupBridgeStaging walks to the extensions directory without following links. Only the
// Daemon that holds daemon.lock creates staging directories there.
func cleanupBridgeStaging(dataDir string) error {
	root, err := os.OpenRoot(dataDir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	for _, name := range []string{"ide", "code-server", "extensions"} {
		child, err := openChildDirectory(root, name)
		if errors.Is(err, fs.ErrNotExist) {
			return nil
		}
		if err != nil {
			return err
		}
		_ = root.Close()
		root = child
	}
	_, err = native.RemoveLeftoverDirectories(root, bridgeStagingPrefix, nil)
	return err
}

func openChildDirectory(parent *os.Root, name string) (*os.Root, error) {
	info, err := parent.Lstat(name)
	if err != nil {
		return nil, err
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("%s is not a real directory", filepath.Join(parent.Name(), name))
	}
	child, err := parent.OpenRoot(name)
	if err != nil {
		return nil, err
	}
	opened, err := child.Stat(".")
	if err == nil && !os.SameFile(info, opened) {
		err = fmt.Errorf("%s changed while it was opened", child.Name())
	}
	if err != nil {
		return nil, errors.Join(err, child.Close())
	}
	return child, nil
}
