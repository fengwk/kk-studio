package config

import (
	"bytes"
	"testing"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// Encodes the accepted protocol snapshot as an ordered protojson list under the configuration key.
func TestEncodeConfigurationCachePreservesConfigurationOrder(t *testing.T) {
	input := &protocol.DaemonConfiguration{Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{
		{Id: "ts", Command: []string{"typescript-language-server"}, Extensions: []string{".ts"}},
		{Id: "go", Command: []string{"gopls"}, Extensions: []string{".go"}},
	}}}
	got, err := EncodeConfigurationCache("id", 4, input)
	if err != nil {
		t.Fatal(err)
	}
	want := `{"environmentId":"id","version":"4","configuration":{"lsp":{"servers":[{"id":"ts","command":["typescript-language-server"],"extensions":[".ts"]},{"id":"go","command":["gopls"],"extensions":[".go"]}]}}}`
	if string(got) != want {
		t.Fatalf("encoded cache = %s, want %s", got, want)
	}
}

// Retains optional protocol configuration and removes MCP credentials from the persistent snapshot.
func TestEncodeConfigurationCachePreservesFieldsAndOmitsMCP(t *testing.T) {
	bash := "/bin/bash"
	proxy := "http://proxy.example:8080"
	input := &protocol.DaemonConfiguration{
		BashExecutable: &bash,
		ProxyUrl:       &proxy,
		Lsp: &protocol.LspConfiguration{Servers: []*protocol.LspServer{{
			Id: "go", Command: []string{"gopls", "serve"}, Extensions: []string{".go"},
			RootMarkers: []string{"go.mod"}, FirstMatchMarkers: []string{"go.work"},
		}}},
		McpServers: []*protocol.McpServer{{Id: "private"}},
	}
	got, err := EncodeConfigurationCache("env", 9, input)
	if err != nil {
		t.Fatal(err)
	}
	for _, value := range []string{`"configuration":`, `"bashExecutable":"/bin/bash"`, `"extensions":[".go"]`, `"rootMarkers":["go.mod"]`, `"firstMatchMarkers":["go.work"]`, `"proxyUrl":"http://proxy.example:8080"`} {
		if !bytes.Contains(got, []byte(value)) {
			t.Errorf("encoded cache lacks %s: %s", value, got)
		}
	}
	if bytes.Contains(got, []byte("private")) || bytes.Contains(got, []byte("mcpServers")) {
		t.Fatalf("MCP data persisted in configuration cache: %s", got)
	}
}
