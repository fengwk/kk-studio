package lsp

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
)

// publishServers installs one configuration generation through the production entrypoints.
func publishServers(t *testing.T, facade *Facade, servers []config.LSPServerConfig) error {
	t.Helper()
	prepared, err := facade.Prepare(servers, nil)
	if err != nil {
		return err
	}
	return prepared.Publish()
}

// The pool overlays its generation's immutable environment on each server launch.
func TestFacadeLaunchUsesLoginEnvironment(t *testing.T) {
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	workspace := t.TempDir()
	source := filepath.Join(workspace, "source.go")
	if err := os.WriteFile(source, nil, 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	facade := NewFacade(supervisor, PoolOptions{})
	defer facade.Close()
	environment := []string{"KK_LOGIN_GENERATION=one"}
	prepared, err := facade.Prepare([]config.LSPServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}, Env: map[string]string{"KK_LOGIN_GENERATION": "server", "A_OVERRIDE": "a", "Z_OVERRIDE": "z"}}}, environment)
	if err != nil {
		t.Fatal(err)
	}
	environment[0] = "KK_LOGIN_GENERATION=two"
	if err := prepared.Publish(); err != nil {
		t.Fatal(err)
	}
	service, release := facade.currentService()
	defer release()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	lease, err := service.Pool.LeaseWithExit(ctx, source, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer lease.Release()
	supervisor.mu.Lock()
	spec := supervisor.lastSpec
	supervisor.mu.Unlock()
	if !slices.Equal(spec.Env, []string{"KK_LOGIN_GENERATION=one", "A_OVERRIDE=a", "KK_LOGIN_GENERATION=server", "Z_OVERRIDE=z"}) {
		t.Fatalf("launch environment = %#v", spec.Env)
	}
}

// Ensures argument rejection precedes any server launch and confirms exit once.
func TestCapabilities_ValidateBeforeStart(t *testing.T) {
	supervisor := &fakeSupervisor{}
	facade := NewFacade(supervisor, PoolOptions{})
	confirmed := 0
	missing := filepath.Join(t.TempDir(), "missing-source.java")
	directory := t.TempDir()
	realDirectory, err := filepath.EvalSymlinks(directory)
	if err != nil {
		t.Fatal(err)
	}
	directoryArgs, err := json.Marshal(map[string]any{"path": directory, "line": 1})
	if err != nil {
		t.Fatal(err)
	}
	workspaceArgs, err := json.Marshal(map[string]string{"path": missing, "query": " "})
	if err != nil {
		t.Fatal(err)
	}
	decompileArgs, err := json.Marshal(map[string]string{"path": missing, "target": "x"})
	if err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		id   string
		args string
		want string
	}{{"lsp.goto-definition", `{"line":1}`, "path is required and must be a string"}, {"lsp.goto-definition", string(directoryArgs), "path must be a file: " + realDirectory}, {"lsp.goto-definition", `{"path":"   ","line":1}`, "path is required"}, {"lsp.goto-definition", `{"path":"relative","line":1}`, "path must be an absolute path (a relative or non-absolute value was given)"}, {"lsp.workspace-symbols", string(workspaceArgs), "path does not exist: " + filepath.ToSlash(missing)}, {"lsp.java-decompile", string(decompileArgs), "path does not exist: " + filepath.ToSlash(missing)}}
	for _, tc := range cases {
		call := runtime.CapabilityCall{InvocationID: "id", CapabilityID: tc.id, Arguments: json.RawMessage(tc.args)}
		result, err := facade.Capabilities()[tc.id](context.Background(), call, runtime.CapabilityContext{ConfirmExecutionExit: func() { confirmed++ }})
		if err != nil {
			t.Fatal(err)
		}
		if !result.Error || len(result.Contents) != 1 || result.Contents[0].Text != tc.want {
			t.Fatalf("%s returned %#v, want %q", tc.id, result, tc.want)
		}
	}
	if supervisor.starts != 0 {
		t.Fatalf("validation launched %d servers", supervisor.starts)
	}
	if confirmed != len(cases) {
		t.Fatalf("confirmed %d exits, want %d", confirmed, len(cases))
	}
}

// Validates every capability's field constraints before acquiring a server.
func TestCapabilities_ValidateCapabilityArguments(t *testing.T) {
	source := filepath.Join(t.TempDir(), "source.java")
	if err := os.WriteFile(source, []byte("class Source {}\n"), 0600); err != nil {
		t.Fatal(err)
	}
	marshal := func(value any) string {
		data, err := json.Marshal(value)
		if err != nil {
			t.Fatal(err)
		}
		return string(data)
	}
	cases := []struct {
		id, args, want string
	}{{"lsp.goto-definition", marshal(map[string]any{"path": source}), "line is required and must be a positive integer"}, {"lsp.goto-definition", marshal(map[string]any{"path": source, "line": 1.5}), "line is required and must be a positive integer"}, {"lsp.goto-definition", marshal(map[string]any{"path": source, "line": 1, "character": -1}), "character must be a positive integer"}, {"lsp.goto-definition", marshal(map[string]any{"path": source, "line": 1, "character": 0}), "character must be a positive integer"}, {"lsp.goto-definition", marshal(map[string]any{"path": source, "line": 1, "character": "x"}), "character must be a positive integer"}, {"lsp.workspace-symbols", marshal(map[string]any{"path": source}), "query is required and must be a string"}, {"lsp.workspace-symbols", marshal(map[string]any{"path": source, "query": " "}), "query must not be blank"}, {"lsp.workspace-symbols", marshal(map[string]any{"path": source, "query": "x", "limit": -1}), "limit must be a non-negative integer"}, {"lsp.workspace-symbols", marshal(map[string]any{"path": source, "query": "x", "limit": 501}), "limit must be <= 500"}, {"lsp.workspace-symbols", marshal(map[string]any{"path": source, "query": "x", "limit": 1.5}), "limit must be a non-negative integer"}, {"lsp.java-decompile", marshal(map[string]any{"path": source}), "target is required and must be a string"}, {"lsp.java-decompile", marshal(map[string]any{"path": source, "target": "  "}), "target must not be blank"}, {"lsp.goto-definition", "[]", "tool arguments must be an object"}}
	facade := NewFacade(&fakeSupervisor{}, PoolOptions{})
	confirmed := 0
	for _, tc := range cases {
		result, err := facade.Capabilities()[tc.id](context.Background(), runtime.CapabilityCall{InvocationID: "args", CapabilityID: tc.id, Arguments: json.RawMessage(tc.args)}, runtime.CapabilityContext{ConfirmExecutionExit: func() { confirmed++ }})
		if err != nil || !result.Error || result.Contents[0].Text != tc.want {
			t.Errorf("%s arguments %s: result=%#v err=%v, want %q", tc.id, tc.args, result, err, tc.want)
		}
	}
	if confirmed != len(cases) {
		t.Fatalf("confirmed %d exits, want %d", confirmed, len(cases))
	}
}

