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
	const id2 = "22222222-2222-4222-8222-222222222222"
	const id3 = "33333333-3333-4333-8333-333333333333"
	workspaceArgs := []string{"--thread", id1, "--from", id2, "--to", id3}
	for _, test := range []struct {
		operation  string
		capability string
		args       []string
		want       bool
	}{
		{operation: "workspace.diff", capability: "local-agent", args: workspaceArgs, want: true},
		{operation: "workspace.diff", capability: "process.exec", args: workspaceArgs, want: true},
		{operation: "thread.send", capability: "local-agent", args: []string{"--key", id1, "--thread", id2, "--message", "m", "--control", id3}, want: true},
		{operation: "thread.send", capability: "process.exec", args: []string{"--key", id1, "--thread", id2, "--message", "m", "--control", id3}, want: true},
		{operation: "workspace.inspect", capability: "exec", args: []string{"--thread", id1}},
		{operation: "thread.stop", capability: "file", args: []string{"--key", id1, "--thread", id2, "--control", id3}},
		{operation: "session.create", capability: "custom-tool", args: []string{"--key", id1, "--agent", id2, "--environment", id3, "--title", "t", "--message", "m", "--workspace-mode", "MANAGED"}},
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
				MessageType: p.MessageType_EXECUTION_CALL, EnvironmentId: proto.String(productionEnvironmentID),
				InvocationId: proto.String("77777777-7777-4777-8777-777777777777"),
				Payload: &p.Envelope_ExecutionCall{ExecutionCall: &p.ExecutionCall{
					Execution: &p.ExecutionIdentity{ExecutionId: id1, ControlId: id2, Cwd: "/tmp"},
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
