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
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/coding"
	"github.com/fengwk/kk-studio/daemon/internal/config"
	"github.com/fengwk/kk-studio/daemon/internal/executionipc"
	"github.com/fengwk/kk-studio/daemon/internal/hostmcp"
	"github.com/fengwk/kk-studio/daemon/internal/native"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/daemon/internal/runtime"
	"github.com/fengwk/kk-studio/daemon/internal/temp"
	"github.com/fengwk/kk-studio/daemon/internal/transport"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Java owns one authenticated-session fixture; this peer uses the real runtime, IPC and shell.
func TestExecutionControlPeer(t *testing.T) {
	address := os.Getenv("KK_EXECUTION_TEST_CONTROL")
	if address == "" {
		t.Skip("run with the Java execution control interop test")
	}
	binary := os.Getenv("KK_EXECUTION_TEST_CLI")
	environment := os.Getenv("KK_EXECUTION_TEST_ENVIRONMENT")
	data := t.TempDir()
	storage, err := temp.Open(data, environment)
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
	ipc, err := executionipc.Listen(registry, forwarder.call)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()
	connected := false
	core, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
		EnvironmentID: environment, HostInfo: host, DaemonVersion: config.DaemonVersion,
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
			return executionInteropConnection{conn}, nil
		}),
		ApplyConfig: func(context.Context, int64, *protocol.DaemonConfiguration) (config.DaemonConfig, error) {
			return config.DaemonConfig{DataDir: data}, nil
		},
		Processes: processes, Capabilities: coding.Provider{Temp: storage}.Capabilities(),
		ExecutionRegistry: registry, ExecutionIPCAddress: ipc.Addr(), CLIExecutable: binary,
		ReportError: func(err error) { t.Logf("control: %v", err) },
	})
	if err != nil {
		t.Fatal(err)
	}
	mcpServers := hostmcp.New(ctx)
	defer mcpServers.Close()
	policy, err := transport.NewProxyPolicy("")
	if err != nil {
		t.Fatal(err)
	}
	networks := newNetworkRuntimeStore(transport.NewNetworkRuntime(policy))
	defer networks.close()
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
	productionRuntime{executionForwarder: forwarder}.attachExecutionTools(core, networks, mcpServers, storage, environment)
	if err := core.Run(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(data, ".kk-studio")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("execution results must not materialize in the card directory: %v", err)
	}
}

type executionInteropConnection struct{ net.Conn }

func (c executionInteropConnection) Send(_ context.Context, message *protocol.Envelope) error {
	payload, err := protocol.MarshalEnvelope(message)
	if err != nil {
		return err
	}
	return protocol.WriteFrame(c.Conn, payload)
}

func (c executionInteropConnection) Receive(context.Context) (*protocol.Envelope, error) {
	payload, err := protocol.ReadFrame(c.Conn)
	if err != nil {
		return nil, err
	}
	return protocol.UnmarshalEnvelope(payload)
}