// Preserves the configured-environment error for a valid request without a service.
func TestCapabilities_Unconfigured(t *testing.T) {
	source := filepath.Join(t.TempDir(), "source.go")
	if err := os.WriteFile(source, []byte("package source\n"), 0600); err != nil {
		t.Fatal(err)
	}
	arguments, err := json.Marshal(map[string]any{"path": source, "line": 1})
	if err != nil {
		t.Fatal(err)
	}
	confirmed := 0
	facade := NewFacade(&fakeSupervisor{}, PoolOptions{})
	result, err := facade.Capabilities()["lsp.goto-definition"](context.Background(), runtime.CapabilityCall{InvocationID: "unconfigured", CapabilityID: "lsp.goto-definition", Arguments: arguments}, runtime.CapabilityContext{ConfirmExecutionExit: func() { confirmed++ }})
	if err != nil || !result.Error || result.Contents[0].Text != "LSP is not configured for this environment" || confirmed != 1 {
		t.Fatalf("unconfigured result=%#v err=%v confirmed=%d", result, err, confirmed)
	}
}

// Executes all three capabilities through one pooled JDTLS client.
func TestCapabilities_SharedClient(t *testing.T) {
	root := t.TempDir()
	binary := filepath.Join(root, "jdtls")
	if err := os.WriteFile(binary, []byte("fake"), 0700); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(root, "Source.java")
	if err := os.WriteFile(source, []byte("class Source {}\n"), 0600); err != nil {
		t.Fatal(err)
	}
	classFile := filepath.Join(root, "Source.class")
	if err := os.WriteFile(classFile, []byte("class"), 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{events: make(chan fakeRequest, 32)}
	facade := NewFacade(supervisor, PoolOptions{IdleTimeout: time.Hour})
	if err := publishServers(t, facade, []config.LSPServerConfig{{ID: "jdtls", Command: []string{binary}, Extensions: []string{".java"}}}); err != nil {
		t.Fatal(err)
	}
	calls := []struct {
		id        string
		arguments map[string]any
		want      string
	}{{"lsp.goto-definition", map[string]any{"path": source, "line": 1}, filepath.FromSlash("/tmp/target.go") + ":3:5"}, {"lsp.workspace-symbols", map[string]any{"path": source, "query": "Source"}, "No symbols found"}, {"lsp.java-decompile", map[string]any{"path": source, "target": "jdt://contents/java.base/java/lang/String.class"}, "class contents"}, {"lsp.java-decompile", map[string]any{"path": source, "target": classFile}, "class contents"}}
	confirmed := 0
	for _, item := range calls {
		arguments, err := json.Marshal(item.arguments)
		if err != nil {
			t.Fatal(err)
		}
		if item.id == "lsp.workspace-symbols" {
			facade.FileChanged(source)
		}
		result, err := facade.Capabilities()[item.id](context.Background(), runtime.CapabilityCall{InvocationID: item.id, CapabilityID: item.id, Arguments: arguments}, runtime.CapabilityContext{ConfirmExecutionExit: func() { confirmed++ }})
		if err != nil || result.Error || len(result.Contents) != 1 || result.Contents[0].Text != item.want {
			t.Errorf("%s result=%#v err=%v, want %q", item.id, result, err, item.want)
		}
	}
	var gotDefaultPosition bool
	for len(supervisor.events) > 0 {
		event := <-supervisor.events
		if event.Method != "textDocument/definition" {
			continue
		}
		var params struct {
			Position struct {
				Line      int `json:"line"`
				Character int `json:"character"`
			} `json:"position"`
		}
		if err := json.Unmarshal(event.Params, &params); err != nil {
			t.Fatal(err)
		}
		gotDefaultPosition = params.Position.Line == 0 && params.Position.Character == 0
	}
	if !gotDefaultPosition {
		t.Fatal("omitted character did not select the first 1-based code-point column")
	}
	if supervisor.starts != 1 || confirmed != len(calls) || facade.current.service.Pool.ActiveClientCount() != 1 {
		t.Fatalf("starts=%d confirmations=%d clients=%d", supervisor.starts, confirmed, facade.current.service.Pool.ActiveClientCount())
	}
	if err := facade.Close(); err != nil {
		t.Fatal(err)
	}
}
