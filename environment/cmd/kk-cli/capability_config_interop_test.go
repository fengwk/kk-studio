package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/mux"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"google.golang.org/protobuf/proto"
)

const capabilityConfigMCPFixtureEnv = "KK_CAPABILITY_CONFIG_MCP_SERVER"

// Java owns the control-session fixture; config frames are routed through a real Mux capability
// host whose LSP and MCP registrations call the production configuration hooks.
func TestCapabilityConfigInteropPeer(t *testing.T) {
	address := os.Getenv("KK_CAPABILITY_CONFIG_CONTROL")
	if address == "" {
		t.Skip("run with the Java capability configuration interop test")
	}
	conn, err := net.DialTimeout("tcp", address, 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(20 * time.Second)); err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	dataDir, distribution := t.TempDir(), t.TempDir()
	if err := native.EnsurePrivateDirectory(dataDir); err != nil {
		t.Fatal(err)
	}
	const environmentID = "11111111-1111-1111-1111-111111111111"
	initial, err := config.LoadCardConfig(dataDir, distribution, environmentID, "https://studio.example", "studio-test-key")
	if err != nil {
		t.Fatal(err)
	}
	processes, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if err := processes.Close(context.Background()); err != nil {
			t.Error(err)
		}
	}()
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
	load := func(context.Context, string) ([]string, error) {
		return []string{"PATH=" + os.Getenv("PATH")}, nil
	}
	var loginPath localAgentPath
	facade := lsp.NewFacade(processes, lsp.PoolOptions{})
	defer func() {
		if err := facade.Close(); err != nil {
			t.Error(err)
		}
	}()
	manager := hostmcp.New(ctx, networks, processes)
	manager.SetLoginEnvironment([]string{"PATH=" + os.Getenv("PATH")})
	manager.SetAuthority(func() hostmcp.AuthorityStatus {
		return hostmcp.AuthorityStatus{Ready: true, Changed: make(chan struct{})}
	})
	defer manager.Close()
	applier := &capabilityConfigurationApplier{}
	lspState := &lspConfigurationState{}
	appliedFoundation := initial
	awaitFoundation := func(_ context.Context, version int64) (config.DaemonConfig, error) {
		if appliedFoundation.ConfigVersion < version {
			return config.DaemonConfig{}, errors.New("fixture foundation revision has not been applied")
		}
		return appliedFoundation, nil
	}
	registrations := []capability.Registration{
		{
			Name: "lsp", Version: capability.Version("lsp"),
			Configure: func(ctx context.Context, version int64, payload []byte) (string, string) {
				return configureLSP(ctx, version, payload, applier, lspState, facade,
					awaitFoundation, load, &loginPath)
			},
		},
		{
			Name: "mcp", Version: capability.Version("mcp"),
			Configure: func(ctx context.Context, _ int64, payload []byte) (string, string) {
				return configureMCP(ctx, payload, applier, manager)
			},
		},
	}
	host, err := capability.NewHost(registrations)
	if err != nil {
		t.Fatal(err)
	}
	studioStream, closeMux := startInteropCapabilityHost(t, ctx, host, environmentID)
	defer closeMux()

	var gotLSPResult, gotMCPResult, proxyApplied bool
	for !gotLSPResult || !gotMCPResult || !proxyApplied {
		frame, err := protocol.ReadFrame(conn)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := protocol.UnmarshalEnvelope(frame)
		if err != nil {
			t.Fatal(err)
		}
		if envelope.GetEnvironmentId() != environmentID {
			t.Fatalf("unexpected environment id: %q", envelope.GetEnvironmentId())
		}
		switch envelope.GetMessageType() {
		case protocol.MessageType_CAPABILITY_CONFIG:
			body, err := protocol.MarshalEnvelope(envelope)
			if err != nil {
				t.Fatal(err)
			}
			if err := protocol.WriteFrame(studioStream, body); err != nil {
				t.Fatal(err)
			}
			responseBody, err := protocol.ReadFrame(studioStream)
			if err != nil {
				t.Fatal(err)
			}
			response, err := protocol.UnmarshalEnvelope(responseBody)
			if err != nil {
				t.Fatal(err)
			}
			if err := protocol.WriteFrame(conn, responseBody); err != nil {
				t.Fatal(err)
			}
			result := response.GetCapabilityConfigResult()
			switch result.GetCapability() {
			case "lsp":
				if result.GetCode() != "VALIDATION_FAILED" || result.GetField() != "lsp.servers.go.extensions" {
					t.Fatalf("invalid LSP result = %v", result)
				}
				gotLSPResult = true
			case "mcp":
				if result.GetCode() != "" || result.GetField() != "" {
					t.Fatalf("valid MCP config result = %v", result)
				}
				assertMCPConfigurationApplied(t, ctx, manager)
				gotMCPResult = true
			default:
				t.Fatalf("unexpected capability config result: %v", result)
			}
		case protocol.MessageType_ENVIRONMENT_CONFIG:
			update := envelope.GetEnvironmentConfig()
			candidate, err := config.BuildEnvironmentConfig(initial, update.GetVersion(), update.GetConfig())
			if err != nil {
				t.Fatalf("build proxy environment config: %v", err)
			}
			before := networks.current
			prepared, err := prepareProductionEnvironment(facade, networks, load, &loginPath, lspState, nil)(ctx, candidate, &initial)
			if err != nil {
				t.Fatalf("prepare proxy environment config: %v", err)
			}
			retire, err := prepared.Publish()
			if err != nil {
				_ = prepared.Retire()
				t.Fatalf("publish proxy environment config: %v", err)
			}
			if retire != nil {
				if err := retire(); err != nil {
					t.Fatal(err)
				}
			}
			appliedFoundation = candidate
			if networks.current == before || candidate.ProxyURL == nil || *candidate.ProxyURL != "http://127.0.0.1:18080" {
				t.Fatal("production proxy configuration was not published")
			}
			proxyApplied = true
		default:
			// Settings and other control frames do not participate in this configuration check.
		}
	}
}

