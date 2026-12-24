package update

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

const jobDirectoryKind = "kk-studio-update-"

func jobPrefix(environmentID, dataDir string) string {
	return native.EnvironmentTempPrefix(jobDirectoryKind, environmentID, dataDir)
}

// CleanupJobDirectories removes update job directories left below tempDir by an interrupted
// Daemon or job. The caller holds daemon.lock. A job outlives the Daemon that launched it and is
// still running while it starts the new version, so its directory is kept until it exits.
func CleanupJobDirectories(tempDir, environmentID, dataDir string) error {
	root, err := os.OpenRoot(tempDir)
	if err != nil {
		return err
	}
	defer root.Close()
	_, err = native.RemoveLeftoverDirectories(root, jobPrefix(environmentID, dataDir), jobRunning)
	return err
}

// jobRunning reads the process ID the job publishes in its ready marker. Without that marker the
// job never started waiting, and the Daemon that could have released its permit is gone.
func jobRunning(work string) (bool, error) {
	body, err := readBoundedFile(filepath.Join(work, "ready"), 32)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(body)))
	if err != nil || pid <= 0 {
		return false, fmt.Errorf("invalid update job marker in %s", work)
	}
	return native.OwnProcessExists(pid)
}
