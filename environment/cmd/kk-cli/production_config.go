package main

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/hostmcp"
	"github.com/fengwk/kk-studio/environment/internal/lsp"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	daemonruntime "github.com/fengwk/kk-studio/environment/internal/runtime"
	"google.golang.org/protobuf/proto"
)

// capabilityConfigurationApplier makes a successful capability configuration idempotent across
// control reconnects. Failed applications are deliberately not remembered, so Studio can repair them.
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

type lspConfigurationState struct {
	mu      sync.Mutex
	servers []config.LSPServerConfig
}

type lspStatePrepared struct {
	prepared daemonruntime.PreparedConfiguration
	state    *lspConfigurationState
	once     sync.Once
}

func (p *lspStatePrepared) Config() config.DaemonConfig { return p.prepared.Config() }
func (p *lspStatePrepared) unlock()                     { p.once.Do(p.state.mu.Unlock) }
func (p *lspStatePrepared) Publish() (func() error, error) {
	defer p.unlock()
	return p.prepared.Publish()
}
func (p *lspStatePrepared) Retire() error {
	defer p.unlock()
	return p.prepared.Retire()
}

func cloneLSPServers(input []config.LSPServerConfig) []config.LSPServerConfig {
	result := make([]config.LSPServerConfig, len(input))
	for i, server := range input {
		var env map[string]string
		if server.Env != nil {
			env = make(map[string]string, len(server.Env))
			for key, value := range server.Env {
				env[key] = value
			}
		}
		result[i] = config.LSPServerConfig{
			ID:                server.ID,
			Command:           append([]string(nil), server.Command...),
			Extensions:        append([]string(nil), server.Extensions...),
			RootMarkers:       append([]string(nil), server.RootMarkers...),
			FirstMatchMarkers: append([]string(nil), server.FirstMatchMarkers...),
			Env:               env,
		}
	}
	return result
}

const lspFoundationWaitTimeout = 10 * time.Second

func configureLSP(ctx context.Context, version int64, payload []byte, applier *capabilityConfigurationApplier, state *lspConfigurationState,
	facade *lsp.Facade, awaitFoundation func(context.Context, int64) (config.DaemonConfig, error), load loginEnvironmentLoader, loginPath *localAgentPath) (string, string) {
	var wire protocol.LspConfiguration
	if err := proto.Unmarshal(payload, &wire); err != nil {
		return "VALIDATION_FAILED", "lsp"
	}
	waitCtx, cancel := context.WithTimeout(ctx, lspFoundationWaitTimeout)
	current, err := awaitFoundation(waitCtx, version)
	cancel()
	if err != nil {
		return "CONFIGURATION_FAILED", "environment"
	}
	return applier.apply(ctx, "lsp", &wire, func() (string, string) {
		state.mu.Lock()
		defer state.mu.Unlock()
		servers, err := config.BuildLSPConfiguration(&wire)
		if err != nil {
			return "VALIDATION_FAILED", configurationField(err, "lsp")
		}
		environment, err := prepareLoginEnvironment(ctx, &current, load)
		if err != nil {
			return "CONFIGURATION_FAILED", "bashExecutable"
		}
		baseOptions := lsp.ResolverOptionsForEnvironment(environment)
		baseResolver := lsp.NewExecutableResolver(baseOptions)
		for _, server := range servers {
			resolver := baseResolver
			if len(server.Env) > 0 {
				resolver = lsp.NewExecutableResolver(lsp.ResolverOptionsWithEnvironment(baseOptions, server.Env))
			}
			if _, ok := resolver.Resolve(server.Command[0]); !ok {
				return "VALIDATION_FAILED", "lsp.servers." + server.ID + ".command"
			}
		}
		prepared, err := facade.Prepare(servers, environment)
		if err != nil {
			return "VALIDATION_FAILED", "lsp"
		}
		if err := prepared.Publish(); err != nil {
			_ = prepared.Retire()
			return "CONFIGURATION_FAILED", "lsp"
		}
		state.servers = cloneLSPServers(servers)
		loginPath.publish(lsp.ResolverOptionsForEnvironment(environment).Path)
		return "", ""
	})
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
		limit := uint32(4)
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

func configurationField(err error, fallback string) string {
	var validation *config.EnvironmentConfigError
	if errors.As(err, &validation) && validation.Field != "" {
		return validation.Field
	}
	return fallback
}
