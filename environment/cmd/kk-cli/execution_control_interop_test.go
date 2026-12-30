//go:build linux || darwin

package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/coding"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Java owns one authenticated-session fixture; this peer uses the real runtime, IPC and shell.
func TestExecutionControlPeer(t *testing.T) {
	address := os.Getenv("KK_EXECUTION_TEST_CONTROL")
	if address == "" {
		t.Skip("run with the Java execution control interop test")
	}
	binary := os.Getenv("KK_EXECUTION_TEST_CLI")
	environment, err := id.Parse(os.Getenv("KK_EXECUTION_TEST_ENVIRONMENT"))
	if err != nil {
		t.Fatal(err)
	}
	data, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(data); err != nil {
		t.Fatal(err)
	}
	deployment := os.Getenv("KK_EXECUTION_TEST_DEPLOYMENT_ID")
	initial, err := config.LoadCardConfig(data, distribution, environment, deployment, "https://studio.example", "studio-test-key")
	if err != nil {
		t.Fatal(err)
	}
	storage, err := temp.Open(data, deployment, environment)
	if err != nil {
		t.Fatal(err)
	}
	processes, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer processes.Close(context.Background())
	host, err := daemonruntime.DetectHostInfo()
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	registry := new(executionipc.Registry)
	forwarder := new(executionForwarder)
	ipc, err := executionipc.Listen(registry, forwarder.call, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()
	load := func(ctx context.Context, bash string) ([]string, error) {
		return loadLoginEnvironment(ctx, processes, bash)
	}
	var cleanupErr error
	defer func() {
		if cleanupErr != nil {
			t.Error(cleanupErr)
		}
	}()
	networks, closeNetworks, err := startNetworks(initial, &cleanupErr)
	if err != nil {
		t.Fatal(err)
	}
	defer closeNetworks()
	var loginPath localAgentPath
	servers, closeLSP, err := startLanguageServers(ctx, &initial, processes, load, &loginPath, &cleanupErr, nil, networks)
	if err != nil {
		t.Fatal(err)
	}
	defer closeLSP()
	mcpServers := hostmcp.New(ctx, networks, processes)
	defer mcpServers.Close()
	mcpServer := mcp.NewServer(&mcp.Implementation{Name: "interop-cwd", Version: "1"}, nil)
	mcpServer.AddTool(&mcp.Tool{Name: "outputs", InputSchema: json.RawMessage(`{"type":"object"}`)}, func(context.Context, *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		return &mcp.CallToolResult{Content: []mcp.Content{
			&mcp.TextContent{Text: strings.Repeat("mcp payload\n", 6000)},
			&mcp.ImageContent{Data: []byte{0, 1, 127, 255}, MIMEType: "image/png"},
		}}, nil
	})
	mcpHTTP := httptest.NewServer(mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return mcpServer }, nil))
	defer mcpHTTP.Close()
	mcpServers.Publish([]*protocol.McpServer{{Id: "local", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{Url: mcpHTTP.URL}}}})
	environmentConfig, err := startEnvironmentConfig(initial, servers, networks, load, &loginPath, mcpServers)
	if err != nil {
		t.Fatal(err)
	}
	defer environmentConfig.Close()
	connected := false
	core, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
		EnvironmentID: environment, HostInfo: host, DaemonVersion: config.DaemonVersion,
		EnvironmentConfig: environmentConfig, Status: environmentConfig.StatusTracker(),
		Connections: connectionFactory(func(ctx context.Context, _ daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
			if connected {
				cancel()
				return nil, ctx.Err()
			}
			connected = true
			conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", address)
			if err != nil {
				return nil, err
			}
			deadline, _ := ctx.Deadline()
			_ = conn.SetDeadline(deadline)
			return newExecutionInteropConnection(conn), nil
		}),
		Processes: processes, Capabilities: coding.Provider{Temp: storage}.Capabilities(),
		ExecutionRegistry: registry, ExecutionIPCAddress: ipc.Addr(), CLIExecutable: binary,
		ReportError: func(err error) { t.Logf("control: %v", err) },
	})
	if err != nil {
		t.Fatal(err)
	}
	productionRuntime{executionForwarder: forwarder}.attachExecutionTools(core, networks, mcpServers, servers, storage, nil, environment)
	if err := core.Run(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(data, ".kk-studio")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("execution results must not materialize in the card directory: %v", err)
	}
}

type interopEvent struct {
	envelope *protocol.Envelope
	err      error
}

type executionInteropConnection struct {
	net.Conn
	mu         sync.Mutex
	readOnce   sync.Once
	management chan interopEvent
	business   chan interopEvent
	negotiated chan struct{}
}

func newExecutionInteropConnection(conn net.Conn) *executionInteropConnection {
	negotiated := make(chan struct{})
	close(negotiated)
	return &executionInteropConnection{
		Conn: conn, management: make(chan interopEvent, 16), business: make(chan interopEvent, 16), negotiated: negotiated,
	}
}

func (c *executionInteropConnection) readLoop() {
	for {
		payload, err := protocol.ReadFrame(c.Conn)
		if err != nil {
			c.management <- interopEvent{err: err}
			c.business <- interopEvent{err: err}
			return
		}
		envelope, err := protocol.UnmarshalEnvelope(payload)
		if err != nil {
			c.management <- interopEvent{err: err}
			c.business <- interopEvent{err: err}
			return
		}
		lane := c.business
		if isInteropManagementMessage(envelope.MessageType) {
			lane = c.management
		}
		lane <- interopEvent{envelope: envelope}
	}
}

func isInteropManagementMessage(kind protocol.MessageType) bool {
	switch kind {
	case protocol.MessageType_SETTINGS, protocol.MessageType_READY, protocol.MessageType_HEARTBEAT,
		protocol.MessageType_RUNTIME_STATUS, protocol.MessageType_ENVIRONMENT_CONFIG, protocol.MessageType_UPDATE,
		protocol.MessageType_UPDATE_RESULT, protocol.MessageType_ERROR,
		protocol.MessageType_P2P_SIGNAL, protocol.MessageType_GRANT_UPDATE, protocol.MessageType_GRANT_ACK,
		protocol.MessageType_CAPABILITY_CONFIG, protocol.MessageType_CAPABILITY_CONFIG_RESULT:
		return true
	default:
		return false
	}
}

func (c *executionInteropConnection) receive(ctx context.Context, lane <-chan interopEvent) (*protocol.Envelope, error) {
	c.readOnce.Do(func() { go c.readLoop() })
	select {
	case event := <-lane:
		return event.envelope, event.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *executionInteropConnection) ReceiveManagement(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.management)
}
func (c *executionInteropConnection) ReceiveBusiness(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.business)
}
func (c *executionInteropConnection) Negotiated() <-chan struct{}   { return c.negotiated }
func (c *executionInteropConnection) CapabilityEnabled(string) bool { return true }
func (c *executionInteropConnection) SendManagement(ctx context.Context, message *protocol.Envelope) error {
	return c.send(ctx, message)
}
func (c *executionInteropConnection) SendBusiness(ctx context.Context, message *protocol.Envelope) error {
	return c.send(ctx, message)
}
func (c *executionInteropConnection) Send(ctx context.Context, message *protocol.Envelope) error {
	return c.send(ctx, message)
}
func (c *executionInteropConnection) send(_ context.Context, message *protocol.Envelope) error {
	payload, err := protocol.MarshalEnvelope(message)
	if err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return protocol.WriteFrame(c.Conn, payload)
}
func (c *executionInteropConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case event := <-c.management:
		return event.envelope, event.err
	case event := <-c.business:
		return event.envelope, event.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
