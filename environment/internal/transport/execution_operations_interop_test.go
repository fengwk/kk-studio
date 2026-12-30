package transport

import (
	"context"
	"encoding/json"
	"slices"
	"strings"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/proto"
)

const (
	interopID    = "9007199254740993"
	interopOther = "9223372036854775807"
	interopKey   = "11111111-1111-4111-8111-111111111111"
)

func executionInteropRegistrations(mode string) []capability.Registration {
	if mode == "execution-studio" {
		return []capability.Registration{{
			Name: "local-agent", Version: capability.Version("local-agent"),
			Operations: append(executionipc.StudioExecutionOperations(), "mcp.list", "mcp.call"),
		}}
	}
	return []capability.Registration{{
		Name: "exec", Version: capability.Version("exec"), Operations: []string{"env.exec"},
	}, {
		Name: "file", Version: capability.Version("file"), Operations: []string{"env.cp", "resource.download"},
	}}
}

// The Java endpoint echoes the operation and arguments at the handler boundary. Only local-agent
// is negotiated for Studio calls, and only exec/file is negotiated for environment calls.
func checkExecutionInterop(t *testing.T, ctx context.Context, conn *ControlConnection, environmentID int64, mode string) {
	t.Helper()
	select {
	case <-conn.Negotiated():
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	send := func(operation string, args ...string) {
		t.Helper()
		invocation := uuid.New()
		call := &protocol.ExecutionCall{
			Execution: &protocol.ExecutionIdentity{ExecutionId: 9007199254740993, ControlId: 9007199254740994, Cwd: "/workspace"},
			Operation: operation, Args: args,
		}
		if err := conn.SendBusiness(ctx, &protocol.Envelope{
			MessageType: protocol.MessageType_EXECUTION_CALL, EnvironmentId: proto.Int64(environmentID),
			InvocationId: proto.String(invocation), Payload: &protocol.Envelope_ExecutionCall{ExecutionCall: call},
		}); err != nil {
			t.Fatalf("send %s: %v", operation, err)
		}
		response, err := conn.ReceiveBusiness(ctx)
		if err != nil {
			t.Fatalf("receive %s: %v", operation, err)
		}
		if response.GetInvocationId() != invocation || response.GetEnvironmentId() != environmentID || response.GetExecutionResult() == nil {
			t.Fatalf("mismatched execution result for %s: %v", operation, response)
		}
		var echo struct {
			Operation string
			Args      []string
		}
		result := response.GetExecutionResult()
		if err := json.Unmarshal([]byte(result.GetResultJson()), &echo); err != nil || echo.Operation != operation || !slices.Equal(echo.Args, args) {
			t.Fatalf("%s did not reach the handler with the original arguments: %v", operation, result)
		}
	}
	if mode == "execution-studio" {
		for _, operation := range executionipc.StudioExecutionOperations() {
			send(operation, studioInteropOperands(t, operation)...)
		}
		send("mcp.list")
		send("mcp.list", "fixture") // Host MCP discovery/call authorizes via a targeted list.
		send("mcp.call", "user:fixture", "--tool", "fixture", "--text", "line one\r\nline two")
		return
	}
	send("env.exec", "start", interopKey, interopOther, "/work")
	send("env.exec", "status", interopID)
	send("env.exec", "not-started", interopKey)
	send("env.cp", "start", interopKey, interopID, interopOther, "/src", "/dst")
	send("env.cp", "status", interopKey)
	send("env.cp", "not-started", interopID)
	send("env.cp", "publish-local", interopID)
	send("resource.download", "resource://files/"+interopKey)
}

func studioInteropOperands(t *testing.T, operation string) []string {
	t.Helper()
	value := func(kind string) string {
		switch kind {
		case "ID":
			return interopID
		case "UUID":
			return interopKey
		case "NAME", "TEXT", "QUERY":
			return "Fixture"
		case "MESSAGE":
			return "line one\nline two"
		case "PARENT":
			return "root"
		case "MODE":
			return "MANAGED"
		case "TARGET":
			return "CONTINUE"
		case "VERSION":
			return "0"
		case "BOOL":
			return "false"
		case "JSON":
			return `{}`
		case "ANSWERS":
			return `{"answers":{"question":"fixture"}}`
		default:
			t.Fatalf("no sample for %s %s", operation, kind)
			return ""
		}
	}
	spec, _ := executionipc.StudioExecutionSyntax(operation)
	var args []string
	if spec.Subject != "" && !strings.HasSuffix(spec.Subject, "?") {
		args = append(args, value(spec.Subject))
	}
	for _, option := range strings.Fields(spec.Options) {
		name, kind, _ := strings.Cut(option, ":")
		kind, optional := strings.CutSuffix(kind, "?")
		if optional && name != "key" {
			continue
		}
		operand := value(kind)
		if name == "to" && kind == "ID" {
			operand = interopOther
		}
		args = append(args, "--"+name, operand)
	}
	switch operation {
	case "thread.history":
		args = append(args, "--around", interopID, "--detail", "true")
	case "thread.send":
		args = append(args, "--head", interopOther, "--agent", interopID, "--attachments", interopID+","+interopOther)
	case "schedule.create":
		args = append(args, "--thread", interopOther)
	case "schedule.modify":
		args = append(args, "--message", value("MESSAGE"))
	}
	return args
}
