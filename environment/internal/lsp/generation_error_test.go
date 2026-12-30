package lsp

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
)

func TestQuery_DecompileRequiresJDTLS(t *testing.T) {
	root := t.TempDir()
	source := filepath.Join(root, "main.go")
	class := filepath.Join(root, "Main.class")
	writeFixture(t, source, []byte("package main\n"))
	writeFixture(t, class, []byte("class"))
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	owner := testService(supervisor, PoolOptions{})
	defer owner.Close()
	if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
		t.Fatal(err)
	}
	for _, target := range []string{class, "jdt://contents/Main.class"} {
		output, err := owner.Query(t.Context(), executionipc.LSPJavaDecompile, []string{source, target})
		if output != "" || err == nil || err.Error() != "decompile requires a Java source path" || supervisor.starts != 0 {
			t.Errorf("target=%q output=%q error=%v starts=%d", target, output, err, supervisor.starts)
		}
	}
}

// Query errors are safe to print and distinguish expired from cancelled requests.
func TestQuery_ErrorMapping(t *testing.T) {
	root := t.TempDir()
	source := filepath.Join(root, "main.go")
	if err := os.WriteFile(source, []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	args := []string{source, "1"}

	for _, tc := range []struct {
		cause error
		want  string
	}{
		{context.Canceled, "Operation cancelled"},
		{context.DeadlineExceeded, "Operation timed out"},
	} {
		t.Run(tc.want, func(t *testing.T) {
			var ctx context.Context
			var cancel context.CancelFunc
			if tc.cause == context.DeadlineExceeded {
				ctx, cancel = context.WithDeadline(t.Context(), time.Now().Add(-time.Second))
				defer cancel()
			} else {
				ctx, cancel = context.WithCancel(t.Context())
				cancel()
			}
			executable, err := os.Executable()
			if err != nil {
				t.Fatal(err)
			}
			supervisor := &fakeSupervisor{}
			owner := testService(supervisor, PoolOptions{})
			if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
				t.Fatal(err)
			}
			output, err := owner.Query(ctx, executionipc.LSPGotoDefinition, args)
			if output != "" || err == nil || err.Error() != tc.want || supervisor.starts != 0 {
				t.Fatalf("output=%q error=%v starts=%d, want %q without starting a server", output, err, supervisor.starts, tc.want)
			}
		})
	}

	t.Run("bootstrap failure preserves safe text", func(t *testing.T) {
		root := t.TempDir()
		executable := filepath.Join(root, "fake-lsp")
		if err := os.WriteFile(executable, []byte("fake"), 0700); err != nil {
			t.Fatal(err)
		}
		supervisor := &fakeSupervisor{startErr: errors.New("secret spawn details")}
		owner := testService(supervisor, PoolOptions{})
		if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
			t.Fatal(err)
		}
		output, err := owner.Query(t.Context(), executionipc.LSPGotoDefinition, args)
		resolvedExecutable, resolveErr := filepath.EvalSymlinks(executable)
		if resolveErr != nil {
			t.Fatal(resolveErr)
		}
		want := "LSP server 'go' cannot be started: " + resolvedExecutable
		if output != "" || err == nil || err.Error() != want || errors.Unwrap(err) != nil {
			t.Fatalf("output=%q error=%v, want %q without a cause", output, err, want)
		}
		if err := owner.Close(); err != nil {
			t.Fatal(err)
		}
	})

	t.Run("in-flight cancel", func(t *testing.T) {
		events := make(chan fakeRequest, 16)
		supervisor := &fakeSupervisor{blockMethod: "textDocument/definition", events: events}
		owner := testService(supervisor, PoolOptions{IdleTimeout: time.Hour})
		executable := filepath.Join(t.TempDir(), "fake-lsp")
		if err := os.WriteFile(executable, []byte("fake"), 0700); err != nil {
			t.Fatal(err)
		}
		if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		queryErr := make(chan error, 1)
		go func() {
			_, err := owner.Query(ctx, executionipc.LSPGotoDefinition, args)
			queryErr <- err
		}()
		takeFakeEvent(t, events, "initialize")
		takeFakeEvent(t, events, "initialized")
		takeFakeEvent(t, events, "textDocument/didOpen")
		definition := takeFakeEvent(t, events, "textDocument/definition")
		cancel()
		select {
		case err := <-queryErr:
			if err == nil || err.Error() != "Operation cancelled" {
				t.Fatalf("query error=%v", err)
			}
		case <-time.After(time.Second):
			t.Fatal("cancelled query did not return")
		}
		assertDefinitionCancellation(t, events, definition)
		if err := owner.Close(); err != nil {
			t.Fatal(err)
		}
	})

	t.Run("in-flight timeout", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			executable, err := os.Executable()
			if err != nil {
				t.Fatal(err)
			}
			events := make(chan fakeRequest, 16)
			supervisor := &fakeSupervisor{blockMethod: "textDocument/definition", events: events}
			owner := testService(supervisor, PoolOptions{IdleTimeout: time.Hour})
			if err := publishServers(t, owner, []ServerConfig{{ID: "go", Command: []string{executable}, Extensions: []string{".go"}}}); err != nil {
				t.Fatal(err)
			}
			defer func() {
				if err := owner.Close(); err != nil {
					t.Fatal(err)
				}
			}()
			if _, err := owner.Query(t.Context(), executionipc.LSPWorkspaceSymbols, []string{source, "main"}); err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
			defer cancel()
			if output, err := owner.Query(ctx, executionipc.LSPGotoDefinition, args); output != "" || err == nil || err.Error() != "Operation timed out" {
				t.Fatalf("output=%q error=%v", output, err)
			}
			takeFakeEvent(t, events, "initialize")
			takeFakeEvent(t, events, "initialized")
			takeFakeEvent(t, events, "workspace/symbol")
			takeFakeEvent(t, events, "textDocument/didOpen")
			definition := takeFakeEvent(t, events, "textDocument/definition")
			assertDefinitionCancellation(t, events, definition)
		})
	})
}

func assertDefinitionCancellation(t *testing.T, events <-chan fakeRequest, definition fakeRequest) {
	t.Helper()
	cancel := takeFakeEvent(t, events, "$/cancelRequest")
	var params struct {
		ID json.RawMessage `json:"id"`
	}
	if err := json.Unmarshal(cancel.Params, &params); err != nil {
		t.Fatal(err)
	}
	if len(definition.ID) == 0 || string(definition.ID) == "null" || string(params.ID) != string(definition.ID) {
		t.Fatalf("cancel ID=%s, definition ID=%s", params.ID, definition.ID)
	}
}
