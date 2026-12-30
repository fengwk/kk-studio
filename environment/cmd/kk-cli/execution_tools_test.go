package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestExecutionToolsAuthorizesMCPAndMaterializesManagedResults(t *testing.T) {
	longText := strings.Repeat("long MCP text", tempLongTextLimit/(len("long MCP text"))+1)
	binaryData := []byte{0x00, 0x01, 0x7f, 0xff}
	mcpServer := mcp.NewServer(&mcp.Implementation{Name: "execution-tools-test", Version: "1"}, nil)
	mcpServer.AddTool(&mcp.Tool{
		Name: "outputs", Description: "return text and binary output",
		InputSchema: json.RawMessage(`{"type":"object","properties":{"count":{"anyOf":[{"type":"integer"},{"type":"null"}]},"active":{"oneOf":[{"type":"boolean"},{"type":"null"}]}}}`),
	}, func(_ context.Context, req *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		var args map[string]json.RawMessage
		if err := json.Unmarshal(req.Params.Arguments, &args); err != nil || string(args["count"]) != "12" || string(args["active"]) != "false" {
			t.Errorf("MCP peer did not receive numeric and boolean arguments: %s, %v", req.Params.Arguments, err)
			return nil, errors.New("invalid test tool arguments")
		}
		return &mcp.CallToolResult{Content: []mcp.Content{
			&mcp.TextContent{Text: "short text"},
			&mcp.TextContent{Text: longText},
			&mcp.ImageContent{Data: binaryData, MIMEType: "image/png"},
		}}, nil
	})
	server := httptest.NewServer(mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server {
		return mcpServer
	}, nil))
	defer server.Close()

	manager := hostmcp.New(context.Background(), networkStoreForTest(t, ""), nil)
	defer manager.Close()
	manager.SetAuthority(func() hostmcp.AuthorityStatus { return hostmcp.AuthorityStatus{Ready: true, Epoch: 1} })
	manager.Publish([]*protocol.McpServer{{Id: "local", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	workspace := t.TempDir()
	cardDir := t.TempDir()
	storage, err := temp.Open(cardDir, e2eDeploymentID, e2eEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	var forwarded atomic.Int32
	handler := executionTools(func(_ context.Context, _ executionipc.Identity, req executionipc.Request) (json.RawMessage, error) {
		if req.Operation != "cli.capabilities" || len(req.Args) != 0 {
			t.Error("unexpected execution forward")
		}
		forwarded.Add(1)
		return json.RawMessage(`{"operations":["mcp.call"]}`), nil
	}, nil, nil, manager, nil, storage)

	registry := &executionipc.Registry{}
	identity := executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: workspace}
	handle, _, err := registry.Issue(t.Context(), identity)
	if err != nil {
		t.Fatal(err)
	}
	ipc, err := executionipc.Listen(registry, handler, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	parameters, _, err := normalizeMCPParameters([]string{"--count=12", "--active", "false"}, nil, false)
	if err != nil {
		t.Fatal(err)
	}
	result, err := executionipc.Call(ctx, ipc.Addr(), handle, executionipc.Request{
		Operation: executionipc.MCPCall, Args: append([]string{"local", "--tool", "outputs"}, parameters...),
	})
	if err != nil {
		t.Fatal(err)
	}
	if forwarded.Load() != 2 {
		t.Fatal("missing discovery or call authorization")
	}
	if _, err := executionipc.Call(ctx, ipc.Addr(), handle, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"local"}}); !errors.Is(err, executionipc.ErrForbidden) {
		t.Fatalf("host list with call-only grant: %v", err)
	}
	var envelope struct {
		Contents []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		} `json:"contents"`
		Error bool `json:"error"`
	}
	if err := json.Unmarshal(result, &envelope); err != nil {
		t.Fatal(err)
	}
	if envelope.Error || len(envelope.Contents) != 3 || envelope.Contents[0].Text != "short text" {
		t.Fatalf("unexpected materialized result: %s", result)
	}
	if envelope.Contents[1].Type != "text" || envelope.Contents[2].Type != "text" {
		t.Fatalf("large and binary contents should be represented by managed paths: %s", result)
	}
	if filepath.Ext(envelope.Contents[1].Text) != ".txt" || filepath.Ext(envelope.Contents[2].Text) != ".png" {
		t.Fatalf("unexpected managed output paths: %q, %q", envelope.Contents[1].Text, envelope.Contents[2].Text)
	}
	gotText, err := os.ReadFile(envelope.Contents[1].Text)
	if err != nil || string(gotText) != longText {
		t.Fatalf("managed text output differs: read err %v, bytes %d", err, len(gotText))
	}
	gotBinary, err := os.ReadFile(envelope.Contents[2].Text)
	if err != nil || string(gotBinary) != string(binaryData) {
		t.Fatalf("managed binary output differs: %x, %v", gotBinary, err)
	}

	if _, err := executionipc.Call(ctx, ipc.Addr(), "", executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"local", "--tool", "outputs"}}); err != executionipc.ErrExecutionRequired {
		t.Fatalf("MCP call without execution handle error = %v, want execution required", err)
	}
}

