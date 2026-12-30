package config

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"syscall"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// The card loader must not follow a symlink to externally controlled configuration.
func TestLoadCardConfigFallsBackFromSymlinkCache(t *testing.T) {
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, publicKey := "https://studio.example", "card-key"
	base, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, testDeploymentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	targetDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(targetDir); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(targetDir, "target.json")
	if err := native.WritePrivateFile(target, []byte(`{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{}}`)); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, base.ConfigPath); err != nil {
		const privilegeNotHeld = syscall.Errno(1314) // Windows ERROR_PRIVILEGE_NOT_HELD.
		if runtime.GOOS == "windows" && (errors.Is(err, os.ErrPermission) || errors.Is(err, privilegeNotHeld)) {
			t.Skipf("symlink creation requires additional privileges: %v", err)
		}
		t.Fatal(err)
	}
	got, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, testDeploymentID, origin, publicKey)
	if err != nil || got.ConfigVersion != -1 {
		t.Fatalf("symlink cache did not fall back to fresh configuration: %+v, %v", got, err)
	}
}

// POSIX configuration cache files must have exactly owner-only read/write permissions.
func TestLoadCardConfigFallsBackFromIncorrectCachePermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ACLs are not represented by portable mode bits")
	}
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, publicKey := "https://studio.example", "card-key"
	base, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, testDeploymentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	proxy := "http://proxy.example:8080"
	encoded, err := EncodeConfigurationCache(cardConfigTestEnvironmentID, testDeploymentID, 0, foundationTestConfiguration(nil, &proxy))
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(base.ConfigPath, encoded); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(base.ConfigPath, 0644); err != nil {
		t.Fatal(err)
	}
	got, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, testDeploymentID, origin, publicKey)
	if err != nil || got.ConfigVersion != -1 {
		t.Fatalf("non-private cache did not fall back to fresh configuration: %+v, %v", got, err)
	}
}
