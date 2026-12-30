package hostmcp

import (
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestPerServerTimeoutAndToolFilters(t *testing.T) {
	server := &protocol.McpServer{
		TimeoutSeconds: 7,
		IncludeTools:   []string{"visible", "blocked"},
		ExcludeTools:   []string{"blocked"},
	}
	if got := serverTimeout(server); got != 7*time.Second {
		t.Fatalf("server timeout = %s, want 7s", got)
	}
	for name, want := range map[string]bool{"visible": true, "blocked": false, "other": false} {
		if got := allowedTool(server, name); got != want {
			t.Errorf("allowedTool(%q) = %t, want %t", name, got, want)
		}
	}
}

func TestResolveWorkingDirectoryRequiresAbsolutePath(t *testing.T) {
	home := t.TempDir()
	if got := resolveWorkingDirectory("~/mcp/work", home); got != filepath.Join(home, "mcp", "work") {
		t.Fatalf("expanded cwd = %q, want sampled home path", got)
	}
	if got := resolveWorkingDirectory("~/mcp/work", ""); got != "" {
		t.Fatalf("cwd without a sampled home resolved to %q", got)
	}
	if got := resolveWorkingDirectory("~//etc", ""); got != "" {
		t.Fatalf("double-slash home cwd without a sampled home resolved to %q", got)
	}
	if got := resolveWorkingDirectory("relative/work", home); got != "" {
		t.Fatalf("relative cwd resolved to %q", got)
	}
}

func TestDeniedToolCallsUseUnknownToolError(t *testing.T) {
	configured := &server{config: &protocol.McpServer{Id: "srv", IncludeTools: []string{"visible"}, ExcludeTools: []string{"blocked"}}}
	generation := &generation{servers: map[string]*server{"srv": configured}}
	for _, target := range []string{"blocked", "other"} {
		if _, err := generation.call(t.Context(), []string{"srv", "--tool", target}, nil); err != executionipc.ErrUnavailable {
			t.Errorf("call %q error = %v, want unknown-tool error", target, err)
		}
	}
}

func TestDefaultServerTimeoutAndUnfilteredTools(t *testing.T) {
	server := &protocol.McpServer{}
	if got := serverTimeout(server); got != 120*time.Second {
		t.Fatalf("default server timeout = %s, want 120s", got)
	}
	if !allowedTool(server, "any") {
		t.Fatal("server without filters denied a tool")
	}
}
