//go:build linux || darwin

package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/localagent"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"google.golang.org/protobuf/proto"
)

// Exercises the production attachment path through a Local turn. The bridge is a shell fixture,
// but the supervisor, Local host/service, CLI process, execution IPC, runtime authority and MCP
// server are real; no model runtime or native agent is launched.
func TestLocalExecutionToolsMaterializeUnderFrozenTurnCWD(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()

	cli := buildCLIForTest(t)
	cliDir := filepath.Dir(cli)

	cardDir := filepath.Join(t.TempDir(), "card")
	if err := native.EnsurePrivateDirectory(cardDir); err != nil {
		t.Fatal(err)
	}
	frozenCWD := t.TempDir()
	differentCWD := t.TempDir()
	outputFile := filepath.Join(t.TempDir(), "cli-output")
	lspFile := filepath.Join(t.TempDir(), "lsp-diagnostics")
	if err := os.WriteFile(filepath.Join(differentCWD, "main.go"), []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	calledFile := filepath.Join(t.TempDir(), "called")
	releaseFile := filepath.Join(t.TempDir(), "release")
	bridge := filepath.Join(t.TempDir(), "bridge.sh")
	bridgeScript := fmt.Sprintf(`#!/bin/bash
set -eu
IFS= read -r command
stream_epoch=$(printf '%%s' "$command" | sed -n 's/.*"streamEpoch":"\([^"]*\)".*/\1/p')
if [ -z "$stream_epoch" ]; then exit 31; fi
printf '{"type":"session","streamEpoch":"%%s","seq":1,"nativeSessionId":"shell-fixture"}\n' "$stream_epoch"
cd %q
%q mcp call workspace --tool large > %q
if %q lsp goto-definition main.go --line 1 2> %q; then exit 32; fi
touch %q
while [ ! -f %q ]; do sleep 0.02; done
printf '{"type":"ended","streamEpoch":"%%s","seq":2,"outcome":{"kind":"completed"}}\n' "$stream_epoch"
`, differentCWD, cli, outputFile, cli, lspFile, calledFile, releaseFile)
	if err := os.WriteFile(bridge, []byte(bridgeScript), 0700); err != nil {
		t.Fatal(err)
	}

	largeText := strings.Repeat("workspace-result-", (tempLongTextLimit/len("workspace-result-"))+2)
	mcpStarted, releaseMCP := make(chan struct{}), make(chan struct{})
	var releaseMCPOnce sync.Once
	unblockMCP := func() { releaseMCPOnce.Do(func() { close(releaseMCP) }) }
	mcpServer := mcp.NewServer(&mcp.Implementation{Name: "local-cwd-regression", Version: "1"}, nil)
	mcpServer.AddTool(&mcp.Tool{Name: "large", InputSchema: json.RawMessage(`{"type":"object"}`)}, func(ctx context.Context, _ *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		close(mcpStarted)
		select {
		case <-releaseMCP:
			return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: largeText}}}, nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	})
	server := httptest.NewServer(mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return mcpServer }, nil))
	defer server.Close()
	defer unblockMCP()

	const environmentID = e2eEnvironmentID
	const executionID int64 = 9007199254740993
	const controlID int64 = 9007199254740994
	storage, err := temp.Open(cardDir, e2eDeploymentID, environmentID)
	if err != nil {
		t.Fatal(err)
	}
	initial, err := config.LoadCardConfig(cardDir, t.TempDir(), environmentID, e2eDeploymentID, "https://studio.example", "studio-test-key")
	if err != nil {
		t.Fatal(err)
	}
	registry := new(executionipc.Registry)
	lspRequests := make(chan executionipc.Request, 1)
	forwarder := new(executionForwarder)
	ipc, err := executionipc.Listen(registry, func(ctx context.Context, identity executionipc.Identity, request executionipc.Request) (json.RawMessage, error) {
		if identity.ExecutionID != executionID || identity.ControlID != controlID {
			t.Errorf("IPC identity does not preserve authorization: execution=%d turn=%d", identity.ExecutionID, identity.ControlID)
		}
		if request.Operation == executionipc.LSPGotoDefinition {
			lspRequests <- request
		}
		return forwarder.call(ctx, identity, request)
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ipc.Close()

	supervisor, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	var loginPath localAgentPath
	host, err := localagent.New(supervisor, "/bin/bash", bridge, cliDir, loginPath.load)
	if err != nil {
		_ = supervisor.Close(context.Background())
		t.Fatal(err)
	}
	localTurns, err := localagent.NewService(ctx, host, filepath.Join(t.TempDir(), "journal"), ipc.Addr(), registry, storage, func() int { return 2 })
	if err != nil {
		_ = supervisor.Close(context.Background())
		t.Fatal(err)
	}
	defer func() {
		localTurns.StopAdmission()
		if err := supervisor.Close(context.Background()); err != nil {
			t.Error(err)
		}
		localTurns.Wait()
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
	load := func(ctx context.Context, bash string) ([]string, error) {
		return loadLoginEnvironment(ctx, supervisor, bash)
	}
	servers, closeLSP, err := startLanguageServers(ctx, &initial, supervisor, load, &loginPath, &cleanupErr, nil, networks)
	if err != nil {
		t.Fatal(err)
	}
	defer closeLSP()
	mcpServers := hostmcp.New(ctx, networks, supervisor)
	defer mcpServers.Close()
	environmentConfig, err := startEnvironmentConfig(initial, servers, networks, load, &loginPath, mcpServers)
	if err != nil {
		t.Fatal(err)
	}
	defer environmentConfig.Close()

	control := newLocalCwdRuntimeConnection()
	control.in <- &protocol.Envelope{MessageType: protocol.MessageType_SETTINGS, EnvironmentId: proto.Int64(environmentID), Payload: &protocol.Envelope_Settings{Settings: &protocol.Settings{}}}
	mcpServers.Publish([]*protocol.McpServer{{Id: "workspace", Transport: &protocol.McpServer_Http{
		Http: &protocol.McpHttp{Url: server.URL},
	}}})
	snapshot := &protocol.DaemonConfiguration{}
	control.in <- &protocol.Envelope{
		MessageType: protocol.MessageType_ENVIRONMENT_CONFIG, EnvironmentId: proto.Int64(environmentID),
		Payload: &protocol.Envelope_EnvironmentConfig{EnvironmentConfig: &protocol.EnvironmentConfig{Version: proto.Int64(1), Config: snapshot}},
	}
	hostInfo, err := daemonruntime.DetectHostInfo()
	if err != nil {
		t.Fatal(err)
	}
	runtimeCore, err := daemonruntime.NewRuntime(daemonruntime.RuntimeOptions{
		EnvironmentID: environmentID, DaemonVersion: config.DaemonVersion, HostInfo: hostInfo,
		Connections: connectionFactory(func(context.Context, daemonruntime.ControlObserver) (daemonruntime.Connection, error) {
			return control, nil
		}), Processes: supervisor,
		EnvironmentConfig: environmentConfig, Status: environmentConfig.StatusTracker(),
		ExecutionRegistry: registry, ExecutionIPCAddress: ipc.Addr(), CLIExecutable: cli,
		ReportError: func(err error) { t.Errorf("runtime: %v", err) },
	})
	if err != nil {
		t.Fatal(err)
	}
	// Production's shared helper uses this exact attachment path and wraps it with daemon copy/exec.
	production := productionRuntime{executionForwarder: forwarder}
	production.attachExecutionTools(runtimeCore, networks, mcpServers, servers, storage, nil, environmentID)
	runtimeDone := make(chan error, 1)
	go func() { runtimeDone <- runtimeCore.Run(ctx) }()
	waitForLocalCwd(t, ctx, func() bool { return runtimeCore.AuthorityStatus().Ready })

	instanceID := "623e4567-e89b-42d3-a456-426614174000"
	generation := "723e4567-e89b-42d3-a456-426614174000"
	runID := int64(9007199254740992)
	authorization := &protocol.LocalLaunchAuthorization{ControlId: controlID, ExecutionId: executionID, DaemonInstanceId: instanceID, RouteGeneration: generation, IssuedAtMillis: time.Now().UnixMilli()}
	start := &protocol.LocalTurnControl{RunId: proto.Int64(runID), RequestId: "start-local-cwd", Action: &protocol.LocalTurnControl_Start{Start: &protocol.LocalTurnStart{
		Plan: &protocol.LocalTurnPlan{Runtime: "claude", Cwd: frozenCWD, Input: "execute the local fixture"}, Authorization: authorization,
	}}}
	started := localTurns.Control(ctx, localagent.Route{Instance: instanceID, Generation: generation}, start, true)
	if started.ErrorCode != "" || started.State != protocol.LocalTurnState_LOCAL_TURN_ACCEPTED {
		t.Fatalf("Local START rejected: %+v", started)
	}
	select {
	case <-mcpStarted:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	case <-time.After(15 * time.Second):
		t.Fatal("MCP call did not reach the local server")
	}
	active := localTurns.Control(ctx, localagent.Route{Instance: instanceID, Generation: generation}, &protocol.LocalTurnControl{
		RunId: proto.Int64(runID), RequestId: "attach-during-mcp-call",
		Action: &protocol.LocalTurnControl_Attach{Attach: &protocol.LocalTurnAttach{Authorization: authorization}},
	}, false)
	if active.ErrorCode != "" || active.State != protocol.LocalTurnState_LOCAL_TURN_RUNNING {
		t.Fatalf("turn was not active while MCP call was in flight: %+v", active)
	}
	unblockMCP()
	waitForLocalCwd(t, ctx, func() bool {
		_, err := os.Stat(calledFile)
		return err == nil
	})
	select {
	case request := <-lspRequests:
		if !slices.Equal(request.Args, []string{filepath.Join(differentCWD, "main.go"), "--line", "1"}) {
			t.Fatalf("goto-definition arguments = %q", request.Args)
		}
	default:
		t.Fatal("goto-definition did not reach the Daemon")
	}
	diagnostics, err := os.ReadFile(lspFile)
	if err != nil {
		t.Fatal(err)
	}
	status, found, err := servers.StatusForPath(ctx, "main.go")
	if err != nil || !found || status.ID != "gopls" {
		t.Fatalf("gopls inventory: %+v %v", status, err)
	}
	wantDiagnostic := "kk-cli: LSP server 'gopls' is not installed. Run kk-cli lsp install gopls\n"
	if status.Reason == "RUNTIME_MISSING" {
		wantDiagnostic = "kk-cli: LSP server 'gopls' is unavailable: RUNTIME_MISSING\n"
	}
	if string(diagnostics) != wantDiagnostic {
		t.Fatalf("Local LSP diagnostic = %q", diagnostics)
	}
	stdout, err := os.ReadFile(outputFile)
	if err != nil {
		t.Fatal(err)
	}
	resultPath := strings.TrimSpace(string(stdout))
	root := filepath.Join(frozenCWD, ".kk-studio", "temp", e2eDeploymentID, strconv.FormatInt(environmentID, 10))
	if relative, err := filepath.Rel(root, resultPath); !filepath.IsAbs(resultPath) || err != nil || !filepath.IsLocal(relative) || len(strings.Split(relative, string(os.PathSeparator))) != 2 {
		t.Fatalf("materialized MCP result path = %q, want absolute path in entry under %q", resultPath, root)
	}
	resultBytes, err := os.ReadFile(resultPath)
	if err != nil || string(resultBytes) != largeText {
		t.Fatalf("materialized MCP result bytes differ: got %d bytes, read err %v", len(resultBytes), err)
	}
	if _, err := os.Stat(filepath.Join(cardDir, ".kk-studio")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("execution results must not materialize in the card directory: %v", err)
	}

	if err := os.WriteFile(releaseFile, nil, 0600); err != nil {
		t.Fatal(err)
	}
	waitForLocalCwd(t, ctx, func() bool {
		return localTurns.Control(ctx, localagent.Route{Instance: instanceID, Generation: generation}, &protocol.LocalTurnControl{
			RunId: proto.Int64(runID), RequestId: "attach-after-completion",
			Action: &protocol.LocalTurnControl_Attach{Attach: &protocol.LocalTurnAttach{Authorization: authorization}},
		}, false).State == protocol.LocalTurnState_LOCAL_TURN_EXITED
	})
	cancel()
	if err := <-runtimeDone; err != nil && !errors.Is(err, context.Canceled) {
		t.Fatalf("runtime shutdown: %v", err)
	}
}

func waitForLocalCwd(t *testing.T, ctx context.Context, predicate func() bool) {
	t.Helper()
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for {
		if predicate() {
			return
		}
		select {
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		case <-ticker.C:
		}
	}
}

type localCwdRuntimeConnection struct {
	in         chan *protocol.Envelope
	management chan *protocol.Envelope
	business   chan *protocol.Envelope
	closed     chan struct{}
	negotiated chan struct{}
}

func newLocalCwdRuntimeConnection() *localCwdRuntimeConnection {
	negotiated := make(chan struct{})
	close(negotiated)
	connection := &localCwdRuntimeConnection{
		in: make(chan *protocol.Envelope, 8), management: make(chan *protocol.Envelope, 8),
		business: make(chan *protocol.Envelope, 8), closed: make(chan struct{}), negotiated: negotiated,
	}
	go connection.dispatch()
	return connection
}

func (c *localCwdRuntimeConnection) dispatch() {
	for {
		select {
		case message := <-c.in:
			lane := c.business
			if message != nil && isLocalCwdManagementMessage(message.MessageType) {
				lane = c.management
			}
			select {
			case lane <- message:
			case <-c.closed:
				return
			}
		case <-c.closed:
			return
		}
	}
}

func (c *localCwdRuntimeConnection) receive(ctx context.Context, lane <-chan *protocol.Envelope) (*protocol.Envelope, error) {
	select {
	case message := <-lane:
		return message, nil
	case <-c.closed:
		return nil, net.ErrClosed
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *localCwdRuntimeConnection) ReceiveManagement(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.management)
}
func (c *localCwdRuntimeConnection) ReceiveBusiness(ctx context.Context) (*protocol.Envelope, error) {
	return c.receive(ctx, c.business)
}
func (c *localCwdRuntimeConnection) Receive(ctx context.Context) (*protocol.Envelope, error) {
	select {
	case message := <-c.management:
		return message, nil
	case message := <-c.business:
		return message, nil
	case <-c.closed:
		return nil, net.ErrClosed
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}
func (c *localCwdRuntimeConnection) Negotiated() <-chan struct{}   { return c.negotiated }
func (c *localCwdRuntimeConnection) CapabilityEnabled(string) bool { return true }
func (c *localCwdRuntimeConnection) SendManagement(context.Context, *protocol.Envelope) error {
	return nil
}
func (c *localCwdRuntimeConnection) SendBusiness(ctx context.Context, message *protocol.Envelope) error {
	if call := message.GetExecutionCall(); call != nil && call.GetOperation() == "cli.capabilities" && len(call.Args) == 0 {
		select {
		case c.in <- &protocol.Envelope{MessageType: protocol.MessageType_EXECUTION_RESULT, EnvironmentId: message.EnvironmentId, InvocationId: message.InvocationId, Payload: &protocol.Envelope_ExecutionResult{ExecutionResult: &protocol.ExecutionResult{Outcome: &protocol.ExecutionResult_ResultJson{ResultJson: `{"operations":["mcp.call","lsp.goto-definition"]}`}}}}:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return nil
}
func (c *localCwdRuntimeConnection) Send(context.Context, *protocol.Envelope) error { return nil }

func isLocalCwdManagementMessage(kind protocol.MessageType) bool {
	switch kind {
	case protocol.MessageType_SETTINGS, protocol.MessageType_READY, protocol.MessageType_HEARTBEAT,
		protocol.MessageType_RUNTIME_STATUS, protocol.MessageType_ENVIRONMENT_CONFIG, protocol.MessageType_UPDATE,
		protocol.MessageType_UPDATE_RESULT, protocol.MessageType_ERROR,
		protocol.MessageType_P2P_SIGNAL, protocol.MessageType_GRANT_UPDATE, protocol.MessageType_GRANT_ACK:
		return true
	default:
		return false
	}
}
func (c *localCwdRuntimeConnection) Close() error {
	select {
	case <-c.closed:
	default:
		close(c.closed)
	}
	return nil
}

var _ daemonruntime.Connection = (*localCwdRuntimeConnection)(nil)
