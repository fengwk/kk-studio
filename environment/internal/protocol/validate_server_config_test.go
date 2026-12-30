package protocol

import (
	"strconv"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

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
	boundary.GetStdio().Env = make(map[string]string)
	for i := range maxMCPSecretEntries {
		boundary.GetStdio().Env["VAR_"+strconv.Itoa(i)] = strings.Repeat("v", maxMCPItem)
	}
	if err := ValidateMCPServers([]*McpServer{boundary}); err != nil {
		t.Fatalf("valid boundary values rejected: %v", err)
	}

	invalid := map[string]func(*McpServer){
		"protected variable": func(s *McpServer) { s.GetStdio().Env = map[string]string{"kk_ipc_addr": "fixture"} },
		"case collision":     func(s *McpServer) { s.GetStdio().Env = map[string]string{"TEST": "a", "test": "b"} },
		"too many variables": func(s *McpServer) {
			s.GetStdio().Env = proto.CloneOf(boundary).GetStdio().Env
			s.GetStdio().Env["ONE_MORE"] = "fixture"
		},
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
