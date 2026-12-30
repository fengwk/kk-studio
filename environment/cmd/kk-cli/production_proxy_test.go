package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	runtimeapi "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/transport"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"google.golang.org/protobuf/proto"
)

// Verifies production uploads use the currently applied proxy, including removal.
func TestDynamicResourceUploaderUsesCurrentProxy(t *testing.T) {
	var firstRequests, secondRequests, directRequests int
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		directRequests++
		w.WriteHeader(http.StatusNoContent)
	}))
	defer target.Close()
	firstProxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		firstRequests++
		if request.Method != http.MethodPut || request.URL.Host == "" {
			t.Errorf("first proxy request method=%q URL=%q", request.Method, request.URL)
		}
		_, _ = io.Copy(io.Discard, request.Body)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer firstProxy.Close()
	secondProxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		secondRequests++
		if request.Method != http.MethodPut || request.URL.Host == "" {
			t.Errorf("second proxy request method=%q URL=%q", request.Method, request.URL)
		}
		_, _ = io.Copy(io.Discard, request.Body)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer secondProxy.Close()

	networks := newNetworkRuntimeStore(networkForTest(t, firstProxy.URL))
	defer func() {
		if err := networks.close(); err != nil {
			t.Errorf("close network runtime: %v", err)
		}
	}()
	uploader := dynamicResourceUploader{networks: networks, control: uploadProxyTestControl{url: target.URL}}
	if _, err := uploader.Upload(context.Background(), "9007199254740993", runtimeapi.ResultContent{Type: "binary", Bytes: []byte("payload"), MediaType: "application/octet-stream"}); err != nil {
		t.Fatalf("initial upload through proxy A: %v", err)
	}
	for _, proxyURL := range []*string{stringPointer(secondProxy.URL), nil} {
		policyURL := ""
		if proxyURL != nil {
			policyURL = *proxyURL
		}
		policy, err := transport.NewProxyPolicy(policyURL)
		if err != nil {
			t.Fatal(err)
		}
		cleanup, err := networks.publish(transport.NewNetworkRuntime(policy))
		if err != nil {
			t.Fatal(err)
		}
		if cleanup != nil {
			if err := cleanup(); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := uploader.Upload(context.Background(), "9007199254740993", runtimeapi.ResultContent{Type: "binary", Bytes: []byte("payload"), MediaType: "application/octet-stream"}); err != nil {
			t.Fatalf("upload with proxy %v: %v", proxyURL, err)
		}
	}
	if firstRequests != 1 || secondRequests != 1 || directRequests != 1 {
		t.Fatalf("requests: first proxy=%d second proxy=%d direct=%d, want 1 each", firstRequests, secondRequests, directRequests)
	}
}

// The former http.DefaultTransport delegated this first (direct) call to HTTP_PROXY.
// A fresh process isolates net/http's once-cached environment from other tests.
func TestHostMCPUsesCurrentCardProxy(t *testing.T) {
	const child = "KK_HOST_MCP_PROXY_TEST"
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if os.Getenv(child) != "1" {
		cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestHostMCPUsesCurrentCardProxy$")
		cmd.Env = append(os.Environ(), child+"=1")
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("MCP proxy test subprocess: %v\n%s", err, output)
		}
		return
	}

	var directRequests, cardRequests, envRequests atomic.Int32
	server := mcp.NewServer(&mcp.Implementation{Name: "proxy-test", Version: "1"}, nil)
	server.AddTool(&mcp.Tool{Name: "echo", InputSchema: json.RawMessage(`{"type":"object"}`)}, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: "connected"}}}, nil
	})
	handler := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return server }, nil)
	listen := func(proxy bool, counter *atomic.Int32) string {
		peer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
			counter.Add(1)
			if req.URL.IsAbs() != proxy {
				t.Errorf("absolute request target = %v, want %v", req.URL.IsAbs(), proxy)
			}
			// The proxy and direct paths reach the same stateful MCP endpoint.
			req.Host = "localhost"
			handler.ServeHTTP(w, req)
		}))
		t.Cleanup(peer.Close)
		return peer.URL
	}
	endpoint, err := url.Parse(listen(false, &directRequests))
	if err != nil {
		t.Fatal(err)
	}
	// Keep the connection local while avoiding net/http's literal localhost bypass.
	endpoint.Host = net.JoinHostPort("LOCALHOST", endpoint.Port())
	cardProxy := listen(true, &cardRequests)
	envProxy := listen(true, &envRequests)
	t.Setenv("HTTP_PROXY", envProxy)
	t.Setenv("NO_PROXY", "")
	t.Setenv("no_proxy", "")
	t.Setenv("REQUEST_METHOD", "")
	if proxy, err := http.ProxyFromEnvironment(&http.Request{URL: endpoint}); err != nil || proxy == nil || proxy.String() != envProxy {
		t.Fatalf("fixture must select the environment proxy, got %v, %v", proxy, err)
	}

	networks := networkStoreForTest(t, "")
	manager := hostmcp.New(ctx, networks, nil)
	t.Cleanup(manager.Close)
	manager.SetAuthority(func() hostmcp.AuthorityStatus { return hostmcp.AuthorityStatus{Ready: true, Epoch: 1} })
	manager.Publish([]*protocol.McpServer{{Id: "srv", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: endpoint.String()}}}})
	for _, proxy := range []string{"", cardProxy, ""} {
		cleanup, err := networks.publish(networkForTest(t, proxy))
		if err != nil {
			t.Fatal(err)
		}
		directBefore, cardBefore := directRequests.Load(), cardRequests.Load()
		result, err := manager.HandleAuthorized(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"srv", "--tool", "echo"}}, func(context.Context) error { return nil })
		var decoded struct {
			Contents []struct{ Text string }
		}
		if err != nil || json.Unmarshal(result, &decoded) != nil || len(decoded.Contents) != 1 || decoded.Contents[0].Text != "connected" {
			t.Fatalf("MCP call with card proxy %q = %s, %v", proxy, result, err)
		}
		if err := cleanup(); err != nil {
			t.Fatal(err)
		}
		direct, card, env := directRequests.Load()-directBefore, cardRequests.Load()-cardBefore, envRequests.Load()
		if env != 0 || (direct > 0) != (proxy == "") || (card > 0) != (proxy != "") {
			t.Fatalf("card proxy %q: requests direct=%d, card=%d, environment=%d", proxy, direct, card, env)
		}
	}
}

