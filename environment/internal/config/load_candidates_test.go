package config

import (
	"encoding/json"
	"path/filepath"
	"testing"
)

// A cached foundation snapshot may retain an unavailable Bash choice for the next online restart.
func TestLoadConfigurationCacheOptionalBashAndProxy(t *testing.T) {
	t.Setenv("PATH", t.TempDir())
	configured := filepath.Join(t.TempDir(), "missing-bash")
	bashJSON, _ := json.Marshal(configured)
	proxy := "http://proxy.example:8080"
	proxyJSON, _ := json.Marshal(proxy)
	document := `{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"bashExecutable":` + string(bashJSON) + `,"proxyUrl":` + string(proxyJSON) + `}}`
	got, err := loadTestFoundationCache(t, document)
	if err != nil {
		t.Fatal(err)
	}
	if got.BashExecutable != nil || got.BashExecutableSetting == nil || *got.BashExecutableSetting != configured {
		t.Fatalf("cached Bash executable/setting = %v / %v", got.BashExecutable, got.BashExecutableSetting)
	}
	if got.ProxyURL == nil || *got.ProxyURL != proxy {
		t.Fatalf("cached proxy setting = %v", got.ProxyURL)
	}
	if got.ConfigVersion != 0 {
		t.Fatalf("cached version = %d, want 0", got.ConfigVersion)
	}
}
