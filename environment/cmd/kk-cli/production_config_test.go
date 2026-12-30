package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"runtime"
	"sync/atomic"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

func TestCapabilityConfigurationApplierRetriesFailureAndSkipsReconnectReplay(t *testing.T) {
	var applier capabilityConfigurationApplier
	payload := &protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(8)}
	var applies atomic.Int32
	code, field := applier.apply(context.Background(), "lsp", payload, func() (string, string) {
		applies.Add(1)
		return "VALIDATION_FAILED", "lsp.servers"
	})
	if code != "VALIDATION_FAILED" || field != "lsp.servers" || applies.Load() != 1 {
		t.Fatalf("failed config result = %q %q; applications=%d", code, field, applies.Load())
	}
	code, field = applier.apply(context.Background(), "lsp", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	})
	if code != "" || field != "" || applies.Load() != 2 {
		t.Fatalf("repaired config result = %q %q; applications=%d", code, field, applies.Load())
	}
	code, field = applier.apply(context.Background(), "lsp", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	})
	if code != "" || field != "" || applies.Load() != 2 {
		t.Fatalf("identical reconnect replay = %q %q; applications=%d", code, field, applies.Load())
	}
	if code, field = applier.apply(context.Background(), "local-agent", payload, func() (string, string) {
		applies.Add(1)
		return "", ""
	}); code != "" || field != "" || applies.Load() != 3 {
		t.Fatalf("separate capability application = %q %q; applications=%d", code, field, applies.Load())
	}
}

func TestCapabilityConfigurationReplayIgnoresMCPMapWireOrdering(t *testing.T) {
	configuration := &protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "tools", Transport: &protocol.McpServer_Http{Http: &protocol.McpHttp{
		Url: "https://mcp.example/tools", Headers: map[string]string{"Authorization": "secret", "X-Workspace": "sample"},
	}}}}}
	first, err := proto.Marshal(configuration)
	if err != nil {
		t.Fatal(err)
	}
	var reordered []byte
	for range 128 {
		candidate, err := proto.Marshal(configuration)
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(first, candidate) {
			reordered = candidate
			break
		}
	}
	if reordered == nil {
		t.Fatal("MCP map serialization did not produce alternate entry ordering")
	}
	var firstMessage, reorderedMessage protocol.McpConfiguration
	if err := proto.Unmarshal(first, &firstMessage); err != nil {
		t.Fatal(err)
	}
	if err := proto.Unmarshal(reordered, &reorderedMessage); err != nil {
		t.Fatal(err)
	}
	if !proto.Equal(&firstMessage, &reorderedMessage) {
		t.Fatal("map-entry order changed the decoded MCP configuration")
	}
	var applier capabilityConfigurationApplier
	var applies atomic.Int32
	for _, message := range []*protocol.McpConfiguration{&firstMessage, &reorderedMessage} {
		code, field := applier.apply(context.Background(), "mcp", message, func() (string, string) {
			applies.Add(1)
			return "", ""
		})
		if code != "" || field != "" {
			t.Fatalf("MCP replay = %q %q", code, field)
		}
	}
	if applies.Load() != 1 {
		t.Fatalf("equivalent MCP map payloads applied %d times, want once", applies.Load())
	}
}

func TestConfigureLocalAgentValidatesAndSkipsIdenticalConfiguration(t *testing.T) {
	var applier capabilityConfigurationApplier
	var limit atomic.Int64
	invalid, err := proto.Marshal(&protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(129)})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureLocalAgent(context.Background(), invalid, &applier, &limit); code != "VALIDATION_FAILED" || field != "localAgent.maxConcurrentSessions" {
		t.Fatalf("invalid local-agent configuration = %q %q", code, field)
	}
	if limit.Load() != 0 {
		t.Fatalf("invalid configuration changed concurrency limit: %d", limit.Load())
	}
	payload, err := proto.Marshal(&protocol.LocalAgentConfiguration{MaxConcurrentSessions: proto.Uint32(12)})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if code, field := configureLocalAgent(context.Background(), payload, &applier, &limit); code != "" || field != "" {
			t.Fatalf("local-agent configuration = %q %q", code, field)
		}
	}
	if limit.Load() != 12 {
		t.Fatalf("applied concurrency limit = %d, want 12", limit.Load())
	}
}

func TestConfigureMCPValidatesAndAcceptsIdenticalReplay(t *testing.T) {
	manager := hostmcp.New(context.Background(), nil, nil)
	defer manager.Close()
	var applier capabilityConfigurationApplier
	invalid, err := proto.Marshal(&protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "missing-transport"}}})
	if err != nil {
		t.Fatal(err)
	}
	if code, field := configureMCP(context.Background(), invalid, &applier, manager); code != "VALIDATION_FAILED" || field != "mcp.servers" {
		t.Fatalf("invalid MCP configuration = %q %q", code, field)
	}
	valid, err := proto.Marshal(&protocol.McpConfiguration{Servers: []*protocol.McpServer{{Id: "stdio", Transport: &protocol.McpServer_Stdio{Stdio: &protocol.McpStdio{Command: []string{"mcp-server"}}}}}})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if code, field := configureMCP(context.Background(), valid, &applier, manager); code != "" || field != "" {
			t.Fatalf("MCP configuration = %q %q", code, field)
		}
	}
}
