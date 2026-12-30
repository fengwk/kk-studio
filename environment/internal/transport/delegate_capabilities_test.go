package transport

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

func TestDelegateExecutionCallCapabilityMapping(t *testing.T) {
	const id1 = "11111111-1111-4111-8111-111111111111"

	workspaceArgs := []string{"--thread", "9007199254740993", "--from", "9007199254740994", "--to", "9007199254740995"}
	for _, test := range []struct {
		operation  string
		capability string
		args       []string
		want       bool
	}{
		{operation: "workspace.diff", capability: "local-agent", args: workspaceArgs, want: true},
		{operation: "workspace.diff", capability: "process.exec", args: workspaceArgs, want: true},
		{operation: "thread.send", capability: "local-agent", args: []string{"--key", id1, "--thread", "9007199254740994", "--message", "m", "--control", "9007199254740995"}, want: true},
		{operation: "thread.send", capability: "process.exec", args: []string{"--key", id1, "--thread", "9007199254740994", "--message", "m", "--control", "9007199254740995"}, want: true},
		{operation: "workspace.inspect", capability: "exec", args: []string{"--thread", "9007199254740993"}},
		{operation: "thread.stop", capability: "file", args: []string{"--key", id1, "--thread", "9007199254740994", "--control", "9007199254740995"}},
		{operation: "session.create", capability: "custom-tool", args: []string{"--key", id1, "--agent", "9007199254740994", "--environment", "9007199254740995", "--title", "t", "--message", "m", "--workspace-mode", "MANAGED"}},
	} {
		t.Run(test.operation+"/"+test.capability, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			defer cancel()
			entries := []*p.CapabilityDescriptor{{Name: test.capability, Version: 1}}
			connection, studio, control := managedPeer(t, ctx, DialConfig{Register: func(*ControlConnection) []capability.Registration {
				return []capability.Registration{{
					Name: test.capability, Version: 1, Tool: test.capability == "process.exec" || test.capability == "custom-tool",
					Operations: map[string][]string{
						"local-agent":  {"workspace.diff", "thread.send"},
						"process.exec": {"workspace.diff", "thread.send"},
					}[test.capability],
				}}
			}})
			if err := connection.SendManagement(ctx, readyEnvelope()); err != nil {
				t.Fatal(err)
			}
			readTestEnvelope(t, control)
			stream := openCatalog(t, ctx, studio, entries)
			selectCapabilities(t, stream, []string{test.capability}, false)
			envelope := &p.Envelope{
				MessageType: p.MessageType_EXECUTION_CALL, EnvironmentId: proto.Int64(productionEnvironmentID),
				InvocationId: proto.String("77777777-7777-4777-8777-777777777777"),
				Payload: &p.Envelope_ExecutionCall{ExecutionCall: &p.ExecutionCall{
					Execution: &p.ExecutionIdentity{ExecutionId: 9007199254740993, ControlId: 9007199254740994, Cwd: "/tmp"},
					Operation: test.operation, Args: test.args,
				}},
			}
			if err := connection.SendBusiness(ctx, envelope); test.want {
				if err != nil {
					t.Fatalf("registered operation %q was refused: %v", test.operation, err)
				}
				if got := readTestEnvelope(t, stream); !proto.Equal(got, envelope) {
					t.Fatalf("routed operation = %v, want %v", got, envelope)
				}
			} else if !errors.Is(err, capability.ErrUnavailable) {
				t.Fatalf("unregistered operation %q error = %v, want unavailable", test.operation, err)
			}
		})
	}
}
