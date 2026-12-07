package config

import (
	"crypto/sha256"
	"fmt"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

const cardConfigTestEnvironmentID = "123e4567-e89b-42d3-a456-426614174000"

func privateCardData(t *testing.T) string {
	t.Helper()
	path := t.TempDir()
	if err := native.EnsurePrivateDirectory(path); err != nil {
		t.Fatal(err)
	}
	return path
}

func cardCachePath(dataDir, origin, publicKey string) string {
	issuer := sha256.Sum256([]byte(origin + "\x00" + publicKey))
	return filepath.Join(dataDir, fmt.Sprintf("configuration-%x.json", issuer))
}

func writeCardConfiguration(t *testing.T, dataDir, origin, publicKey string, version int64, configuration *protocol.DaemonConfiguration) {
	t.Helper()
	cached, err := EncodeConfigurationCache(cardConfigTestEnvironmentID, version, configuration)
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(cardCachePath(dataDir, origin, publicKey), cached); err != nil {
		t.Fatal(err)
	}
}

func cardTestConfiguration() *protocol.DaemonConfiguration {
	return &protocol.DaemonConfiguration{Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{
		{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}},
	}}}
}

// A new card starts with its identity and local resource paths, without inherited Studio settings.
func TestLoadCardConfigFreshCard(t *testing.T) {
	dataDir := privateCardData(t)
	distribution := t.TempDir()
	origin, publicKey := "https://studio.example", "card-key"

	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	if got.EnvironmentID != cardConfigTestEnvironmentID || got.ConfigVersion != -1 || got.DataDir != dataDir || got.ConfigPath != cardCachePath(dataDir, origin, publicKey) {
		t.Fatalf("fresh card identity/cache paths = %+v", got)
	}
	if got.DistributionDir != distribution || len(got.LSP) != 0 {
		t.Fatalf("fresh card settings/resource directory = %+v", got)
	}
}

// The same issuer reuses its applied snapshot while the current distribution remains authoritative.
func TestLoadCardConfigReusesIssuerCacheAndRetainsDistribution(t *testing.T) {
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	writeCardConfiguration(t, dataDir, origin, publicKey, 7, cardTestConfiguration())
	distribution := t.TempDir()

	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	if got.ConfigVersion != 7 || len(got.LSP) != 1 || got.LSP[0].ID != "go" {
		t.Fatalf("issuer cache was not reused: %+v", got)
	}
	if got.ConfigPath != cardCachePath(dataDir, origin, publicKey) || got.DataDir != dataDir || got.DistributionDir != distribution {
		t.Fatalf("local cache/resource paths were not retained: %+v", got)
	}
}

// Neither a changed Studio origin nor a changed card key may activate another issuer's settings.
func TestLoadCardConfigDoesNotReuseAnotherIssuerCache(t *testing.T) {
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	writeCardConfiguration(t, dataDir, origin, publicKey, 7, cardTestConfiguration())

	for _, test := range []struct {
		name      string
		origin    string
		publicKey string
	}{
		{name: "origin", origin: "https://other.example", publicKey: publicKey},
		{name: "key", origin: origin, publicKey: "other-key"},
	} {
		t.Run(test.name, func(t *testing.T) {
			distribution := t.TempDir()
			got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, test.origin, test.publicKey)
			if err != nil {
				t.Fatal(err)
			}
			if got.ConfigVersion != -1 || len(got.LSP) != 0 {
				t.Fatalf("another issuer's settings were reused: %+v", got)
			}
			if got.ConfigPath != cardCachePath(dataDir, test.origin, test.publicKey) || got.DistributionDir != distribution {
				t.Fatalf("fresh issuer paths = %+v", got)
			}
		})
	}
}

// The retired settings filename is ignored instead of being interpreted as an applied snapshot.
func TestLoadCardConfigIgnoresLegacyCacheFilename(t *testing.T) {
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	issuer := sha256.Sum256([]byte(origin + "\x00" + publicKey))
	legacyPath := filepath.Join(dataDir, fmt.Sprintf("settings-%x.json", issuer))
	legacy, err := EncodeConfigurationCache(cardConfigTestEnvironmentID, 8, cardTestConfiguration())
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(legacyPath, legacy); err != nil {
		t.Fatal(err)
	}

	got, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	if got.ConfigVersion != -1 || len(got.LSP) != 0 {
		t.Fatalf("legacy cache filename was activated: %+v", got)
	}
}
