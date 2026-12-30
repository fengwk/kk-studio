package hostmcp

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Handle uses the configured Studio authority for admission and continuously watches it for expiry.
func (m *Manager) Handle(ctx context.Context, request executionipc.Request) (json.RawMessage, error) {
	return m.HandleAuthorized(ctx, request, func(context.Context) error { return nil })
}

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "__native-helper" {
		os.Exit(native.HelperMain(os.Args[2:]))
	}
	os.Exit(m.Run())
}

const helperServerEnv = "KK_STUDIO_MCP_STDIO_TEST_SERVER"
const helperCloseStderrEnv = "KK_STUDIO_MCP_CLOSE_STDERR"
const helperLoginEnv = "KK_STUDIO_MCP_LOGIN_ENV"
const helperSampledEnv = "KK_STUDIO_MCP_SAMPLED_ENV"

// TestMCPStdioServer runs in a supervised subprocess for stdio tests.
func TestMCPStdioServer(t *testing.T) {
	if os.Getenv(helperServerEnv) != "1" {
		return
	}
	closeStderr := os.Getenv(helperCloseStderrEnv) == "1"
	var calls atomic.Int32
	server := mcp.NewServer(&mcp.Implementation{Name: "hostmcp-test", Version: "1"}, nil)
	server.AddTool(&mcp.Tool{
		Name: "inspect", Description: "echo typed arguments and call sequence",
		InputSchema: json.RawMessage(`{"type":"object","properties":{"label":{"type":"string"},"count":{"type":"integer"},"enabled":{"type":"boolean"}},"required":["label","count","enabled"]}`),
	}, func(_ context.Context, request *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		var got map[string]any
		if err := json.Unmarshal(request.Params.Arguments, &got); err != nil {
			return nil, err
		}
		sequence := calls.Add(1)
		if closeStderr && sequence == 1 {
			if err := os.Stderr.Close(); err != nil {
				return nil, err
			}
		}
		got["sequence"] = sequence
		got["environment"] = os.Getenv(helperLoginEnv)
		got["sampled"] = os.Getenv(helperSampledEnv)
		got["cwd"], _ = os.Getwd()
		data, err := json.Marshal(got)
		if err != nil {
			return nil, err
		}
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: string(data)}}}, nil
	})
	if err := server.Run(context.Background(), &mcp.StdioTransport{}); err != nil {
		t.Fatalf("stdio MCP server: %v", err)
	}
}

func TestManagerStdioDiscoveryCoercionAndSessionReuse(t *testing.T) {
	cwd, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.SetLoginEnvironment([]string{"PATH=" + filepath.Dir(os.Args[0]), "HOME=" + cwd, helperLoginEnv + "=sampled", helperSampledEnv + "=old"})
	manager.Publish([]*protocol.McpServer{{
		Id: "local",
		Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{
			Command: []string{filepath.Base(os.Args[0]), "-test.run=^TestMCPStdioServer$"},
			Env:     map[string]string{helperServerEnv: "1", helperLoginEnv: "secret"},
			Cwd:     "~",
		}},
	}})

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	listed, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"local"}})
	if err != nil {
		t.Fatal(err)
	}
	var discovery struct {
		Server string `json:"server"`
		Tools  []struct {
			Name        string          `json:"name"`
			Description string          `json:"description"`
			Schema      json.RawMessage `json:"inputSchema"`
		} `json:"tools"`
	}
	if err := json.Unmarshal(listed, &discovery); err != nil {
		t.Fatal(err)
	}
	if len(discovery.Tools) != 1 || discovery.Server != "local" || discovery.Tools[0].Name != "inspect" || discovery.Tools[0].Description == "" {
		t.Fatalf("unexpected discovery response: %s", listed)
	}
	var schema map[string]any
	if err := json.Unmarshal(discovery.Tools[0].Schema, &schema); err != nil || schema["type"] != "object" {
		t.Fatalf("invalid discovered schema %s: %v", discovery.Tools[0].Schema, err)
	}

	for sequence := int32(1); sequence <= 2; sequence++ {
		result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall,
			Args: []string{"local", "--tool", "inspect", "--label", "001", "--count", "42", "--enabled", "true"}})
		if err != nil {
			t.Fatal(err)
		}
		var envelope struct {
			Contents []struct {
				Text string `json:"text"`
			} `json:"contents"`
		}
		if err := json.Unmarshal(result, &envelope); err != nil || len(envelope.Contents) != 1 {
			t.Fatalf("invalid tool response %s: %v", result, err)
		}
		var got map[string]any
		if err := json.Unmarshal([]byte(envelope.Contents[0].Text), &got); err != nil {
			t.Fatal(err)
		}
		want := map[string]any{"label": "001", "count": float64(42), "enabled": true, "sequence": float64(sequence), "environment": "secret", "sampled": "old", "cwd": cwd}
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("call %d arguments/result = %#v, want %#v", sequence, got, want)
		}
	}

	manager.SetLoginEnvironment([]string{"PATH=" + filepath.Dir(os.Args[0]), "HOME=" + cwd, helperLoginEnv + "=sampled", helperSampledEnv + "=new"})
	result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall,
		Args: []string{"local", "--tool", "inspect", "--label", "001", "--count", "42", "--enabled", "true"}})
	if err != nil {
		t.Fatal(err)
	}
	var refreshed map[string]any
	if err := json.Unmarshal([]byte(firstText(t, result)), &refreshed); err != nil {
		t.Fatal(err)
	}
	if refreshed["sampled"] != "new" || refreshed["sequence"] != float64(1) {
		t.Fatalf("MCP operation after login resample = %#v, want fresh server environment and session", refreshed)
	}
}

