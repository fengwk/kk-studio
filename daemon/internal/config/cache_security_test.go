package config

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

// The card loader must not follow a symlink to externally controlled configuration.
func TestLoadCardConfigRejectsSymlinkCache(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("creating a Windows symlink may require elevated privileges")
	}
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	target := filepath.Join(t.TempDir(), "target.json")
	if err := os.WriteFile(target, []byte(`{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{}}`), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, cardCachePath(dataDir, origin, publicKey)); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey); err == nil {
		t.Fatal("accepted a symlink as a private configuration cache")
	}
}

// POSIX configuration cache files must have exactly owner-only read/write permissions.
func TestLoadCardConfigRejectsIncorrectCachePermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ACLs are not represented by portable mode bits")
	}
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	writeCardConfiguration(t, dataDir, origin, publicKey, 0, cardTestConfiguration())
	if err := os.Chmod(cardCachePath(dataDir, origin, publicKey), 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey); err == nil {
		t.Fatal("accepted a configuration cache readable by other users")
	}
}
