package lsp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/sourcegraph/jsonrpc2"
)

type fakeRequest struct {
	Method string
	ID     json.RawMessage
	Params json.RawMessage
}

type fakeSupervisor struct {
	mu               sync.Mutex
	process          *fakeProcess
	starts           int
	blockMethod      string
	errorMethod      string
	emptyMethod      string
	symbolCount      int
	exitBlocks       bool
	exitSeen         chan struct{}
	allowProcessExit chan struct{}
	shutdownParams   chan json.RawMessage
	initializeParams chan json.RawMessage
	blockInitialized bool
	events           chan fakeRequest
	startEntered     chan struct{}
	startGate        chan struct{}
	startErr         error
	earlyExit        *native.ProcessExit
	terminateErr     error
	terminateGate    <-chan struct{}
	waitErr          error
	oversizedMethod  string
	oversizedStarts  int
	lastSpec         native.ProcessSpec
}

func (s *fakeSupervisor) Start(_ context.Context, spec native.ProcessSpec) (native.ManagedProcess, error) {
	s.mu.Lock()
	s.lastSpec = spec
	s.starts++
	startErr, earlyExit := s.startErr, s.earlyExit
	if startErr != nil {
		startEntered, startGate := s.startEntered, s.startGate
		s.mu.Unlock()
		if startEntered != nil {
			startEntered <- struct{}{}
		}
		if startGate != nil {
			<-startGate
		}
		return nil, startErr
	}
	process := newFakeProcess(s.blockMethod)
	if s.starts <= s.oversizedStarts {
		process.oversizedMethod = s.oversizedMethod
	}
	process.errorMethod = s.errorMethod
	process.emptyMethod = s.emptyMethod
	process.symbolCount = s.symbolCount
	process.exitBlocks = s.exitBlocks
	process.exitSeen = s.exitSeen
	process.allowProcessExit = s.allowProcessExit
	process.shutdownParams = s.shutdownParams
	process.initializeParams = s.initializeParams
	process.blockInitialized = s.blockInitialized
	process.events = s.events
	process.terminateErr = s.terminateErr
	process.terminateGate = s.terminateGate
	process.waitErr = s.waitErr
	s.process = process
	s.mu.Unlock()
	if earlyExit != nil {
		process.exitOnce.Do(func() { process.done <- *earlyExit })
	}
	if s.startEntered != nil {
		s.startEntered <- struct{}{}
	}
	if s.startGate != nil {
		<-s.startGate
	}
	return process, nil
}
func (*fakeSupervisor) Close(context.Context) error { return nil }

type fakeProcess struct {
	blockMethod           string
	oversizedMethod       string
	errorMethod           string
	emptyMethod           string
	symbolCount           int
	exitBlocks            bool
	exitSeen              chan struct{}
	allowProcessExit      chan struct{}
	shutdownParams        chan json.RawMessage
	initializeParams      chan json.RawMessage
	blockInitialized      bool
	events                chan fakeRequest
	requests              chan string
	cancelled             chan struct{}
	stdinR                *io.PipeReader
	stdinW                *io.PipeWriter
	blockStdinWrite       atomic.Bool
	stdinWriteEntered     chan struct{}
	stdinWriteRelease     chan struct{}
	stdinWriteDone        chan struct{}
	stdinWriteEnteredOnce sync.Once
	stdinWriteReleaseOnce sync.Once
	stdinWriteDoneOnce    sync.Once
	stdoutR               *io.PipeReader
	stdoutW               *io.PipeWriter
	stderrR               *io.PipeReader
	stderrW               *io.PipeWriter
	done                  chan native.ProcessExit
	once                  sync.Once
	exitOnce              sync.Once
	terminates            atomic.Int32
	terminateErr          error
	terminateGate         <-chan struct{}
	waitErr               error
}

