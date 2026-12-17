package config

import (
	"bytes"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func foundationTestConfiguration(bash, proxy *string) *protocol.DaemonConfiguration {
	return &protocol.DaemonConfiguration{BashExecutable: bash, ProxyUrl: proxy}
}

// Cache serialization stores the protocol snapshot and version in its stable envelope.
func TestEncodeConfigurationCachePreservesFoundationFields(t *testing.T) {
	bash := "/bin/bash"
	proxy := "http://proxy.example:8080"
	input := foundationTestConfiguration(&bash, &proxy)
	got, err := EncodeConfigurationCache("env", 9, input)
	if err != nil {
		t.Fatal(err)
	}
	want := `{"environmentId":"env","version":"9","configuration":{"bashExecutable":"/bin/bash","proxyUrl":"http://proxy.example:8080"}}`
	if string(got) != want {
		t.Fatalf("encoded cache = %s, want %s", got, want)
	}
}

// Cache encoding is limited to the foundation snapshot; removed capability/credential fields cannot persist.
func TestEncodeConfigurationCacheOmitsRemovedSettings(t *testing.T) {
	bash := "/bin/bash"
	proxy := "http://proxy.example:8080"
	got, err := EncodeConfigurationCache("env", 9, foundationTestConfiguration(&bash, &proxy))
	if err != nil {
		t.Fatal(err)
	}
	for _, value := range []string{`"bashExecutable":"/bin/bash"`, `"proxyUrl":"http://proxy.example:8080"`} {
		if !bytes.Contains(got, []byte(value)) {
			t.Errorf("encoded cache lacks %s: %s", value, got)
		}
	}
	for _, removed := range []string{"lsp", "mcpServers", "private"} {
		if bytes.Contains(got, []byte(removed)) {
			t.Fatalf("removed setting %q persisted in foundation cache: %s", removed, got)
		}
	}
}
