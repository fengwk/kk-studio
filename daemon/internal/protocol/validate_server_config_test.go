package protocol

import (
	"strconv"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

func validLSPServer() *LspServer {
	return &LspServer{
		Id:         "language-server",
		Command:    []string{"language-server"},
		Extensions: []string{".txt"},
		Env:        map[string]string{},
	}
}

func TestValidateLSPServerEnvironment(t *testing.T) {
	valid := validLSPServer()
	valid.Env = map[string]string{"_A9": strings.Repeat("😀", 2048)}
	for i := 0; i < 62; i++ {
		valid.Env["KEY"+strconv.Itoa(i)] = "value"
	}
	valid.Env["_"+strings.Repeat("a", 255)] = "value"
	if err := ValidateLSPServers([]*LspServer{valid}); err != nil {
		t.Fatalf("valid server rejected: %v", err)
	}

	invalid := map[string]func(*LspServer){
		"invalid env key":              func(s *LspServer) { s.Env = map[string]string{"9INVALID": "value"} },
		"env key too long":             func(s *LspServer) { s.Env = map[string]string{strings.Repeat("a", 257): "value"} },
		"env value too long in UTF-16": func(s *LspServer) { s.Env = map[string]string{"VALUE": strings.Repeat("😀", 2049)} },
		"env value has control":        func(s *LspServer) { s.Env = map[string]string{"VALUE": "a\u0085b"} },
		"env value has line separator": func(s *LspServer) { s.Env = map[string]string{"VALUE": "a\u2028b"} },
		"too many env entries": func(s *LspServer) {
			s.Env = make(map[string]string, 65)
			for i := 0; i < 65; i++ {
				s.Env["KEY"+strconv.Itoa(i)] = "value"
			}
		},
	}
	for name, mutate := range invalid {
		t.Run(name, func(t *testing.T) {
			server := validLSPServer()
			mutate(server)
			if err := ValidateLSPServers([]*LspServer{server}); err == nil {
				t.Fatal("invalid server accepted")
			}
		})
	}
}

func TestValidateMCPServerAdditionalFields(t *testing.T) {
	valid := &McpServer{
		Id:             "mcp-server",
		TimeoutSeconds: 3600,
		IncludeTools:   []string{"read", "write"},
		Transport: &McpServer_Stdio{Stdio: &McpStdio{
			Command: []string{"mcp-server"},
			Cwd:     `C:\work\repo`,
		}},
	}
	if err := ValidateMCPServers([]*McpServer{valid}); err != nil {
		t.Fatalf("valid server rejected: %v", err)
	}

	boundary := proto.CloneOf(valid)
	boundary.TimeoutSeconds = 0
	boundary.IncludeTools = make([]string, 128)
	for i := range boundary.IncludeTools {
		boundary.IncludeTools[i] = "tool" + strconv.Itoa(i)
	}
	boundary.IncludeTools[0] = strings.Repeat("a", 256)
	boundary.GetStdio().Cwd = "/" + strings.Repeat("a", 4095)
	if err := ValidateMCPServers([]*McpServer{boundary}); err != nil {
		t.Fatalf("valid boundary values rejected: %v", err)
	}

	invalid := map[string]func(*McpServer){
		"timeout too high":     func(s *McpServer) { s.TimeoutSeconds = 3601 },
		"blank tool":           func(s *McpServer) { s.IncludeTools = []string{"  "} },
		"tool control char":    func(s *McpServer) { s.IncludeTools = []string{"bad\ntool"} },
		"tool line separator":  func(s *McpServer) { s.ExcludeTools = []string{"bad\u2028tool"} },
		"duplicate exact tool": func(s *McpServer) { s.ExcludeTools = []string{"same", "same"} },
		"tool too long":        func(s *McpServer) { s.IncludeTools = []string{strings.Repeat("a", 257)} },
		"too many tools": func(s *McpServer) {
			s.IncludeTools = make([]string, 129)
			for i := range s.IncludeTools {
				s.IncludeTools[i] = "tool" + strconv.Itoa(i)
			}
		},
		"relative cwd":       func(s *McpServer) { s.GetStdio().Cwd = "work/repo" },
		"cwd control":        func(s *McpServer) { s.GetStdio().Cwd = "/work/\u007f" },
		"cwd line separator": func(s *McpServer) { s.GetStdio().Cwd = "/work/\u2029" },
		"cwd too long":       func(s *McpServer) { s.GetStdio().Cwd = "/" + strings.Repeat("a", 4096) },
	}
	for name, mutate := range invalid {
		t.Run(name, func(t *testing.T) {
			server := proto.CloneOf(valid)
			mutate(server)
			if err := ValidateMCPServers([]*McpServer{server}); err == nil {
				t.Fatal("invalid server accepted")
			}
		})
	}
}

func TestValidMCPWorkingDirectoryWireForms(t *testing.T) {
	for _, path := range []string{"", "/tmp/project", `C:\work\project`, `\\server\share`, "~", "~/project"} {
		if !validMCPWorkingDirectory(path) {
			t.Errorf("valid cross-platform path rejected: %q", path)
		}
	}
	for _, path := range []string{"relative/project", "~other/project", `~\project`} {
		if validMCPWorkingDirectory(path) {
			t.Errorf("invalid path accepted: %q", path)
		}
	}
}
