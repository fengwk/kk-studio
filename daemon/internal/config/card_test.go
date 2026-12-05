package config

import (
	"crypto/sha256"
	"fmt"
	"path/filepath"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/native"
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
	return filepath.Join(dataDir, fmt.Sprintf("settings-%x.json", issuer))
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
	if got.StudioURL != origin || got.DistributionDir != distribution || len(got.LSP) != 0 {
		t.Fatalf("fresh card settings/resource directory = %+v", got)
	}
}

// The same issuer reuses its applied cache while the current distribution remains authoritative.
func TestLoadCardConfigReusesIssuerCacheAndRetainsDistribution(t *testing.T) {
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	cachePath := cardCachePath(dataDir, origin, publicKey)
	cached, err := SerializeDaemonCache(DaemonConfig{
		EnvironmentID: cardConfigTestEnvironmentID, ConfigVersion: 7, StudioURL: "https://applied.example",
		LSP: []LSPServerConfig{{ID: "go", Command: []string{"gopls"}, Extensions: []string{".go"}}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(cachePath, cached); err != nil {
		t.Fatal(err)
	}
	distribution := t.TempDir()

	got, err := LoadCardConfig(dataDir, distribution, cardConfigTestEnvironmentID, origin, publicKey)
	if err != nil {
		t.Fatal(err)
	}
	if got.ConfigVersion != 7 || got.StudioURL != "https://applied.example" || len(got.LSP) != 1 || got.LSP[0].ID != "go" {
		t.Fatalf("issuer cache was not reused: %+v", got)
	}
	if got.ConfigPath != cachePath || got.DataDir != dataDir || got.DistributionDir != distribution {
		t.Fatalf("local cache/resource paths were not retained: %+v", got)
	}
}

// Neither a changed Studio origin nor a changed card key may activate another issuer's settings.
func TestLoadCardConfigDoesNotReuseAnotherIssuerCache(t *testing.T) {
	dataDir := privateCardData(t)
	origin, publicKey := "https://studio.example", "card-key"
	cached, err := SerializeDaemonCache(DaemonConfig{
		EnvironmentID: cardConfigTestEnvironmentID, ConfigVersion: 7, StudioURL: "https://applied.example",
		LSP: []LSPServerConfig{{ID: "go", Command: []string{"gopls"}, Extensions: []string{".go"}}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(cardCachePath(dataDir, origin, publicKey), cached); err != nil {
		t.Fatal(err)
	}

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
			if got.ConfigVersion != -1 || got.StudioURL != test.origin || len(got.LSP) != 0 {
				t.Fatalf("another issuer's settings were reused: %+v", got)
			}
			if got.ConfigPath != cardCachePath(dataDir, test.origin, test.publicKey) || got.DistributionDir != distribution {
				t.Fatalf("fresh issuer paths = %+v", got)
			}
		})
	}
}