func TestMCPNetworkLeaseFollowsResponseBody(t *testing.T) {
	resume := make(chan struct{})
	peer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		_, _ = io.WriteString(w, "first")
		if err := http.NewResponseController(w).Flush(); err != nil {
			t.Error(err)
			return
		}
		select {
		case <-resume:
			_, _ = io.WriteString(w, "second")
		case <-req.Context().Done():
		}
	}))
	t.Cleanup(peer.Close)
	networks := networkStoreForTest(t, "")
	previous := networks.current
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, peer.URL, nil)
	if err != nil {
		t.Fatal(err)
	}
	resp, err := networks.RoundTrip(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	cleanup, err := networks.publish(networkForTest(t, ""))
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-previous.drained:
		t.Fatal("old network drained before the streaming body closed")
	default:
	}
	close(resume)
	if got, err := io.ReadAll(resp.Body); err != nil || string(got) != "firstsecond" {
		t.Fatalf("stream across network switch = %q, %v", got, err)
	}
	if err := resp.Body.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-previous.drained:
	case <-ctx.Done():
		t.Fatal("old network lease not released on body close")
	}
	if err := cleanup(); err != nil {
		t.Fatal(err)
	}
}

func TestNetworkShutdownCancelsCurrentExchange(t *testing.T) {
	entered := make(chan struct{})
	peer := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, req *http.Request) {
		close(entered)
		<-req.Context().Done()
	}))
	defer peer.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	networks := networkStoreForTest(t, "")
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, peer.URL, nil)
	if err != nil {
		t.Fatal(err)
	}
	exchange := make(chan error, 1)
	go func() {
		_, err := networks.RoundTrip(req)
		exchange <- err
	}()
	select {
	case <-entered:
	case <-ctx.Done():
		t.Fatal("request did not reach peer")
	}
	closed := make(chan error, 1)
	go func() { closed <- networks.close() }()
	select {
	case err := <-closed:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("shutdown waited for the request instead of cancelling it")
	}
	if err := <-exchange; !errors.Is(err, context.Canceled) || ctx.Err() != nil {
		t.Fatalf("exchange error=%v, caller context=%v", err, ctx.Err())
	}
}

func networkStoreForTest(t *testing.T, proxyURL string) *networkRuntimeStore {
	t.Helper()
	networks := newNetworkRuntimeStore(networkForTest(t, proxyURL))
	t.Cleanup(func() {
		if err := networks.close(); err != nil {
			t.Errorf("close network runtime: %v", err)
		}
	})
	return networks
}

func networkForTest(t *testing.T, proxyURL string) *transport.NetworkRuntime {
	t.Helper()
	policy, err := transport.NewProxyPolicy(proxyURL)
	if err != nil {
		t.Fatal(err)
	}
	return transport.NewNetworkRuntime(policy)
}

type uploadProxyTestControl struct {
	url string
}

func (c uploadProxyTestControl) RequestTicket(_ context.Context, _ string, request *protocol.ResourceUploadRequest) (*protocol.ResourceUploadTicket, error) {
	transferID := request.GetTransferId()
	method := http.MethodPut
	expiresAt := time.Now().Add(time.Hour).UnixMilli()
	return &protocol.ResourceUploadTicket{
		TransferId: &transferID,
		State:      protocol.TicketState_TICKET_PENDING,
		UploadId:   proto.Int64(9007199254740994),
		PresignedPut: &protocol.PresignedPut{
			Method:           &method,
			Url:              &c.url,
			ExpiresAtEpochMs: &expiresAt,
		},
	}, nil
}

func (c uploadProxyTestControl) Commit(_ context.Context, _ string, transferID string, uploadID int64) (*protocol.ResourceUploadTicket, error) {
	return &protocol.ResourceUploadTicket{TransferId: &transferID, State: protocol.TicketState_TICKET_READY, UploadId: &uploadID}, nil
}

func stringPointer(value string) *string { return &value }
