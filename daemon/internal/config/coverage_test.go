package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

// Covers path-list and control-character validation used by snapshot and LSP checks.
func TestConfigValidationHelpers(t *testing.T) {
	if validStringList(nil, true) || !validStringList(nil, false) || !validStringList([]string{"a", "b"}, true) || validStringList([]string{" "}, false) || validStringList([]string{"bad\x00value"}, false) {
		t.Fatal("string-list validation returned an unexpected result")
	}
	for _, path := range []string{"a/b", "README.md"} {
		if !validRelativePath(path) {
			t.Fatalf("valid relative path %q rejected", path)
		}
	}
	for _, path := range []string{"", ".", "..", "a/../b", "a//b", `/absolute`, `a\\b`, "a:b", "a\x00b"} {
		if validRelativePath(path) {
			t.Fatalf("invalid relative path %q accepted", path)
		}
	}
	if hasControl("safe") || !hasControl("line\u2028break") {
		t.Fatal("control-character validation returned an unexpected result")
	}
}

// Exercise executable path validation and Bash resolution branches.
func TestResolveExecutableBranches(t *testing.T) {
	resolved, err := ResolveExecutable(os.Args[0])
	if err != nil || !filepath.IsAbs(resolved) {
		t.Fatalf("test executable resolution = %q, %v", resolved, err)
	}
	for _, value := range []string{"", filepath.Join(t.TempDir(), "missing")} {
		if _, err := ResolveExecutable(value); err == nil {
			t.Fatalf("resolved invalid executable %q", value)
		}
	}
	if _, err := ResolveExecutable(t.TempDir()); err == nil {
		t.Fatal("accepted a directory as an executable")
	}
	if runtime.GOOS != "windows" {
		path := filepath.Join(t.TempDir(), "not-executable")
		if err := os.WriteFile(path, []byte("data"), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := ResolveExecutable(path); err == nil {
			t.Fatal("accepted a non-executable file")
		}
	}
	testExecutable := os.Args[0]
	if resolved, err := ResolveBash(&testExecutable); err != nil || resolved == "" {
		t.Fatalf("ResolveBash(test executable) = %q, %v", resolved, err)
	}
	invalidBash := filepath.Join(t.TempDir(), "missing-bash")
	if _, err := ResolveBash(&invalidBash); err == nil {
		t.Fatal("resolved a missing configured Bash executable")
	}
}

// Cached settings are applied over the current distribution and need no token sidecar.
func TestLoadConfigurationCacheOptionalFieldsAndDistribution(t *testing.T) {
	bash := writeExecutableFixture(t, "bash")
	pathJSON, _ := json.Marshal(bash)
	document := `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"9","configuration":{"bashExecutable":` + string(pathJSON) + `,"proxyUrl":"http://proxy.example:8080","lsp":{"servers":[{"id":"go","command":["gopls"],"extensions":[".go"],"rootMarkers":["go.mod"],"firstMatchMarkers":["go.work"]}]}}}`
	got, err := loadTestCard(t, document)
	if err != nil {
		t.Fatal(err)
	}
	if got.ConfigVersion != 9 || got.ProxyURL == nil || *got.ProxyURL != "http://proxy.example:8080" || got.BashExecutable == nil || *got.BashExecutable != bash || len(got.LSP) != 1 || got.LSP[0].FirstMatchMarkers[0] != "go.work" {
		t.Fatalf("optional config fields = %+v", got)
	}
	if got.DistributionDir == "" {
		t.Fatal("distribution directory was not retained")
	}
}

// Rejects an oversized private snapshot before parsing it.
func TestLoadConfigurationCacheRejectsOversizedConfig(t *testing.T) {
	dataDir := privateCardData(t)
	origin, key := "https://studio.example", "card-key"
	path := writeRawCardCache(t, dataDir, origin, key, "")
	if err := os.Truncate(path, maxConfigBytes+1); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadCardConfig(dataDir, t.TempDir(), cardConfigTestEnvironmentID, origin, key); err == nil || err.Error() != "configuration cache is invalid" {
		t.Fatalf("load oversized configuration: %v; want invalid cache diagnostic", err)
	}
}
