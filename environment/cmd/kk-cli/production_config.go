package main

import (
	"context"
	"maps"
	"path/filepath"
	"sync"
	"sync/atomic"

	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

// capabilityConfigurationApplier deduplicates successful Studio configuration for process.exec, LocalAgent and MCP
// across control reconnects. Failed applications are not remembered, so Studio can repair them.
// LSP has no Studio capability configuration. prepareProductionEnvironment refreshes its local
// generation when an applied foundation configuration changes the resolved Bash or its login environment.
type capabilityConfigurationApplier struct {
	mu       sync.Mutex
	accepted map[string]proto.Message
}

func (a *capabilityConfigurationApplier) apply(ctx context.Context, capability string, configuration proto.Message, update func() (string, string)) (string, string) {
	if err := ctx.Err(); err != nil {
		return "CONFIGURATION_FAILED", ""
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if previous, ok := a.accepted[capability]; ok && proto.Equal(previous, configuration) {
		return "", ""
	}
	code, field := update()
	if code != "" {
		return code, field
	}
	if a.accepted == nil {
		a.accepted = make(map[string]proto.Message)
	}
	a.accepted[capability] = proto.Clone(configuration)
	return "", ""
}

func (a *capabilityConfigurationApplier) configureProcess(ctx context.Context, _ int64, payload []byte) (string, string) {
	var wire protocol.ProcessConfiguration
	if err := proto.Unmarshal(payload, &wire); err != nil || len(wire.ProtoReflect().GetUnknown()) != 0 || protocol.ValidateProcessVariables(wire.Variables) != nil {
		return "VALIDATION_FAILED", "variables"
	}
	return a.apply(ctx, "process.exec", &wire, func() (string, string) { return "", "" })
}

// Only authenticated Shell and Local launches consume these in-memory snapshots.
func (a *capabilityConfigurationApplier) sessionEnvironment(cli, card string) func() map[string]string {
	return func() map[string]string {
		env := make(map[string]string)
		a.mu.Lock()
		if config, ok := a.accepted["process.exec"].(*protocol.ProcessConfiguration); ok {
			maps.Copy(env, config.Variables)
		}
		a.mu.Unlock()
		env["KK_CLI"] = cli
		env["KK_CLI_SKILL"] = filepath.Join(card, "builtin", "kk-cli", "SKILL.md")
		return env
	}
}

func configureLocalAgent(ctx context.Context, payload []byte, applier *capabilityConfigurationApplier, sessions *atomic.Int64) (string, string) {
	var wire protocol.LocalAgentConfiguration
	if err := proto.Unmarshal(payload, &wire); err != nil {
		return "VALIDATION_FAILED", "localAgent"
	}
	return applier.apply(ctx, "local-agent", &wire, func() (string, string) {
		if len(wire.ProtoReflect().GetUnknown()) != 0 {
			return "VALIDATION_FAILED", "localAgent"
		}
		limit := uint32(defaultLocalAgentSessions)
		if wire.MaxConcurrentSessions != nil {
			limit = wire.GetMaxConcurrentSessions()
		}
		if limit < 1 || limit > 128 {
			return "VALIDATION_FAILED", "localAgent.maxConcurrentSessions"
		}
		sessions.Store(int64(limit))
		return "", ""
	})
}

func configureMCP(ctx context.Context, payload []byte, applier *capabilityConfigurationApplier, manager *hostmcp.Manager) (string, string) {
	var wire protocol.McpConfiguration
	if err := proto.Unmarshal(payload, &wire); err != nil {
		return "VALIDATION_FAILED", "mcp"
	}
	return applier.apply(ctx, "mcp", &wire, func() (string, string) {
		if len(wire.ProtoReflect().GetUnknown()) != 0 {
			return "VALIDATION_FAILED", "mcp"
		}
		if err := protocol.ValidateMCPServers(wire.Servers); err != nil {
			return "VALIDATION_FAILED", "mcp.servers"
		}
		for _, server := range wire.Servers {
			if len(server.ProtoReflect().GetUnknown()) != 0 {
				return "VALIDATION_FAILED", "mcp.servers"
			}
			switch transport := server.GetTransport().(type) {
			case *protocol.McpServer_Stdio:
				if len(transport.Stdio.ProtoReflect().GetUnknown()) != 0 {
					return "VALIDATION_FAILED", "mcp.servers"
				}
			case *protocol.McpServer_Http:
				if len(transport.Http.ProtoReflect().GetUnknown()) != 0 {
					return "VALIDATION_FAILED", "mcp.servers"
				}
			}
		}
		manager.Publish(wire.Servers)
		return "", ""
	})
}