func TestManagerStdioUnavailableUntilLoginEnvironmentIsInstalled(t *testing.T) {
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.Publish([]*protocol.McpServer{{
		Id: "local",
		Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{
			Command: []string{executable, "-test.run=^TestMCPStdioServer$"},
			Env:     map[string]string{helperServerEnv: "1"},
		}},
	}})

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"local"}}); !errors.Is(err, executionipc.ErrUnavailable) {
		t.Fatalf("MCP list before login environment sample = %v, want unavailable", err)
	}
}

func TestManagerStreamableHTTPDiscoveryAndCall(t *testing.T) {
	server := newMCPHTTPServer(t, func(_ context.Context, request *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		var input map[string]any
		if err := json.Unmarshal(request.Params.Arguments, &input); err != nil {
			return nil, err
		}
		return textResult("http:" + input["name"].(string)), nil
	})
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.Publish([]*protocol.McpServer{{Id: "remote", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	listed, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"remote"}})
	if err != nil || !json.Valid(listed) {
		t.Fatalf("HTTP discovery = %s, %v", listed, err)
	}
	result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"remote", "--tool", "echo", "--name", "works"}})
	if err != nil {
		t.Fatal(err)
	}
	if text := firstText(t, result); text != "http:works" {
		t.Fatalf("HTTP tool text = %q, want http:works", text)
	}
}

func TestPublishKeepsInFlightCallOnItsConfiguration(t *testing.T) {
	entered := make(chan struct{})
	release := make(chan struct{})
	oldServer := newMCPHTTPServer(t, func(ctx context.Context, _ *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		close(entered)
		select {
		case <-release:
			return textResult("old configuration"), nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	})
	newServer := newMCPHTTPServer(t, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		return textResult("new configuration"), nil
	})
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	settings := func(url string) []*protocol.McpServer {
		return []*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: url}}}}
	}
	manager.Publish(settings(oldServer.URL))
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	oldResult := make(chan json.RawMessage, 1)
	oldErr := make(chan error, 1)
	go func() {
		result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
		oldResult <- result
		oldErr <- err
	}()
	select {
	case <-entered:
	case <-ctx.Done():
		t.Fatal("old MCP call did not enter its handler")
	}
	manager.Publish(settings(newServer.URL))
	newResult, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
	if err != nil || firstText(t, newResult) != "new configuration" {
		t.Fatalf("new call = %s, %v", newResult, err)
	}
	close(release)
	if err := <-oldErr; err != nil {
		t.Fatal(err)
	}
	if got := firstText(t, <-oldResult); got != "old configuration" {
		t.Fatalf("in-flight call used %q, want old configuration", got)
	}
}

func newTestManager(t *testing.T) *Manager {
	t.Helper()
	supervisor, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := supervisor.Close(context.Background()); err != nil {
			t.Error(err)
		}
	})
	return newTestManagerWithSupervisor(t, supervisor)
}

func newTestManagerWithSupervisor(t *testing.T, supervisor native.Supervisor) *Manager {
	t.Helper()
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	client := policy.HTTPClient()
	t.Cleanup(client.CloseIdleConnections)
	return New(context.Background(), client.Transport, supervisor)
}

