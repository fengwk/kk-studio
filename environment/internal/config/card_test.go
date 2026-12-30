package config

import (
	"bytes"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

const cardConfigTestEnvironmentID int64 = 9007199254740993
const testDeploymentID = "123e4567-e89b-42d3-a456-426614174000"

func TestLoadCardConfigUsesOnlyCardAndDistribution(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, "https://studio.example", "key")
	if err != nil {
		t.Fatal(err)
	}
	if got.EnvironmentID != cardConfigTestEnvironmentID || got.ConfigVersion != -1 || got.DataDir != dataDir || got.DistributionDir != distribution {
		t.Fatalf("card foundation configuration = %+v", got)
	}
	entries, err := os.ReadDir(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 0 {
		t.Fatalf("card loading created configuration side effects: %v", entries)
	}
}

func TestLoadCardConfigResolvesDistributionFromExecutable(t *testing.T) {
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	executable, err = filepath.EvalSymlinks(executable)
	if err != nil {
		t.Fatal(err)
	}
	got, err := LoadCardConfig(t.TempDir(), "", cardConfigTestEnvironmentID, testDeploymentID, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if got.DistributionDir != filepath.Dir(executable) {
		t.Fatalf("resolved distribution = %q, want %q", got.DistributionDir, filepath.Dir(executable))
	}
}

func TestFoundationConfigurationCacheRoundTripAndOriginIsolation(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, key := "https://studio.example", "public-key"
	initial, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	proxy := "http://proxy.example:8080"
	foundation := &protocol.DaemonConfiguration{BashExecutable: initial.BashExecutable, ProxyUrl: &proxy}
	encoded, err := EncodeConfigurationCache(cardConfigTestEnvironmentID, testDeploymentID, 9, foundation)
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(initial.ConfigPath, encoded); err != nil {
		t.Fatal(err)
	}
	loaded, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	if loaded.ConfigVersion != 9 || loaded.ProxyURL == nil || *loaded.ProxyURL != proxy {
		t.Fatalf("loaded foundation cache = %+v", loaded)
	}
	otherIssuer, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, "different-key")
	if err != nil {
		t.Fatal(err)
	}
	if otherIssuer.ConfigVersion != -1 || otherIssuer.ProxyURL != nil {
		t.Fatalf("cache crossed issuer boundary: %+v", otherIssuer)
	}
}

func TestLoadCardConfigFallsBackFromInvalidPrivateCache(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, key := "https://studio.example", "key"
	base, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(base.ConfigPath, []byte("{broken")); err != nil {
		t.Fatal(err)
	}
	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil || got.ConfigVersion != -1 || got.ProxyURL != nil || got.BashExecutableSetting != nil {
		t.Fatalf("invalid cache did not fall back to fresh configuration: %+v, %v", got, err)
	}
}

func TestLoadCardConfigWarnsOnceWithoutCacheContents(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	const origin, key = "https://studio.example/private-token", "private-key"
	initial, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	const secret = "cache-secret-value"
	if err := native.WritePrivateFile(initial.ConfigPath, []byte(secret)); err != nil {
		t.Fatal(err)
	}
	var output bytes.Buffer
	previous := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&output, nil)))
	defer slog.SetDefault(previous)
	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil || got.ConfigVersion != -1 {
		t.Fatalf("invalid cache did not fall back: %+v, %v", got, err)
	}
	log := output.String()
	if strings.Count(log, "ignoring invalid configuration cache and starting with fresh configuration") != 1 || !strings.Contains(log, filepath.Base(initial.ConfigPath)) {
		t.Fatalf("cache warning is missing its explicit message or file name: %q", log)
	}
	for _, sensitive := range []string{origin, key, secret} {
		if strings.Contains(log, sensitive) {
			t.Fatal("cache warning included sensitive input")
		}
	}
}

func TestFoundationConfigurationCacheValidation(t *testing.T) {
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	base, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, "https://studio.example", "key")
	if err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		name, contents, want string
	}{
		{"wrong environment", `{"environmentId":"323e4567-e89b-42d3-a456-426614174003","version":"0","configuration":{}}`, "configuration cache belongs to a different environment"},
		{"noncanonical version", fmt.Sprintf(`{"environmentId":"%d","deploymentId":%q,"version":"01","configuration":{}}`, cardConfigTestEnvironmentID, testDeploymentID), "configuration cache version is invalid"},
		{"unknown cache member", fmt.Sprintf(`{"environmentId":"%d","deploymentId":%q,"version":"0","configuration":{},"extra":true}`, cardConfigTestEnvironmentID, testDeploymentID), "configuration cache is invalid"},
		{"capability data", fmt.Sprintf(`{"environmentId":"%d","deploymentId":%q,"version":"0","configuration":{"lsp":{}}}`, cardConfigTestEnvironmentID, testDeploymentID), "cached configuration snapshot is invalid"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if err := native.WritePrivateFile(base.ConfigPath, []byte(tc.contents)); err != nil {
				t.Fatal(err)
			}
			if _, err := loadConfigurationCache(base); err == nil || err.Error() != tc.want {
				t.Fatalf("cache diagnostic = %v, want %q", err, tc.want)
			}
		})
	}
}

func TestLoadCardConfigRejectsWrongPermissions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ACLs are not represented by POSIX mode bits")
	}
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, key := "https://studio.example", "key"
	base, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(base.ConfigPath, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(base.ConfigPath, 0644); err != nil {
		t.Fatal(err)
	}
	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil || got.ConfigVersion != -1 {
		t.Fatalf("untrusted cache did not fall back to fresh configuration: %+v, %v", got, err)
	}
}

func TestLoadCardConfigRejectsMissingDistribution(t *testing.T) {
	if _, err := LoadCardConfig(t.TempDir(), filepath.Join(t.TempDir(), "missing"), cardConfigTestEnvironmentID, testDeploymentID, "", ""); err == nil {
		t.Fatal("accepted a missing distribution")
	}
}
