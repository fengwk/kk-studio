package config

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/daemon/internal/native"
)

// LoadCardConfig starts from the card identity and distribution, then reads only the
// configuration previously applied by this Studio. A fresh card has no settings cache.
func LoadCardConfig(dataDir, distribution, id, origin, publicKey string) (DaemonConfig, error) {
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
	// Rebinding to a different origin or key must not activate that old Studio's LSP settings.
	issuer := sha256.Sum256([]byte(origin + "\x00" + publicKey))
	cache := filepath.Join(dataDir, fmt.Sprintf("settings-%x.json", issuer))
	if err := native.VerifyPrivateFile(cache); err == nil {
		applied, err := LoadDaemonCache(cache)
		if err != nil {
			return DaemonConfig{}, err
		}
		if applied.EnvironmentID != id {
			return DaemonConfig{}, errors.New("settings cache belongs to a different environment")
		}
		applied.DistributionDir = distribution
		return applied, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return DaemonConfig{}, errors.New("cannot inspect settings cache")
	}
	// No Studio snapshot has been applied; the first valid Studio version may be zero.
	initial := DaemonConfig{EnvironmentID: id, ConfigVersion: -1, DataDir: dataDir, ConfigPath: cache, DistributionDir: distribution,
		StudioURL: origin, GatewayURL: gatewayURL(origin)}
	if bash, err := ResolveBash(nil); err == nil {
		initial.BashExecutable = &bash
	}
	return initial, nil
}