func newFakeProcess(blockMethod string) *fakeProcess {
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	errR, errW := io.Pipe()
	p := &fakeProcess{blockMethod: blockMethod, requests: make(chan string, 64), cancelled: make(chan struct{}, 1), stdinR: inR, stdinW: inW, stdinWriteEntered: make(chan struct{}), stdinWriteRelease: make(chan struct{}), stdinWriteDone: make(chan struct{}), stdoutR: outR, stdoutW: outW, stderrR: errR, stderrW: errW, done: make(chan native.ProcessExit, 1)}
	go p.serve()
	return p
}
func (p *fakeProcess) PID() int              { return 17 }
func (p *fakeProcess) Stdin() io.WriteCloser { return fakeStdinWriter{process: p} }

type fakeStdinWriter struct {
	process *fakeProcess
}

func (w fakeStdinWriter) Write(data []byte) (int, error) {
	blocked := w.process.blockStdinWrite.Load()
	if blocked {
		w.process.stdinWriteEnteredOnce.Do(func() { close(w.process.stdinWriteEntered) })
		<-w.process.stdinWriteRelease
		defer w.process.stdinWriteDoneOnce.Do(func() { close(w.process.stdinWriteDone) })
	}
	return w.process.stdinW.Write(data)
}

func (w fakeStdinWriter) Close() error       { return w.process.stdinW.Close() }
func (p *fakeProcess) Stdout() io.ReadCloser { return p.stdoutR }
func (p *fakeProcess) Stderr() io.ReadCloser { return p.stderrR }
func (p *fakeProcess) Wait(ctx context.Context) (native.ProcessExit, error) {
	if p.waitErr != nil {
		return native.ProcessExit{}, p.waitErr
	}
	select {
	case result := <-p.done:
		p.done <- result
		return result, nil
	case <-ctx.Done():
		return native.ProcessExit{}, ctx.Err()
	}
}
func (p *fakeProcess) Terminate(context.Context, time.Duration) error {
	p.terminates.Add(1)
	if p.terminateGate != nil {
		<-p.terminateGate
	}
	p.once.Do(func() {
		_ = p.stdinW.Close()
		p.stdinWriteEnteredOnce.Do(func() { close(p.stdinWriteEntered) })
		p.stdinWriteReleaseOnce.Do(func() { close(p.stdinWriteRelease) })
		_ = p.stdoutW.Close()
		_ = p.stderrW.Close()
		p.exitOnce.Do(func() { p.done <- native.ProcessExit{Code: intPointer(0)} })
	})
	return p.terminateErr
}
func (p *fakeProcess) serve() {
	codec := newLSPCodec()
	reader := bufio.NewReader(p.stdinR)
	for {
		var raw json.RawMessage
		if err := codec.ReadObject(reader, &raw); err != nil {
			return
		}
		var req struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
			Params json.RawMessage `json:"params"`
		}
		if json.Unmarshal(raw, &req) != nil {
			continue
		}
		select {
		case p.requests <- req.Method:
		default:
		}
		if p.events != nil {
			select {
			case p.events <- fakeRequest{Method: req.Method, ID: req.ID, Params: append(json.RawMessage(nil), req.Params...)}:
			default:
			}
		}
		if req.Method == "$/cancelRequest" {
			p.cancelled <- struct{}{}
			continue
		}
		if req.Method == "initialize" && p.initializeParams != nil {
			select {
			case p.initializeParams <- append(json.RawMessage(nil), req.Params...):
			default:
			}
		}
		if req.Method == "shutdown" && p.shutdownParams != nil {
			select {
			case p.shutdownParams <- append(json.RawMessage(nil), req.Params...):
			default:
			}
		}
		if req.Method == "exit" {
			if p.exitSeen != nil {
				select {
				case p.exitSeen <- struct{}{}:
				default:
				}
			}
			if p.exitBlocks {
				if p.allowProcessExit == nil {
					continue
				}
				<-p.allowProcessExit
			}
			p.exitOnce.Do(func() { p.done <- native.ProcessExit{Code: intPointer(0)} })
			return
		}
		if req.Method == p.oversizedMethod {
			_, _ = fmt.Fprintf(p.stdoutW, "Content-Length: %d\r\n\r\n", maxMessageBytes+1)
			continue
		}
		if req.Method == p.blockMethod || len(req.ID) == 0 {
			continue
		}
		var result any
		switch req.Method {
		case "initialize":
			if p.blockInitialized {
				p.blockStdinWrite.Store(true)
			}
			result = map[string]any{"capabilities": map[string]any{"definitionProvider": true, "workspaceSymbolProvider": true, "positionEncoding": "utf-8"}}
		case "textDocument/definition":
			result = []map[string]any{{"uri": "file:///tmp/target.go", "range": map[string]any{"start": map[string]int{"line": 2, "character": 4}}}}
		case "workspace/symbol":
			symbols := make([]map[string]any, p.symbolCount)
			for i := range symbols {
				symbols[i] = map[string]any{"name": fmt.Sprintf("Symbol%d", i), "kind": 1}
			}
			result = symbols
		case "java/classFileContents", "workspace/executeCommand":
			result = "class contents"
		case "shutdown":
			result = nil
		default:
			result = nil
		}
		response := map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(req.ID), "result": result}
		if req.Method == p.errorMethod {
			response = map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(req.ID), "error": map[string]any{"code": -1, "message": "secret server details"}}
		}
		if req.Method == p.emptyMethod {
			response = map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(req.ID), "result": ""}
		}
		if err := codec.WriteObject(p.stdoutW, response); err != nil {
			return
		}
	}
}

