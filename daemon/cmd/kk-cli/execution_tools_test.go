package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/hostmcp"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestExecutionToolsAuthorizesMCPAndMaterializesManagedResults(t *testing.T) {
	longText := strings.Repeat("long MCP text", tempLongTextLimit/(len("long MCP text"))+1)
	binaryData := []byte{0x00, 0x01, 0x7f, 0xff}
	mcpServer := mcp.NewServer(&mcp.Implementation{Name: "execution-tools-test", Version: "1"}, nil)
	mcpServer.AddTool(&mcp.Tool{
		Name: "outputs", Description: "return text and binary output",
		InputSchema: json.RawMessage(`{"type":"object"}`),
	}, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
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

	manager := hostmcp.New(context.Background())
	defer manager.Close()
	manager.SetAuthority(func() hostmcp.AuthorityStatus { return hostmcp.AuthorityStatus{Ready: true, Epoch: 1} })
	manager.Publish([]*protocol.McpServer{{Id: "local", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	workspace := t.TempDir()
	cardDir := t.TempDir()
	storage, err := temp.Open(cardDir, uuid.New())
	if err != nil {
		t.Fatal(err)
	}
	var forwarded atomic.Int32
	handler := executionTools(func(context.Context, executionipc.Identity, executionipc.Request) (json.RawMessage, error) {
		forwarded.Add(1)
		return json.RawMessage(`{"forwarded":true}`), nil
	}, nil, nil, manager, storage)

	registry := &executionipc.Registry{}
	identity := executionipc.Identity{ExecutionID: "execution", TurnID: "turn", CWD: workspace}
	handle, err := registry.Issue(identity, executionipc.MCPCall)
	if err != nil {
		t.Fatal(err)
	}
	defer registry.Revoke(handle)
	ipc, err := executionipc.Listen(registry, handler)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	result, err := executionipc.Call(ctx, ipc.Addr(), handle, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"local.outputs"}})
	if err != nil {
		t.Fatal(err)
	}
	if forwarded.Load() != 0 {
		t.Fatal("MCP operation was forwarded instead of handled by host MCP")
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

	if _, err := executionipc.Call(ctx, ipc.Addr(), handle, executionipc.Request{Operation: executionipc.MCPList}); err != executionipc.ErrForbidden {
		t.Fatalf("unauthorized MCP operation error = %v, want forbidden", err)
	}
	if _, err := executionipc.Call(ctx, ipc.Addr(), "", executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"local.outputs"}}); err != executionipc.ErrExecutionRequired {
		t.Fatalf("MCP call without execution handle error = %v, want execution required", err)
	}
}

func TestExecutionToolsTransportsMCPAuthorityFailureThroughIPC(t *testing.T) {
	var calls atomic.Int32
	mcpServer := mcp.NewServer(&mcp.Implementation{Name: "execution-authority-test", Version: "1"}, nil)
	mcpServer.AddTool(&mcp.Tool{Name: "echo", InputSchema: json.RawMessage(`{"type":"object"}`)}, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		calls.Add(1)
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: "authorized"}}}, nil
	})
	server := httptest.NewServer(mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return mcpServer }, nil))
	defer server.Close()

	manager := hostmcp.New(context.Background())
	defer manager.Close()
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	bus := newExecutionAuthorityBus()
	manager.SetAuthority(bus.Status)
	handler := executionTools(nil, nil, nil, manager, nil)
	registry := &executionipc.Registry{}
	handle, err := registry.Issue(executionipc.Identity{ExecutionID: "execution", TurnID: "turn", CWD: t.TempDir()}, executionipc.MCPCall)
	if err != nil {
		t.Fatal(err)
	}
	defer registry.Revoke(handle)
	ipc, err := executionipc.Listen(registry, handler)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()
	request := executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv.echo"}}

	if _, err := executionipc.Call(context.Background(), ipc.Addr(), handle, request); !errors.Is(err, executionipc.ErrAuthorityUnavailable) {
		t.Fatalf("MCP call without authority error = %v, want explicit authority unavailable", err)
	}
	if got := calls.Load(); got != 0 {
		t.Fatalf("MCP server received %d unauthorized calls", got)
	}

	bus.Set(hostmcp.AuthorityStatus{Ready: true, Epoch: 1})
	result, err := executionipc.Call(context.Background(), ipc.Addr(), handle, request)
	if err != nil {
		t.Fatalf("MCP call after authority READY error = %v", err)
	}
	if string(result) != `{"contents":[{"type":"text","text":"authorized"}],"error":false}` || calls.Load() != 1 {
		t.Fatalf("authorized IPC/MCP result = %s, server calls=%d", result, calls.Load())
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
