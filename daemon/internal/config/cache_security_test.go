package config

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"syscall"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/native"
)

// The card loader must not follow a symlink to externally controlled configuration.
func TestLoadCardConfigRejectsSymlinkCache(t *testing.T) {
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, publicKey := "https://studio.example", "card-key"
	base, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	targetDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(targetDir); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(targetDir, "target.json")
	if err := native.WritePrivateFile(target, []byte(`{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{}}`)); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, base.ConfigPath); err != nil {
		const privilegeNotHeld = syscall.Errno(1314) // Windows ERROR_PRIVILEGE_NOT_HELD.
		if runtime.GOOS == "windows" && (errors.Is(err, os.ErrPermission) || errors.Is(err, privilegeNotHeld)) {
			t.Skipf("symlink creation requires additional privileges: %v", err)
		}
		t.Fatal(err)
	}
	if _, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey); err == nil || err.Error() != "cannot inspect configuration cache" {
		t.Fatalf("load cache symlink: %v; want cache inspection failure", err)
	}
}

// POSIX configuration cache files must have exactly owner-only read/write permissions.
func TestLoadCardConfigRejectsIncorrectCachePermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ACLs are not represented by portable mode bits")
	}
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, publicKey := "https://studio.example", "card-key"
	base, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	proxy := "http://proxy.example:8080"
	encoded, err := EncodeConfigurationCache(cardConfigTestEnvironmentID, 0, foundationTestConfiguration(nil, &proxy))
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(base.ConfigPath, encoded); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(base.ConfigPath, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey); err == nil || err.Error() != "cannot inspect configuration cache" {
		t.Fatalf("load non-private cache: %v; want cache inspection failure", err)
	}
}