// Validate the JSON-RPC handshake, position encoding and shutdown path.
func TestClient_HandshakeDefinitionAndStop(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "sample.go")
	if err := os.WriteFile(file, []byte("a😀b\r\n"), 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	server := ServerConfig{ID: "go", Command: []string{"fake"}}
	client, err := Launch(context.Background(), server, dir, "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	if !client.IsAlive() {
		t.Fatal("initialized client is not alive")
	}
	if !client.Supports("textDocument/definition") {
		t.Fatal("definition capability not retained")
	}
	if err = client.Sync(file); err != nil {
		t.Fatal(err)
	}
	abs, err := filepath.Abs(file)
	if err != nil {
		t.Fatal(err)
	}
	client.mu.RLock()
	doc := client.documents[abs]
	encoding := client.positionEncoding
	client.mu.RUnlock()
	pos, err := documentPosition(doc.text, 1, 3, encoding)
	if err != nil {
		t.Fatal(err)
	}
	if pos.Character != 5 {
		t.Fatalf("UTF-8 position = %v", pos)
	}
	locations, err := client.Definition(context.Background(), file, 1, 1)
	if err != nil {
		t.Fatal(err)
	}
	if len(locations) != 1 || locations[0] != filepath.FromSlash("/tmp/target.go")+":3:5" {
		t.Fatalf("locations = %v", locations)
	}
	if err = client.Stop(100 * time.Millisecond); err != nil {
		t.Fatal(err)
	}
	if err = client.Stop(100 * time.Millisecond); err != nil {
		t.Fatal(err)
	}
	if err = client.Notify(context.Background(), "test/notification", nil); err == nil || err.Error() != "LSP client stopped" {
		t.Fatalf("notify after stop = %v", err)
	}
}

// Verifies timeout returns promptly and sends a cancellation notification.
func TestClient_RequestTimeoutSendsCancel(t *testing.T) {
	supervisor := &fakeSupervisor{blockMethod: "slow/request"}
	client, err := Launch(context.Background(), ServerConfig{ID: "fake", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Millisecond)
	defer cancel()
	err = client.Call(ctx, "slow/request", map[string]any{}, nil)
	var timeout *LspTimeoutError
	if !errors.As(err, &timeout) {
		t.Fatalf("call err=%v", err)
	}
	select {
	case <-supervisor.process.cancelled:
	case <-time.After(time.Second):
		t.Fatal("server did not receive $/cancelRequest")
	}
	if err := client.Stop(100 * time.Millisecond); err != nil {
		t.Fatal(err)
	}
}

func intPointer(value int) *int { return &value }

var _ native.ManagedProcess = (*fakeProcess)(nil)
var _ jsonrpc2.ObjectCodec = (*lspCodec)(nil)
