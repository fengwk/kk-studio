package main

import (
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/native"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/sourcegraph/jsonrpc2"
)

func TestProductionFileChangedDoesNotWaitForBlockedLSP(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(root, "Source.java")
	if err := os.WriteFile(path, []byte("class Source {}\n"), 0600); err != nil {
		t.Fatal(err)
	}
	executable := filepath.Join(root, "jdtls.exe")
	binary := []byte("test-pinned executable")
	if err := os.WriteFile(executable, binary, 0700); err != nil {
		t.Fatal(err)
	}
	client, server := net.Pipe()
	defer server.Close()
	process := &notificationTestProcess{Conn: client, entered: make(chan struct{}), done: make(chan struct{})}
	t.Cleanup(func() { _ = process.Terminate(context.Background(), 0) })
	go func() {
		stream := jsonrpc2.NewBufferedStream(server, jsonrpc2.VSCodeObjectCodec{})
		for {
			var request jsonrpc2.Request
			if err := stream.ReadObject(&request); err != nil {
				return
			}
			var result any
			switch request.Method {
			case "initialize":
				result = map[string]any{"capabilities": map[string]bool{"definitionProvider": true}}
			case "textDocument/definition":
				result = []any{}
			default:
				continue
			}
			if err := stream.WriteObject(map[string]any{"jsonrpc": "2.0", "id": request.ID, "result": result}); err != nil || request.Method == "textDocument/definition" {
				return // The server stops reading after opening the document and answering once.
			}
		}
	}()
	supervisor := &stubLoginSupervisor{process: process}
	servers, err := lsp.NewLocalService(lsp.LocalOptions{DataDir: root, System: map[string]lsp.SystemVersion{
		"jdtls": {Path: executable, Version: "test", SHA256: fmt.Sprintf("%x", sha256.Sum256(binary))},
	}}, supervisor, lsp.PoolOptions{ShutdownGrace: time.Millisecond})
	if err != nil {
		t.Fatal(err)
	}
	defer servers.Close()
	var cleanupErr error
	ideService, cleanupIDE, err := startIDEService(config.DaemonConfig{DataDir: root}, supervisor, "323e4567-e89b-42d3-a456-426614174000", &cleanupErr)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		cleanupIDE()
		if cleanupErr != nil {
			t.Error(cleanupErr)
		}
	}()
	args := []string{path, "1"}
	if _, err := servers.Query(ctx, executionipc.LSPGotoDefinition, args); err != nil {
		t.Fatal(err)
	}
	queryCtx, cancelQuery := context.WithCancel(ctx)
	defer cancelQuery()
	process.signalWrite.Store(true)
	queryDone := make(chan struct{})
	go func() {
		defer close(queryDone)
		_, _ = servers.Query(queryCtx, executionipc.LSPGotoDefinition, args)
	}()
	select {
	case <-process.entered:
	case <-ctx.Done():
		t.Fatal("second LSP query did not reach the blocked stdin")
	}

	assembly := productionAssembly{lspService: servers, ideService: ideService}
	write := productionCapabilities(servers, nil, nil, nil, nil)["fs.write"]
	const updated = "class Source { int value; }\n"
	arguments := productionArguments(t, map[string]any{"path": path, "content": updated})
	written := make(chan error, 1)
	go func() {
		_, err := write(ctx, daemonruntime.CapabilityCall{InvocationID: "1", Arguments: []byte(arguments)}, daemonruntime.CapabilityContext{FileChanged: assembly.fileChanged})
		written <- err
	}()
	select {
	case err := <-written:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("fs.write waited on blocked LSP stdin")
	}
	if got, err := os.ReadFile(path); err != nil || string(got) != updated {
		t.Fatalf("written source = %q, %v", got, err)
	}
	select {
	case <-queryDone:
		t.Fatal("LSP query was no longer blocked when the write completed")
	default:
	}
	cancelQuery()
	<-queryDone
}

type notificationTestProcess struct {
	net.Conn
	signalWrite atomic.Bool
	entered     chan struct{}
	done        chan struct{}
	stop        sync.Once
}

func (p *notificationTestProcess) PID() int              { return 1 }
func (p *notificationTestProcess) Stdin() io.WriteCloser { return p }
func (p *notificationTestProcess) Stdout() io.ReadCloser { return p.Conn }
func (p *notificationTestProcess) Stderr() io.ReadCloser { return io.NopCloser(strings.NewReader("")) }
func (p *notificationTestProcess) Write(data []byte) (int, error) {
	if p.signalWrite.Swap(false) {
		close(p.entered)
	}
	return p.Conn.Write(data)
}
func (p *notificationTestProcess) Wait(ctx context.Context) (native.ProcessExit, error) {
	select {
	case <-p.done:
		return native.ProcessExit{}, nil
	case <-ctx.Done():
		return native.ProcessExit{}, ctx.Err()
	}
}
func (p *notificationTestProcess) Terminate(context.Context, time.Duration) error {
	p.stop.Do(func() {
		close(p.done)
		_ = p.Conn.Close()
	})
	return nil
}
