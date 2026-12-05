package config

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

// The private cache parser must not follow symlinks to externally controlled configuration.
func TestLoadDaemonCacheRejectsSymlink(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("creating a Windows symlink may require elevated privileges")
	}
	target := writeConfigFixture(t, `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","daemonConfig":{"studioUrl":"https://studio.example"}}`)
	link := filepath.Join(t.TempDir(), "cache.json")
	if err := os.Symlink(target, link); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadDaemonCache(link); err == nil {
		t.Fatal("accepted a symlink as a private cache")
	}
}

// POSIX cache files must have exactly owner-only read/write permissions.
func TestLoadDaemonCacheRejectsIncorrectPermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ACLs are not represented by portable mode bits")
	}
	path := writeConfigFixture(t, `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","daemonConfig":{"studioUrl":"https://studio.example"}}`)
	if err := os.Chmod(path, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadDaemonCache(path); err == nil {
		t.Fatal("accepted a cache readable by other users")
	}
}
