package config

import (
	"slices"
	"strconv"
	"strings"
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
		{"unknown field", func() *protocol.DaemonConfiguration {
			c := &protocol.DaemonConfiguration{}
			c.ProtoReflect().SetUnknown([]byte{0x18, 0x01})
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

func TestBuildLSPConfigurationPreservesOrderAndNormalizesRules(t *testing.T) {
	wire := &protocol.LspConfiguration{Servers: []*protocol.LspServer{
		{Id: "typescript", Command: []string{"tsserver", "--stdio"}, Extensions: []string{" .TS "}, RootMarkers: []string{" package.json "}},
		{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, FirstMatchMarkers: []string{`go.work`}},
	}}
	got, err := BuildLSPConfiguration(wire)
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 || got[0].ID != "typescript" || got[1].ID != "go" || got[0].Extensions[0] != ".ts" || got[0].RootMarkers[0] != "package.json" || !slices.Equal(got[0].Command, []string{"tsserver", "--stdio"}) {
		t.Fatalf("built LSP settings = %+v", got)
	}
}

func TestBuildLSPConfigurationSnapshotsRuntimeFields(t *testing.T) {
	wire := &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
		Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"},
		Env: map[string]string{"GOPLS_FEATURE": "enabled"},
	}}}
	got, err := BuildLSPConfiguration(wire)
	if err != nil {
		t.Fatal(err)
	}
	if got[0].Env["GOPLS_FEATURE"] != "enabled" {
		t.Fatalf("runtime fields = %+v", got[0])
	}
	wire.Servers[0].Env["GOPLS_FEATURE"] = "changed"
	if got[0].Env["GOPLS_FEATURE"] != "enabled" {
		t.Fatal("LSP snapshot retained mutable environment map")
	}
}

func TestBuildLSPConfigurationAcceptsEnvironmentAtLimits(t *testing.T) {
	env := map[string]string{
		"_A9":                          strings.Repeat("😀", 2048),
		"_" + strings.Repeat("a", 255): "value",
	}
	for i := 0; i < 62; i++ {
		env["KEY_"+strconv.Itoa(i)] = "value"
	}
	wire := &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
		Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: env,
	}}}
	if _, err := BuildLSPConfiguration(wire); err != nil {
		t.Fatalf("valid environment at its limits was rejected: %v", err)
	}
}

func TestBuildLSPConfigurationRejectsInvalidRuntimeFields(t *testing.T) {
	tooManyEnv := make(map[string]string, 65)
	for i := 0; i < 65; i++ {
		tooManyEnv["KEY_"+strconv.Itoa(i)] = "value"
	}
	for _, tc := range []struct {
		name   string
		server *protocol.LspServer
		field  string
	}{
		{"environment name", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{"BAD=NAME": "value"}}, "lsp.servers.go.env"},
		{"environment value", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{"KEY": "bad\x00value"}}, "lsp.servers.go.env"},
		{"environment name starts with a digit", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{"9INVALID": "value"}}, "lsp.servers.go.env"},
		{"environment value has C1 control", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{"KEY": "a\u0085b"}}, "lsp.servers.go.env"},
		{"environment value has line separator", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{"KEY": "a\u2028b"}}, "lsp.servers.go.env"},
		{"environment key too long", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{strings.Repeat("A", 257): "value"}}, "lsp.servers.go.env"},
		{"environment value too long in UTF-16", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: map[string]string{"KEY": strings.Repeat("😀", 2049)}}, "lsp.servers.go.env"},
		{"too many environment entries", &protocol.LspServer{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, Env: tooManyEnv}, "lsp.servers.go.env"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, err := BuildLSPConfiguration(&protocol.LspConfiguration{Servers: []*protocol.LspServer{tc.server}})
			if err == nil || configurationFieldForTest(err) != tc.field {
				t.Fatalf("invalid runtime config error = %v; want field %q", err, tc.field)
			}
		})
	}
}

func TestBuildLSPConfigurationRejectsInvalidRules(t *testing.T) {
	for _, tc := range []struct {
		name    string
		servers []*protocol.LspServer
	}{
		{"duplicate id", []*protocol.LspServer{{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}}, {Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}}}},
		{"bad extension", []*protocol.LspServer{{Id: "go", Command: []string{"gopls"}, Extensions: []string{"../go"}}}},
		{"bad marker", []*protocol.LspServer{{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}, RootMarkers: []string{"../secret"}}}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := BuildLSPConfiguration(&protocol.LspConfiguration{Servers: tc.servers}); err == nil {
				t.Fatal("invalid LSP configuration accepted")
			}
		})
	}
}
