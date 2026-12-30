package config

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// LoadCardConfig starts from the card identity, loads its private foundation cache and resolves the
// distribution. Capability configuration is never loaded from disk.
func LoadCardConfig(dataDir, distribution string, id int64, deploymentID, origin, publicKey string) (DaemonConfig, error) {
	if id <= 0 || !uuid.Canonical(deploymentID) {
		return DaemonConfig{}, errors.New("invalid card scope")
	}
	if distribution == "" {
		executable, err := os.Executable()
		if err != nil {
			return DaemonConfig{}, errors.New("cannot locate kk-cli")
		}
		executable, err = filepath.EvalSymlinks(executable)
		if err != nil {
			return DaemonConfig{}, errors.New("cannot resolve kk-cli location")
		}
		distribution = filepath.Dir(executable)
	}
	if info, err := os.Stat(distribution); err != nil || !info.IsDir() {
		return DaemonConfig{}, errors.New("runtime directory is unavailable")
	}
	issuer := sha256.Sum256([]byte(origin + "\x00" + publicKey))
	cache := filepath.Join(dataDir, fmt.Sprintf("configuration-%x.json", issuer))
	initial := DaemonConfig{EnvironmentID: id, DeploymentID: deploymentID, ConfigVersion: -1, DataDir: dataDir, ConfigPath: cache, DistributionDir: distribution}
	if err := native.VerifyPrivateFile(cache); err == nil {
		cached, loadErr := loadConfigurationCache(initial)
		if loadErr == nil {
			return cached, nil
		}
		warnIgnoredConfigurationCache(cache)
	} else if !errors.Is(err, os.ErrNotExist) {
		warnIgnoredConfigurationCache(cache)
		initial.SkipConfigCacheWrites = true
	}
	if bash, err := ResolveBash(nil); err == nil {
		initial.BashExecutable = &bash
	}
	return initial, nil
}

func warnIgnoredConfigurationCache(path string) {
	slog.Warn("ignoring invalid configuration cache and starting with fresh configuration", "file", filepath.Base(path))
}
