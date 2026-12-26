package update

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"testing"
	"time"
)

const otherEnvironmentID = "123e4567-e89b-42d3-a456-4266141740ff"

func jobDirectory(t *testing.T, temp, environmentID, dataDir, ready string) string {
	t.Helper()
	work, _, err := prepareJobDirectory(temp, jobPrefix(environmentID, dataDir))
	if err != nil {
		t.Fatal(err)
	}
	if ready != "" {
		if err := os.WriteFile(filepath.Join(work, "ready"), []byte(ready), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return work
}

func requireJobDirectory(t *testing.T, path string, want bool) {
	t.Helper()
	if _, err := os.Lstat(path); (err == nil) != want || err != nil && !errors.Is(err, os.ErrNotExist) {
		t.Errorf("%s present=%v (%v), want %v", path, err == nil, err, want)
	}
}

// A job directory is removed only when this Environment owns it and no job process uses it.
func TestCleanupJobDirectoriesKeepsRunningAndForeignJobs(t *testing.T) {
	temp, dataDir := t.TempDir(), t.TempDir()
	unstarted := jobDirectory(t, temp, installerTestEnvironmentID, dataDir, "")
	running := jobDirectory(t, temp, installerTestEnvironmentID, dataDir, strconv.Itoa(os.Getpid()))
	foreign := jobDirectory(t, temp, otherEnvironmentID, dataDir, "")
	if err := CleanupJobDirectories(temp, installerTestEnvironmentID, dataDir); err != nil {
		t.Fatal(err)
	}
	requireJobDirectory(t, unstarted, false)
	requireJobDirectory(t, running, true)
	requireJobDirectory(t, foreign, true)

	invalid := jobDirectory(t, temp, installerTestEnvironmentID, dataDir, "invalid")
	if err := CleanupJobDirectories(temp, installerTestEnvironmentID, dataDir); err == nil {
		t.Fatal("invalid job marker was not reported")
	}
	requireJobDirectory(t, invalid, true)
}

// The real Unix runner publishes its own process, which stays authoritative until it is killed.
func TestCleanupJobDirectoriesFollowsUnixRunner(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("the Unix runner requires Bash")
	}
	temp, dataDir := t.TempDir(), t.TempDir()
	work := jobDirectory(t, temp, installerTestEnvironmentID, dataDir, "")
	runner := filepath.Join(work, "run.sh")
	if err := os.WriteFile(runner, []byte(unixRunner), 0o600); err != nil {
		t.Fatal(err)
	}
	job := exec.Command("bash", runner, work, filepath.Join(work, "install.sh"), dataDir, installerTestEnvironmentID, "2.0.0", "120")
	if err := job.Start(); err != nil {
		t.Fatal(err)
	}
	stopped := false
	stop := func() {
		if !stopped {
			stopped = true
			_ = job.Process.Kill()
			_ = job.Wait()
		}
	}
	defer stop()
	deadline := time.Now().Add(5 * time.Second)
	for {
		if body, err := os.ReadFile(filepath.Join(work, "ready")); err == nil && string(body) == strconv.Itoa(job.Process.Pid)+"\n" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("runner did not publish its process")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if err := CleanupJobDirectories(temp, installerTestEnvironmentID, dataDir); err != nil {
		t.Fatal(err)
	}
	requireJobDirectory(t, work, true)
	stop()
	if err := CleanupJobDirectories(temp, installerTestEnvironmentID, dataDir); err != nil {
		t.Fatal(err)
	}
	requireJobDirectory(t, work, false)
}