// TestCapabilityConfigMCPServer is launched by Manager as its configured stdio MCP server.
func TestCapabilityConfigMCPServer(t *testing.T) {
	if os.Getenv(capabilityConfigMCPFixtureEnv) != "1" {
		return
	}
	server := mcp.NewServer(&mcp.Implementation{Name: "interop-mcp", Version: "1"}, nil)
	server.AddTool(&mcp.Tool{
		Name: "echo", Description: "echo the supplied label",
		InputSchema: json.RawMessage(`{"type":"object","properties":{"label":{"type":"string"}},"required":["label"]}`),
	}, func(_ context.Context, request *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		var input struct {
			Label string `json:"label"`
		}
		if err := json.Unmarshal(request.Params.Arguments, &input); err != nil {
			return nil, err
		}
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: "interop:" + input.Label}}}, nil
	})
	if err := server.Run(context.Background(), &mcp.StdioTransport{}); err != nil {
		t.Fatal(err)
	}
}

func startInteropCapabilityHost(t *testing.T, ctx context.Context, host *capability.Host, environmentID string) (*mux.Stream, func()) {
	t.Helper()
	studioConn, daemonConn := net.Pipe()
	studioSession, err := mux.Dial(ctx, studioConn, mux.Config{})
	if err != nil {
		t.Fatal(err)
	}
	accepted := make(chan struct {
		session *mux.Session
		err     error
	}, 1)
	go func() {
		session, err := mux.Accept(ctx, daemonConn, mux.Config{})
		accepted <- struct {
			session *mux.Session
			err     error
		}{session, err}
	}()
	result := <-accepted
	if result.err != nil {
		t.Fatal(result.err)
	}
	studioStream, err := studioSession.OpenStream(ctx, "capabilities", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	daemonStream, err := result.session.AcceptStream(ctx)
	if err != nil {
		t.Fatal(err)
	}
	go host.Route(ctx, daemonStream, environmentID, nil, nil, nil)
	var catalog protocol.CapabilityHandshake
	readInteropHandshake(t, studioStream, &catalog)
	if catalog.GetCatalog() == nil {
		t.Fatalf("capability host catalog = %v", &catalog)
	}
	selection, err := proto.Marshal(&protocol.CapabilityHandshake{Body: &protocol.CapabilityHandshake_Selection{
		Selection: &protocol.CapabilitySelection{Enabled: []string{"lsp", "mcp"}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.WriteFrame(studioStream, selection); err != nil {
		t.Fatal(err)
	}
	var applied protocol.CapabilityHandshake
	readInteropHandshake(t, studioStream, &applied)
	if applied.GetApplied() == nil {
		t.Fatalf("capability host selection response = %v", &applied)
	}
	return studioStream, func() {
		_ = studioSession.Close()
		_ = result.session.Close()
	}
}

func readInteropHandshake(t *testing.T, stream *mux.Stream, handshake *protocol.CapabilityHandshake) {
	t.Helper()
	body, err := protocol.ReadFrame(stream)
	if err != nil {
		t.Fatal(err)
	}
	if err := proto.Unmarshal(body, handshake); err != nil {
		t.Fatal(err)
	}
}

func assertMCPConfigurationApplied(t *testing.T, ctx context.Context, manager *hostmcp.Manager) {
	t.Helper()
	listed, err := manager.HandleAuthorized(ctx, executionipc.Request{Operation: executionipc.MCPList, Args: []string{"fixture"}}, func(context.Context) error { return nil })
	if err != nil {
		t.Fatalf("configured MCP list: %v", err)
	}
	var tools struct {
		Server string `json:"server"`
		Tools  []struct {
			Name string `json:"name"`
		} `json:"tools"`
	}
	if err := json.Unmarshal(listed, &tools); err != nil || len(tools.Tools) != 1 || tools.Server != "fixture" || tools.Tools[0].Name != "echo" {
		t.Fatalf("configured MCP tools = %s (%v)", listed, err)
	}
	result, err := manager.HandleAuthorized(ctx, executionipc.Request{
		Operation: executionipc.MCPCall, Args: []string{"fixture", "--tool", "echo", "--label", "from-java"},
	}, func(context.Context) error { return nil })
	if err != nil {
		t.Fatalf("configured MCP call: %v", err)
	}
	var call struct {
		Contents []struct {
			Text string `json:"text"`
		} `json:"contents"`
	}
	if err := json.Unmarshal(result, &call); err != nil || len(call.Contents) != 1 || call.Contents[0].Text != "interop:from-java" {
		t.Fatalf("configured MCP result = %s (%v)", result, err)
	}
}
