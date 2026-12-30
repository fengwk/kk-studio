//go:build linux || darwin

package hostmcp

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"golang.org/x/sys/unix"
)

const helperSupervisionServerEnv = "KK_STUDIO_MCP_SUPERVISION_TEST_SERVER"

// TestMCPSupervisedStdioServer exposes its PID, session ID, and a spawned child PID for supervision assertions.
func TestMCPSupervisedStdioServer(t *testing.T) {
	if os.Getenv(helperSupervisionServerEnv) != "1" {
		return
	}
	child := exec.Command("/bin/sleep", "30")
	if err := child.Start(); err != nil {
		t.Fatalf("spawn child: %v", err)
	}
	server := mcp.NewServer(&mcp.Implementation{Name: "hostmcp-supervision-test", Version: "1"}, nil)
	server.AddTool(&mcp.Tool{
		Name:        "whoami",
		Description: "return process identity",
		InputSchema: json.RawMessage(`{"type":"object"}`),
	}, func(_ context.Context, _ *mcp.CallToolRequest) (*mcp.CallToolResult, error) {
		sid, err := unix.Getsid(0)
		if err != nil {
			return nil, err
		}
		data, err := json.Marshal(map[string]int{"pid": os.Getpid(), "sid": sid, "childPid": child.Process.Pid})
		if err != nil {
			return nil, err
		}
		return &mcp.CallToolResult{Content: []mcp.Content{&mcp.TextContent{Text: string(data)}}}, nil
	})
	if err := server.Run(context.Background(), &mcp.StdioTransport{}); err != nil {
		t.Fatalf("stdio MCP server: %v", err)
	}
}

func TestManagerStdioRunsInIsolatedSupervisedSession(t *testing.T) {
	supervisor, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := supervisor.Close(context.Background()); err != nil {
			t.Error(err)
		}
	})

	manager := newTestManagerWithSupervisor(t, supervisor)
	manager.SetAuthority(newTestAuthority(true).get)
	t.Cleanup(manager.Close)
	manager.SetLoginEnvironment([]string{"PATH=" + filepath.Dir(os.Args[0]), "HOME=" + t.TempDir()})
	manager.Publish([]*protocol.McpServer{{
		Id: "local",
		Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{
			Command: []string{filepath.Base(os.Args[0]), "-test.run=^TestMCPSupervisedStdioServer$"},
			Env:     map[string]string{helperSupervisionServerEnv: "1"},
		}},
	}})

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	queryIdentity := func() (pid, sid, childPID int) {
		t.Helper()
		result, err := manager.Handle(ctx, executionipc.Request{Operation: executionipc.MCPCall, Args: []string{"local", "--tool", "whoami"}})
		if err != nil {
			t.Fatal(err)
		}
		var info struct {
			PID      int `json:"pid"`
			SID      int `json:"sid"`
			ChildPID int `json:"childPid"`
		}
		if err := json.Unmarshal([]byte(firstText(t, result)), &info); err != nil {
			t.Fatal(err)
		}
		return info.PID, info.SID, info.ChildPID
	}

	pid1, sid1, child1 := queryIdentity()
	t.Cleanup(func() { _ = unix.Kill(child1, unix.SIGKILL) })
	ownSID, err := unix.Getsid(0)
	if err != nil {
		t.Fatal(err)
	}
	if sid1 == ownSID {
		t.Fatalf("stdio MCP server pid=%d shares daemon session %d; want isolated native.Supervisor session", pid1, ownSID)
	}

	// Terminating an unrelated supervised process must not disturb the running stdio MCP server.
	other, err := supervisor.Start(ctx, native.ProcessSpec{Executable: "/bin/sleep", Args: []string{"30"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := other.Terminate(ctx, 10*time.Millisecond); err != nil {
		t.Fatalf("Terminate(other) error = %v", err)
	}
	pidAfterOther, _, _ := queryIdentity()
	if pidAfterOther != pid1 {
		t.Fatalf("stdio MCP server restarted after unrelated Terminate: pid=%d, want %d", pidAfterOther, pid1)
	}

	// Suspend must terminate both the stdio MCP server and its spawned child process.
	if err := supervisor.Suspend(ctx); err != nil {
		t.Fatalf("Suspend() error = %v", err)
	}
	awaitProcessGone(t, pid1, 3*time.Second)
	awaitProcessGone(t, child1, 3*time.Second)

	// After Resume, subsequent MCP calls reconnect a fresh supervised stdio server.
	supervisor.Resume()
	pid2, sid2, child2 := queryIdentity()
	t.Cleanup(func() { _ = unix.Kill(child2, unix.SIGKILL) })
	if pid2 == pid1 || sid2 == ownSID {
		t.Fatalf("reconnected MCP server pid=%d sid=%d; want new isolated process", pid2, sid2)
	}

	// Closing the manager tears down the supervised stdio server and its child tree.
	manager.Close()
	awaitProcessGone(t, pid2, 3*time.Second)
	awaitProcessGone(t, child2, 3*time.Second)
}

func TestSupervisedStdioRemainsHealthyAfterStderrEOF(t *testing.T) {
	supervisor, err := native.NewSupervisor()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := supervisor.Close(ctx); err != nil {
			t.Error(err)
		}
	})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	transport := supervisedStdioTransport{
		processes: supervisor,
		spec: native.ProcessSpec{
			Executable: os.Args[0],
			Args:       []string{"-test.run=^TestMCPStdioServer$", "-test.timeout=15s"},
			Env:        []string{helperServerEnv + "=1", helperCloseStderrEnv + "=1"},
		},
		broken: make(chan struct{}),
	}
	connection, err := transport.Connect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer connection.Close()
	conn := connection.(*supervisedStdioConnection)
	client := mcp.NewClient(&mcp.Implementation{Name: "stderr-eof-test", Version: "1"}, nil)
	session, err := client.Connect(ctx, connectedStdioTransport{connection}, nil)
	if err != nil {
		t.Fatal(err)
	}
	result, err := session.CallTool(ctx, &mcp.CallToolParams{
		Name:      "inspect",
		Arguments: map[string]any{"label": "fixture", "count": 1, "enabled": true},
	})
	if err != nil || result.IsError {
		t.Fatalf("tool call closing stderr failed: %v", err)
	}
	select {
	case <-conn.stderrDone:
	case <-ctx.Done():
		t.Fatal("server closed stderr but the drain did not finish")
	}
	select {
	case <-transport.broken:
		t.Fatal("stderr EOF marked the stdio connection broken")
	default:
	}
	tools, err := session.ListTools(ctx, nil)
	if err != nil {
		t.Fatalf("MCP list tools after stderr EOF: %v", err)
	}
	if len(tools.Tools) != 1 || tools.Tools[0].Name != "inspect" {
		t.Fatalf("unexpected MCP tools after stderr EOF: %+v", tools.Tools)
	}
	if err := session.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.process.Wait(ctx); err != nil {
		t.Fatalf("MCP process scope was not reaped: %v", err)
	}
}

// Give the SDK the connection whose real stderr drain the test synchronized with.
type connectedStdioTransport struct{ mcp.Connection }

func (t connectedStdioTransport) Connect(context.Context) (mcp.Connection, error) {
	return t.Connection, nil
}

func awaitProcessGone(t *testing.T, pid int, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if err := unix.Kill(pid, 0); errors.Is(err, unix.ESRCH) {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("process %d is still alive after %s", pid, timeout)
}
