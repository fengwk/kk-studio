package config

import (
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestBuildEnvironmentConfigAppliesFoundationFieldsOnly(t *testing.T) {
	bash := "/bin/bash"
	proxy := "HTTP://proxy.example:8080"
	base := DaemonConfig{EnvironmentID: "env", DataDir: "/data", DistributionDir: "/opt/daemon"}
	got, err := BuildEnvironmentConfig(base, 17, &protocol.DaemonConfiguration{BashExecutable: &bash, ProxyUrl: &proxy})
	if err != nil {
		t.Fatal(err)
	}
	if got.EnvironmentID != base.EnvironmentID || got.DataDir != base.DataDir || got.DistributionDir != base.DistributionDir || got.ConfigVersion != 17 {
		t.Fatalf("foundation identity changed: %+v", got)
	}
	if got.BashExecutableSetting == nil || *got.BashExecutableSetting != bash || got.ProxyURL == nil || *got.ProxyURL != "http://proxy.example:8080" {
		t.Fatalf("foundation fields were not normalized: %+v", got)
	}
	wire := got.ProtocolConfiguration()
	if wire.GetBashExecutable() != bash || wire.GetProxyUrl() != "http://proxy.example:8080" {
		t.Fatalf("foundation protocol configuration = %+v", wire)
	}
}

func TestBuildEnvironmentConfigRejectsInvalidFoundationFields(t *testing.T) {
	proxy := "https://proxy.example:8080"
	badBash := "  "
	for _, tc := range []struct {
		name  string
		input *protocol.DaemonConfiguration
		field string
	}{
		{"proxy", &protocol.DaemonConfiguration{ProxyUrl: &proxy}, "proxyUrl"},
		{"bash", &protocol.DaemonConfiguration{BashExecutable: &badBash}, "bashExecutable"},
		{"retired platform LSP field", func() *protocol.DaemonConfiguration {
			c := &protocol.DaemonConfiguration{}
			c.ProtoReflect().SetUnknown([]byte{0x1a, 0x00})
			return c
		}(), "config"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, err := BuildEnvironmentConfig(DaemonConfig{}, 1, tc.input)
			if err == nil || configurationFieldForTest(err) != tc.field {
				t.Fatalf("invalid foundation config error = %v; want field %q", err, tc.field)
			}
		})
	}
}

func configurationFieldForTest(err error) string {
	if validation, ok := err.(*EnvironmentConfigError); ok {
		return validation.Field
	}
	return ""
}
