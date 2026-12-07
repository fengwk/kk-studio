package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/native"
)

func writeRawCardCache(t *testing.T, dataDir, origin, publicKey, document string) string {
	t.Helper()
	path := cardCachePath(dataDir, origin, publicKey)
	if err := os.WriteFile(path, []byte(document), 0600); err != nil {
		t.Fatal(err)
	}
	return path
}

func loadTestCard(t *testing.T, document string) (DaemonConfig, error) {
	t.Helper()
	dataDir := t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	origin, key := "https://studio.example", "card-key"
	writeRawCardCache(t, dataDir, origin, key, document)
	return LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, key)
}

// Loads a canonical snapshot and preserves declaration order and normalized LSP rules.
func TestLoadConfigurationCachePreservesOrderedDeclarations(t *testing.T) {
	document := `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"4","configuration":{"lsp":{"servers":[{"id":"ts","command":["tsls"],"extensions":[" .TS "],"rootMarkers":[" package.json "],"firstMatchMarkers":[]},{"id":"go","command":["gopls","serve"],"extensions":[".go"],"rootMarkers":[],"firstMatchMarkers":[]}]}}}`
	got, err := loadTestCard(t, document)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.LSP) != 2 || got.LSP[0].ID != "ts" || got.LSP[1].ID != "go" {
		t.Fatalf("LSP declaration order was not preserved: %+v", got.LSP)
	}
	if got.LSP[0].Extensions[0] != ".ts" || got.LSP[0].RootMarkers[0] != "package.json" {
		t.Fatalf("LSP list normalization failed: %+v", got.LSP[0])
	}
}

// The cached Bash setting remains available even when it cannot be resolved during startup.
func TestLoadConfigurationCacheAllowsUnavailableBash(t *testing.T) {
	t.Setenv("PATH", t.TempDir())
	configured := filepath.Join(t.TempDir(), "missing-bash")
	document := `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"bashExecutable":"` + configured + `"}}`
	got, err := loadTestCard(t, document)
	if err != nil {
		t.Fatal(err)
	}
	if got.BashExecutable != nil || got.BashExecutableSetting == nil || *got.BashExecutableSetting != configured {
		t.Fatalf("cached Bash configuration = executable %v setting %v", got.BashExecutable, got.BashExecutableSetting)
	}
}

// Cache loading validates without creating local runtime resources.
func TestLoadConfigurationCacheIsReadOnly(t *testing.T) {
	got, err := loadTestCard(t, `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"lsp":{"servers":[{"id":"x","command":["x"],"extensions":[".x"]}]}}}`)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(got.DataDir, "daemon.lock")); !os.IsNotExist(err) {
		t.Fatal("cache loading created daemon.lock")
	}
}

// Rejects duplicate envelope keys and malformed or obsolete snapshot shapes.
func TestLoadConfigurationCacheRejectsInvalidDocuments(t *testing.T) {
	base := `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"lsp":{"servers":[{"id":"x","command":["x"],"extensions":[".x"]}]}}}`
	cases := []string{
		`[]`,
		strings.Replace(base, `"version":"0"`, `"version":"01"`, 1),
		strings.Replace(base, `"environmentId":"123e4567-e89b-42d3-a456-426614174000"`, `"environmentId":"INVALID"`, 1),
		strings.Replace(base, `"environmentId":"123e4567-e89b-42d3-a456-426614174000"`, `"environmentId":"123e4567-e89b-42d3-a456-426614174001"`, 1),
		strings.Replace(base, `"configuration":`, `"daemonConfig":`, 1),
		strings.Replace(base, `"environmentId":"123e4567-e89b-42d3-a456-426614174000",`, `"environmentId":"123e4567-e89b-42d3-a456-426614174000","environmentId":"123e4567-e89b-42d3-a456-426614174000",`, 1),
		strings.Replace(base, `"servers":[`, `"servers":{`, 1),
		strings.Replace(base, `"command":["x"]`, `"command":"x"`, 1),
		strings.Replace(base, `"extensions":[".x"]`, `"extensions":["x"]`, 1),
		strings.Replace(base, `"extensions":[".x"]`, `"extensions":null`, 1),
	}
	for index, document := range cases {
		if _, err := loadTestCard(t, document); err == nil {
			t.Errorf("case %d accepted invalid configuration cache", index)
		}
	}
}

// Configuration diagnostics must not echo environment identifiers or configuration values.
func TestLoadConfigurationCacheDiagnosticDoesNotEchoSecret(t *testing.T) {
	_, err := loadTestCard(t, `{"environmentId":"secret-url-token","version":"0","configuration":{}}`)
	if err == nil || strings.Contains(err.Error(), "secret-url-token") {
		t.Fatalf("unsafe diagnostic: %v", err)
	}
}

// A configuration cache remains independent of a sibling credential sidecar.
func TestLoadConfigurationCacheDoesNotRequireTokenSidecar(t *testing.T) {
	got, err := loadTestCard(t, `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"lsp":{"servers":[{"id":"x","command":["x"],"extensions":[".x"]}]}}}`)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(got.DataDir, "daemon.token")); !os.IsNotExist(err) {
		t.Fatalf("fixture unexpectedly has a token sidecar: %v", err)
	}
}
