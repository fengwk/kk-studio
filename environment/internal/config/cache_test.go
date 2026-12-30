package config

import (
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
	got, err := EncodeConfigurationCache(cardConfigTestEnvironmentID, testDeploymentID, 9, input)
	if err != nil {
		t.Fatal(err)
	}
	want := `{"environmentId":"9007199254740993","deploymentId":"123e4567-e89b-42d3-a456-426614174000","version":"9","configuration":{"bashExecutable":"/bin/bash","proxyUrl":"http://proxy.example:8080"}}`
	if string(got) != want {
		t.Fatalf("encoded cache = %s, want %s", got, want)
	}
}
