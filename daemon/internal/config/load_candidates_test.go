package config

import (
	"encoding/json"
	"path/filepath"
	"testing"
)

// A cached snapshot may omit optional LSP while retaining an unresolved Bash setting for later online checks.
func TestLoadConfigurationCacheOptionalLSPAndUnavailableBash(t *testing.T) {
	t.Setenv("PATH", t.TempDir())
	configured := filepath.Join(t.TempDir(), "missing-bash")
	pathJSON, _ := json.Marshal(configured)
	document := `{"environmentId":"123e4567-e89b-42d3-a456-426614174000","version":"0","configuration":{"bashExecutable":` + string(pathJSON) + `}}`
	got, err := loadTestCard(t, document)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.LSP) != 0 || got.BashExecutable != nil || got.BashExecutableSetting == nil || *got.BashExecutableSetting != configured {
		t.Fatalf("cached optional configuration = %+v", got)
	}
}