func newMCPHTTPServer(t *testing.T, handler mcp.ToolHandler) *httptest.Server {
	t.Helper()
	server := mcp.NewServer(&mcp.Implementation{Name: "hostmcp-test", Version: "1"}, nil)
	server.AddTool(&mcp.Tool{
		Name: "echo", Description: "echo request",
		InputSchema: json.RawMessage(`{"type":"object","properties":{"name":{"type":"string"}}}`),
	}, handler)
	// One server instance supports successive initialized streamable-HTTP sessions.
	httpServer := httptest.NewServer(mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server {
		return server
	}, nil))
	t.Cleanup(httpServer.Close)
	return httpServer
}

func textResult(text string) *mcp.CallToolResult {
	return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: text}}}
}

func firstText(t *testing.T, result json.RawMessage) string {
	t.Helper()
	var envelope struct {
		Contents []struct {
			Text string `json:"text"`
		} `json:"contents"`
	}
	if err := json.Unmarshal(result, &envelope); err != nil {
		t.Fatalf("decode MCP result %s: %v", result, err)
	}
	if len(envelope.Contents) == 0 {
		t.Fatalf("MCP result has no contents: %s", result)
	}
	return envelope.Contents[0].Text
}

func TestManagerRediscoversExpiredHTTPSession(t *testing.T) {
	backend := mcp.NewServer(&mcp.Implementation{Name: "expiry", Version: "1"}, nil)
	var expired atomic.Bool
	var rejected atomic.Int32
	var initialized atomic.Int32
	// Force the client to finish both discoveries before the handlers record
	// their flushed responses. An assertion in the test body would race them.
	releaseResponses := make(chan struct{})
	defer close(releaseResponses)
	handler := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return backend }, nil)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost {
			if r.Header.Get("Mcp-Session-Id") != "" && expired.CompareAndSwap(true, false) {
				rejected.Add(1)
				w.WriteHeader(http.StatusNotFound)
				return
			}
		}
		handler.ServeHTTP(w, r)
		if r.Method == http.MethodPost && r.Header.Get("Mcp-Session-Id") == "" && w.Header().Get("Mcp-Session-Id") != "" {
			<-releaseResponses
			initialized.Add(1)
		}
	}))
	t.Cleanup(func() {
		// Join the handlers before checking the final response counts.
		server.Close()
		if initialized.Load() != 2 || rejected.Load() != 1 {
			t.Errorf("initialized=%d, rejected=%d; want 2, 1", initialized.Load(), rejected.Load())
		}
	})
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	request := executionipc.Request{Operation: executionipc.MCPList, Args: []string{"srv"}}
	if _, err := manager.Handle(ctx, request); err != nil {
		t.Fatal(err)
	}
	expired.Store(true)
	if _, err := manager.Handle(ctx, request); err != nil {
		t.Fatal(err)
	}
}

func TestManagerRejectsRevocationAfterDiscovery(t *testing.T) {
	var calls atomic.Int32
	server := newMCPHTTPServer(t, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		calls.Add(1)
		return textResult("not allowed"), nil
	})
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.Publish([]*protocol.McpServer{{Id: "a.b", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	checks := 0
	_, err := manager.HandleAuthorized(t.Context(), executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"a.b", "--tool", "echo"}}, func(context.Context) error {
		checks++
		if checks > 1 {
			return executionipc.ErrForbidden
		}
		return nil
	})
	if !errors.Is(err, executionipc.ErrForbidden) || checks != 2 || calls.Load() != 0 {
		t.Fatalf("checks=%d calls=%d err=%v", checks, calls.Load(), err)
	}
}

func TestManagerDoesNotReplayProtocolErrorFromToolCall(t *testing.T) {
	var calls atomic.Int32
	server := newMCPHTTPServer(t, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		calls.Add(1)
		return nil, errors.New("indeterminate tool failure")
	})
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
	if err != nil || string(result) != `{"issue":"tool result is unknown; call was not retried"}` {
		t.Fatalf("protocol-error response = %s, %v", result, err)
	}
	if got := calls.Load(); got != 1 {
		t.Fatalf("tool was invoked %d times, want exactly once", got)
	}
}

func TestManagerReturnsMCPToolErrorContent(t *testing.T) {
	server := newMCPHTTPServer(t, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: "sign in again"}}, IsError: true}, nil
	})
	manager := newTestManager(t)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: server.URL}}}})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}})
	if err != nil || string(result) != `{"contents":[{"type":"text","text":"sign in again"}],"error":true}` {
		t.Fatalf("tool error response = %s, %v", result, err)
	}
}