// Exercise authority rejection, grace, and loss after dispatch across the CLI, IPC and real MCP peer.
func TestExecutionToolsTransportsMCPAuthorityFailureThroughIPC(t *testing.T) {
	var calls atomic.Int32
	started := make(chan struct{}, 1)
	release := make(chan struct{})
	mcpServer := mcp.NewServer(&mcp.Implementation{Name: "execution-authority-test", Version: "1"}, nil)
	mcpServer.AddTool(&mcp.Tool{Name: "echo", InputSchema: json.RawMessage(`{"type":"object"}`)}, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		calls.Add(1)
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: "authorized"}}}, nil
	})
	mcpServer.AddTool(&mcp.Tool{Name: "interrupt", InputSchema: json.RawMessage(`{"type":"object"}`)}, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		calls.Add(1)
		select {
		case started <- struct{}{}:
		default:
		}
		<-release
		return &mcp.CallToolResult{}, nil
	})
	server := httptest.NewServer(mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return mcpServer }, &mcp.StreamableHTTPOptions{JSONResponse: true}))
	defer server.Close()
	defer close(release)

	manager := hostmcp.New(context.Background(), networkStoreForTest(t, ""), nil)
	defer manager.Close()
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	bus := newExecutionAuthorityBus()
	manager.SetAuthority(bus.Status)
	var checks atomic.Int32
	handler := executionTools(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		switch checks.Add(1) {
		case 1, 3:
			return json.RawMessage(`{"operations":["mcp.list"]}`), nil
		default:
			return json.RawMessage(`{"operations":["mcp.call"]}`), nil
		}
	}, nil, nil, manager, nil, nil)
	registry := &executionipc.Registry{}
	handle, _, err := registry.Issue(t.Context(), executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	ipc, err := executionipc.Listen(registry, handler, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()
	t.Setenv(executionipc.AddressEnv, ipc.Addr())
	t.Setenv(executionipc.HandleEnv, handle)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	request := executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}}

	if _, err := executionipc.Call(ctx, ipc.Addr(), handle, request); !errors.Is(err, executionipc.ErrAuthorityUnavailable) {
		t.Fatalf("MCP call without authority error = %v, want explicit authority unavailable", err)
	}
	bus.Set(hostmcp.AuthorityStatus{Epoch: 1, DisconnectedAt: time.Now().Add(-executionipc.AuthorityGracePeriod)})
	err = run(ctx, []string{"mcp", "call", "srv", "--tool", "echo"}, io.Discard, nil)
	var cliErr *toolcli.CLIError
	if !errors.As(err, &cliErr) || !strings.Contains(cliErr.Issue, "tool was not executed") || strings.Contains(cliErr.Issue, "unknown") {
		t.Errorf("expired authority diagnostic = %v, want definitely not executed", err)
	}
	if got := calls.Load(); got != 0 {
		t.Fatalf("MCP server received %d unauthorized calls", got)
	}

	bus.Set(hostmcp.AuthorityStatus{Epoch: 2, Ready: true})
	for _, want := range []int32{1, 3} { // READ only, then revoked between discovery and invocation.
		if _, err := executionipc.Call(ctx, ipc.Addr(), handle, request); !errors.Is(err, executionipc.ErrForbidden) || checks.Load() != want || calls.Load() != 0 {
			t.Fatalf("denied call: err=%v checks=%d calls=%d", err, checks.Load(), calls.Load())
		}
	}
	bus.Set(hostmcp.AuthorityStatus{Epoch: 2, DisconnectedAt: time.Now()})
	var out bytes.Buffer
	err = run(ctx, []string{"mcp", "call", "srv", "--tool", "echo"}, &out, nil)
	if err != nil || out.String() != "authorized\n" || calls.Load() != 1 {
		t.Fatalf("MCP result within grace = %q, error = %v, server calls = %d", out.String(), err, calls.Load())
	}

	done := make(chan error, 1)
	go func() { done <- run(ctx, []string{"mcp", "call", "srv", "--tool", "interrupt"}, io.Discard, nil) }()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("MCP peer did not receive the tool call")
	}
	server.CloseClientConnections()
	select {
	case err := <-done:
		var cliErr *toolcli.CLIError
		if !errors.As(err, &cliErr) || cliErr.Issue != toolcli.ToolResultUnknown || calls.Load() != 2 || ctx.Err() != nil {
			t.Fatalf("MCP result after peer disconnected = %v, server calls = %d", err, calls.Load())
		}
	case <-ctx.Done():
		t.Fatal("CLI did not report a result after disconnect")
	}
}

type executionAuthorityBus struct {
	mu      sync.RWMutex
	status  hostmcp.AuthorityStatus
	changed chan struct{}
}

func newExecutionAuthorityBus() *executionAuthorityBus {
	changed := make(chan struct{})
	return &executionAuthorityBus{status: hostmcp.AuthorityStatus{Epoch: 1, Changed: changed}, changed: changed}
}

func (b *executionAuthorityBus) Status() hostmcp.AuthorityStatus {
	b.mu.RLock()
	defer b.mu.RUnlock()
	return b.status
}

func (b *executionAuthorityBus) Set(status hostmcp.AuthorityStatus) {
	b.mu.Lock()
	defer b.mu.Unlock()
	close(b.changed)
	b.changed = make(chan struct{})
	status.Changed = b.changed
	b.status = status
}

const tempLongTextLimit = 64 << 10

func TestExecutionToolsReportsPluginDownloadFailureAsIssue(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "wrong")
	}))
	defer server.Close()
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
	storage, err := temp.Open(t.TempDir(), e2eDeploymentID, e2eEnvironmentID)
	if err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256([]byte("right"))
	handler := executionTools(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		return json.RawMessage(`{"contents":[{"type":"download","url":"` + server.URL + `","headers":{},"size":"5","sha256":"` + hex.EncodeToString(digest[:]) + `","mimeType":"text/plain"}],"error":false}`), nil
	}, nil, networks, nil, nil, storage)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	result, err := handler(ctx, executionipc.Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: t.TempDir()}, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"user:demo", "--tool", "run"}})
	if err != nil || string(result) != `{"issue":"the tool finished, but its result could not be saved; the call was not retried"}` {
		t.Fatalf("download failure result = %s, %v", result, err)
	}
}
