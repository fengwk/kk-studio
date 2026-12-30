package lsp

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/sourcegraph/jsonrpc2"
)

func TestManagedClangd_DefinitionRefreshesOnlyItsCaller(t *testing.T) {
	root := t.TempDir()
	caller := filepath.Join(root, "caller.cc")
	dep := filepath.Join(root, "dep.h")
	unrelated := filepath.Join(root, "unrelated.cc")
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	events := make(chan fakeRequest, 16)
	supervisor := &fakeSupervisor{blockMethod: "textDocument/definition", events: events}
	client, err := Launch(ctx, ServerConfig{ID: "clangd", managedClangd: true, Command: []string{"fake"}}, root, "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := client.Stop(time.Second); err != nil {
			t.Error(err)
		}
	})
	if err := client.Initialize(ctx, time.Second); err != nil {
		t.Fatal(err)
	}
	takeFakeEvent(t, events, "initialize")
	takeFakeEvent(t, events, "initialized")
	for _, path := range []string{caller, dep, unrelated} {
		writeFixture(t, path, []byte("// before\n"))
		if err := client.Sync(path); err != nil {
			t.Fatal(err)
		}
		takeFakeEvent(t, events, "textDocument/didOpen")
	}
	define := func() <-chan error {
		done := make(chan error, 1)
		go func() {
			_, err := client.Definition(ctx, caller, 1, 1)
			done <- err
		}()
		return done
	}
	reply := func(request fakeRequest, done <-chan error) error {
		t.Helper()
		if err := newLSPCodec().WriteObject(supervisor.process.stdoutW, map[string]any{"jsonrpc": "2.0", "id": request.ID, "result": []any{}}); err != nil {
			t.Fatal(err)
		}
		select {
		case err := <-done:
			return err
		case <-ctx.Done():
			t.Fatal("definition did not finish")
			return nil
		}
	}
	checkClose := func(path string) {
		t.Helper()
		var p DidCloseTextDocumentParams
		if err := json.Unmarshal(takeFakeEvent(t, events, "textDocument/didClose").Params, &p); err != nil || p.TextDocument.URI != pathURI(path) {
			t.Fatalf("didClose = %+v, %v; want %s", p, err, path)
		}
	}
	checkOpen := func(text string) {
		t.Helper()
		var p DidOpenTextDocumentParams
		if err := json.Unmarshal(takeFakeEvent(t, events, "textDocument/didOpen").Params, &p); err != nil || p.TextDocument.URI != pathURI(caller) || p.TextDocument.Text != text {
			t.Fatalf("didOpen = %+v, %v; want current caller content", p, err)
		}
	}

	// Hold an unchanged lookup in flight while workspace/symbol detects a real
	// edit. It must not wait for the definition response or reopen any overlay.
	oldDone := define()
	old := takeFakeEvent(t, events, "textDocument/definition")
	writeFixture(t, dep, []byte("// edited\n"))
	if _, err := client.WorkspaceSymbols(ctx, "sample", 10); err != nil {
		t.Fatal(err)
	}
	takeFakeEvent(t, events, "textDocument/didChange")
	takeFakeEvent(t, events, "textDocument/didSave")
	takeFakeEvent(t, events, "workspace/symbol")

	const latest = "// edited caller\n"
	writeFixture(t, caller, []byte(latest))
	done := define()
	takeFakeEvent(t, events, "textDocument/didChange")
	takeFakeEvent(t, events, "textDocument/didSave")
	checkClose(caller)
	checkOpen(latest)
	updated := takeFakeEvent(t, events, "textDocument/definition")
	if err := reply(old, oldDone); err == nil || err.Error() != "LSP definition became stale while open documents changed" {
		t.Fatalf("superseded definition returned %v", err)
	}
	if err := reply(updated, done); err != nil {
		t.Fatal(err)
	}

	// No further edit means no repeat reopen. Deleting the dependency causes
	// a new invalidation, and its close must precede rebuilding the caller.
	done = define()
	if err := reply(takeFakeEvent(t, events, "textDocument/definition"), done); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(dep); err != nil {
		t.Fatal(err)
	}
	done = define()
	checkClose(dep)
	checkClose(caller)
	checkOpen(latest)
	if err := reply(takeFakeEvent(t, events, "textDocument/definition"), done); err != nil {
		t.Fatal(err)
	}
}

func TestManagedClangd_ReopenFailureLeavesOverlayRecoverable(t *testing.T) {
	for _, test := range []struct {
		fail            string
		written, resume []string
	}{
		{"textDocument/didClose", nil, []string{"textDocument/didClose", "textDocument/didOpen", "textDocument/definition"}},
		{"textDocument/didOpen", []string{"textDocument/didClose"}, []string{"textDocument/didOpen", "textDocument/definition"}},
	} {
		t.Run(test.fail, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "caller.cc")
			writeFixture(t, path, []byte("// caller\n"))
			ctx := t.Context()
			stream := &failingOverlayStream{fail: test.fail, closed: make(chan struct{}), replies: make(chan []byte, 1)}
			conn := jsonrpc2.NewConn(ctx, stream, rpcHandler(func(context.Context, *jsonrpc2.Conn, *jsonrpc2.Request) {}))
			defer conn.Close()
			client := &Client{
				server:           ServerConfig{ID: "clangd", managedClangd: true},
				conn:             conn,
				capabilities:     ServerCapabilities{DefinitionProvider: true},
				documentRevision: 1,
				documents:        map[string]document{path: {text: "// caller\n", version: 1}},
			}
			if _, err := client.Definition(ctx, path, 1, 1); !errors.Is(err, errOverlayWrite) {
				t.Fatalf("definition after failed %s = %v", test.fail, err)
			}
			if !slices.Equal(stream.written, test.written) {
				t.Fatalf("frames before failure = %v; want %v", stream.written, test.written)
			}
			stream.fail, stream.written = "", nil
			if _, err := client.Definition(ctx, path, 1, 1); err != nil {
				t.Fatal(err)
			}
			if !slices.Equal(stream.written, test.resume) {
				t.Fatalf("frames on next definition = %v; want %v", stream.written, test.resume)
			}
		})
	}
}

var errOverlayWrite = errors.New("overlay frame not sent")

// Reject the selected frame before sending anything, while leaving the stream
// usable to verify what a later, independently requested definition sends.
type failingOverlayStream struct {
	fail    string
	written []string
	closed  chan struct{}
	replies chan []byte
}

func (s *failingOverlayStream) WriteObject(obj any) error {
	data, err := json.Marshal(obj)
	if err != nil {
		return err
	}
	var req fakeRequest
	if err := json.Unmarshal(data, &req); err != nil {
		return err
	}
	if req.Method == s.fail {
		return errOverlayWrite
	}
	s.written = append(s.written, req.Method)
	if req.Method == "textDocument/definition" {
		s.replies <- []byte(`{"jsonrpc":"2.0","id":` + string(req.ID) + `,"result":[]}`)
	}
	return nil
}

func (s *failingOverlayStream) ReadObject(obj any) error {
	select {
	case data := <-s.replies:
		return json.Unmarshal(data, obj)
	case <-s.closed:
		return io.EOF
	}
}

func (s *failingOverlayStream) Close() error {
	close(s.closed)
	return nil
}
