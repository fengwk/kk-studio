package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

func loadTestFoundationCache(t *testing.T, document string) (DaemonConfig, error) {
	t.Helper()
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, key := "https://studio.example", "card-key"
	base, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, testDeploymentID, origin, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := native.WritePrivateFile(base.ConfigPath, []byte(document)); err != nil {
		t.Fatal(err)
	}
	return loadConfigurationCache(base)
}

// A cached foundation snapshot restores its settings without replacing daemon-local paths.
func TestLoadConfigurationCacheRestoresFoundationSnapshot(t *testing.T) {
	bash := "/configured/bash"
	proxy := "HTTP://proxy.example:8080"
	bashJSON, _ := json.Marshal(bash)
	proxyJSON, _ := json.Marshal(proxy)
	document := `{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"4","configuration":{"bashExecutable":` + string(bashJSON) + `,"proxyUrl":` + string(proxyJSON) + `}}`
	got, err := loadTestFoundationCache(t, document)
	if err != nil {
		t.Fatal(err)
	}
	if got.ConfigVersion != 4 || got.BashExecutable != nil || got.BashExecutableSetting == nil || *got.BashExecutableSetting != bash {
		t.Fatalf("cached foundation version/Bash setting = %+v", got)
	}
	if got.ProxyURL == nil || *got.ProxyURL != "http://proxy.example:8080" {
		t.Fatalf("cached proxy setting = %v", got.ProxyURL)
	}
}

// Cache loading validates and applies configuration without creating daemon runtime resources.
func TestLoadConfigurationCacheIsReadOnly(t *testing.T) {
	got, err := loadTestFoundationCache(t, `{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"proxyUrl":"http://proxy.example:8080"}}`)
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"daemon.lock", "daemon.token"} {
		if _, err := os.Stat(filepath.Join(got.DataDir, name)); !os.IsNotExist(err) {
			t.Fatalf("cache loading created %s (stat error %v)", name, err)
		}
	}
}

// Invalid envelopes and foundation snapshots are rejected before they become applied state.
func TestLoadConfigurationCacheRejectsInvalidDocuments(t *testing.T) {
	base := `{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"proxyUrl":"http://proxy.example:8080"}}`
	const (
		invalidCache     = "configuration cache is invalid"
		wrongEnvironment = "configuration cache belongs to a different environment"
		invalidSnapshot  = "cached configuration snapshot is invalid"
	)
	cases := []struct{ name, document, want string }{
		{"non-object envelope", `[]`, invalidCache},
		{"non-canonical version", strings.Replace(base, `"version":"0"`, `"version":"01"`, 1), "configuration cache version is invalid"},
		{"invalid environment", strings.Replace(base, `"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000"`, `"environmentId":"INVALID"`, 1), wrongEnvironment},
		{"different environment", strings.Replace(base, `"9007199254740993"`, `"9007199254740994"`, 1), wrongEnvironment},
		{"different deployment", strings.Replace(base, testDeploymentID, "123e4567-e89b-42d3-a456-426614174001", 1), wrongEnvironment},
		{"noncanonical environment", strings.Replace(base, `"9007199254740993"`, `"09007199254740993"`, 1), wrongEnvironment},
		{"missing configuration", strings.Replace(base, `,"configuration":{"proxyUrl":"http://proxy.example:8080"}`, "", 1), invalidSnapshot},
		{"unknown envelope member", strings.TrimSuffix(base, `}`) + `,"extra":true}`, invalidCache},
		{"duplicate environment", strings.Replace(base, `"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000",`, `"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000",`, 1), invalidCache},
		{"invalid proxy snapshot", strings.Replace(base, `http://proxy.example:8080`, `https://proxy.example:8080`, 1), "proxyUrl is invalid"},
		{"unknown snapshot member", strings.Replace(base, `"proxyUrl":"http://proxy.example:8080"`, `"unexpected":true`, 1), invalidSnapshot},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := loadTestFoundationCache(t, tc.document); err == nil || err.Error() != tc.want {
				t.Fatalf("load invalid foundation cache: %v; want %q", err, tc.want)
			}
		})
	}
}

// Diagnostics for cache identity failures do not echo untrusted identifiers.
func TestLoadConfigurationCacheDiagnosticDoesNotEchoSecret(t *testing.T) {
	_, err := loadTestFoundationCache(t, `{"environmentId":"secret-url-token","version":"0","configuration":{}}`)
	if err == nil || err.Error() != "configuration cache belongs to a different environment" {
		t.Fatalf("diagnostic for invalid environment identifier = %v", err)
	}
	if strings.Contains(err.Error(), "secret-url-token") {
		t.Fatalf("cache diagnostic echoed untrusted value: %v", err)
	}
}
