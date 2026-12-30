package lsp

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

func TestLocalLoginPublishProtectsRetiringQueries(t *testing.T) {
	service := testLocal(t, LocalOptions{DataDir: t.TempDir(), Environment: []string{"PATH=first"}}, nil, localManifest())
	old := service.current
	active, release := old.acquire()
	defer func() {
		if release != nil {
			release()
		}
	}()
	env := []string{"PATH=second"}
	next, err := service.PrepareEnvironment(env)
	if err != nil {
		t.Fatal(err)
	}
	env[0] = "PATH=mutated"
	next.Publish()
	if active.Discovery.environment[0] != "PATH=first" || service.current.service.Discovery.environment[0] != "PATH=second" {
		t.Fatal("login generations were not isolated")
	}
	server, ok := service.current.service.Discovery.Server("source.go")
	if !ok || server.Env["PATH"] != "second" || server.Env["GOTOOLCHAIN"] != "local" {
		t.Fatal("catalog lost login PATH or trusted overrides")
	}
	if _, changed, err := service.Uninstall(t.Context(), "gopls"); changed || !errors.Is(err, ErrInUse) {
		t.Fatalf("uninstall during retirement: %v %v", changed, err)
	}
	release()
	release = nil
	select {
	case <-old.done:
	case <-time.After(time.Second):
		t.Fatal("old service still running")
	}
	if _, changed, err := service.Uninstall(t.Context(), "gopls"); changed || err != nil {
		t.Fatalf("uninstall after retirement: %v %v", changed, err)
	}
}

// Synthetic servers exercise protocol and lifecycle paths without installing packages.
func testService(processes native.Supervisor, options PoolOptions) *Service {
	lifetime, stop := context.WithCancel(context.Background())
	return &Service{current: newGeneration(nil), processes: processes, options: options, lifetime: lifetime, stop: stop}
}
func prepareTestServers(owner *Service, servers []ServerConfig, environment []string) (*PreparedGeneration, error) {
	d, err := NewDiscovery(servers, ResolverOptionsForEnvironment(environment))
	if err != nil {
		return nil, err
	}
	d.environment = append([]string{}, environment...)
	var active *session
	if len(servers) > 0 {
		active = newSession(d, owner.processes, owner.options)
	}
	return &PreparedGeneration{owner: owner, generation: newGeneration(active)}, nil
}
func publishServers(t *testing.T, owner *Service, servers []ServerConfig) error {
	t.Helper()
	prepared, err := prepareTestServers(owner, servers, nil)
	if err != nil {
		return err
	}
	prepared.Publish()
	return nil
}

// The pool overlays its generation's immutable environment on each server launch.
func TestServiceLaunchUsesLoginEnvironment(t *testing.T) {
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
	owner := testService(supervisor, PoolOptions{})
	defer owner.Close()
	environment := []string{"KK_LOGIN_GENERATION=one"}
	prepared, err := prepareTestServers(owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}, Env: map[string]string{"KK_LOGIN_GENERATION": "server", "A_OVERRIDE": "a", "Z_OVERRIDE": "z"}}}, environment)
	if err != nil {
		t.Fatal(err)
	}
	environment[0] = "KK_LOGIN_GENERATION=two"
	prepared.Publish()
	service, release := owner.currentService()
	defer release()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	lease, err := service.Pool.Lease(ctx, source)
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

// Preserves the configured-environment error for a valid request without a service.
func TestQuery_Unconfigured(t *testing.T) {
	source := filepath.Join(t.TempDir(), "source.go")
	if err := os.WriteFile(source, []byte("package source\n"), 0600); err != nil {
		t.Fatal(err)
	}
	owner := testService(&fakeSupervisor{}, PoolOptions{})
	output, err := owner.Query(t.Context(), executionipc.LSPGotoDefinition, []string{source, "1"})
	if output != "" || err == nil || err.Error() != "LSP is not configured for this environment" {
		t.Fatalf("unconfigured output=%q error=%v", output, err)
	}
}

// Executes all three queries through one pooled JDTLS client.
func TestQuery_SharedClient(t *testing.T) {
	root := t.TempDir()
	binary := filepath.Join(root, "jdtls")
	if err := os.WriteFile(binary, []byte("fake"), 0700); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(root, "Source.java")
	if err := os.WriteFile(source, []byte("class Source {}\n"), 0600); err != nil {
		t.Fatal(err)
	}
	classFile := filepath.Join(root, "Source%20.class")
	if err := os.WriteFile(classFile, []byte("class"), 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{events: make(chan fakeRequest, 32), symbolCount: 501}
	owner := testService(supervisor, PoolOptions{IdleTimeout: time.Hour})
	if err := publishServers(t, owner, []ServerConfig{{ID: "jdtls", Command: []string{binary}, Extensions: []string{".java"}}}); err != nil {
		t.Fatal(err)
	}
	calls := []struct {
		op   executionipc.Operation
		args []string
		want string
	}{
		{executionipc.LSPGotoDefinition, []string{source, "1"}, filepath.FromSlash("/tmp/target.go") + ":3:5"},
		{executionipc.LSPWorkspaceSymbols, []string{source, "Source", "0"}, "No symbols found"},
		{executionipc.LSPJavaDecompile, []string{source, "jdt://contents/java.base/java/lang/String.class:3:5"}, "class contents"},
		{executionipc.LSPJavaDecompile, []string{source, classFile}, "class contents"},
		{executionipc.LSPJavaDecompile, []string{source, pathURI(classFile)}, "class contents"},
	}
	for _, item := range calls {
		output, err := owner.Query(t.Context(), item.op, item.args)
		if err != nil || output != item.want {
			t.Errorf("%s output=%q error=%v, want %q", item.op, output, err, item.want)
		}
	}
	for _, tc := range []struct {
		args []string
		want int
	}{
		{[]string{source, "Source"}, 50},
		{[]string{source, "Source", "500"}, 500},
	} {
		output, err := owner.Query(t.Context(), executionipc.LSPWorkspaceSymbols, tc.args)
		if got := strings.Count(output, "\n") + 1; err != nil || got != tc.want {
			t.Errorf("symbol count=%d error=%v, want %d", got, err, tc.want)
		}
	}
	var gotDefaultPosition, gotJDTTarget bool
	for len(supervisor.events) > 0 {
		event := <-supervisor.events
		if event.Method == "java/classFileContents" {
			var target TextDocumentIdentifier
			if err := json.Unmarshal(event.Params, &target); err != nil {
				t.Fatal(err)
			}
			gotJDTTarget = target.URI == "jdt://contents/java.base/java/lang/String.class"
		}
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
	if !gotJDTTarget {
		t.Fatal("definition result did not select the JDT URI")
	}
	if supervisor.starts != 1 || owner.current.service.Pool.ActiveClientCount() != 1 {
		t.Fatalf("starts=%d clients=%d", supervisor.starts, owner.current.service.Pool.ActiveClientCount())
	}
	if err := owner.Close(); err != nil {
		t.Fatal(err)
	}
}
