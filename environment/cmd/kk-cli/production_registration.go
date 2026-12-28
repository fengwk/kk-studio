package main

import (
	"context"
	"log/slog"

	"github.com/fengwk/kk-studio/environment/internal/capability"
	"github.com/fengwk/kk-studio/environment/internal/config"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/transport"
)

var studioExecutionOperations = []string{
	"plugin.list", "plugin.call", "space.inspect", "session.history", "session.export",
	"agent.list", "agent.inspect", "thread.status",
	"workspace.inspect", "workspace.checkpoint", "workspace.diff", "session.create",
	"thread.branch", "thread.send", "thread.stop", "thread.wait",
}

func productionRegistrations(initial config.DaemonConfig, assembly productionAssembly, execTarget *transport.ExecTarget, declarations []capability.Declaration, c *transport.ControlConnection) []capability.Registration {
	registrations := make([]capability.Registration, 0, len(declarations)+6)
	for _, declaration := range declarations {
		registration := capability.Registration{
			Name: declaration.ID, Version: capability.Version(declaration.ID), Tool: true,
		}
		if declaration.ID == "process.exec" {
			registration.Operations = studioExecutionOperations
			registration.Messages = []protocol.MessageType{protocol.MessageType_EXECUTION_CALL}
		}
		registrations = append(registrations, registration)
	}

	c.BindLocalTurns(assembly.localTurns)
	receiptHandler := c.OperationReceiptHandler(execTarget, assembly.temporaryResources)
	registrations = append(registrations,
		capability.Registration{
			Name: "file", Version: capability.Version("file"),
			Messages: []protocol.MessageType{protocol.MessageType_EXECUTION_CALL, protocol.MessageType_TEMP_PUBLICATION,
				protocol.MessageType_TEMP_PUBLICATION_RESULT, protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY, protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT},
			Operations: []string{"env.cp"},
			Receipts:   []protocol.EnvOperationKey_Kind{protocol.EnvOperationKey_COPY},
			PeerStreams: map[string]capability.PeerStream{
				"file": {
					Serve: c.ServeFilePeer,
					Admit: transport.RecordFilePeerAdmission(assembly.temporaryResources),
				},
			},
			Receive: map[protocol.MessageType]capability.MessageHandler{
				protocol.MessageType_TEMP_PUBLICATION_RESULT:     c.ReceiveTempPublicationResult,
				protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY: receiptHandler,
			},
		},
		capability.Registration{
			Name: "exec", Version: capability.Version("exec"),
			Messages: []protocol.MessageType{protocol.MessageType_EXECUTION_CALL,
				protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY, protocol.MessageType_ENV_OPERATION_RECEIPT_RESULT},
			Operations: []string{"env.list", "env.exec"},
			Receipts:   []protocol.EnvOperationKey_Kind{protocol.EnvOperationKey_EXEC},
			PeerStreams: map[string]capability.PeerStream{
				"exec": {
					Serve: execTarget.ServePeer,
					Admit: execTarget.RecordPeerAdmission,
				},
			},
			Receive: map[protocol.MessageType]capability.MessageHandler{
				protocol.MessageType_ENV_OPERATION_RECEIPT_QUERY: receiptHandler,
			},
		},
		capability.Registration{
			Name: "local-agent", Version: capability.Version("local-agent"),
			Configure: func(ctx context.Context, _ int64, payload []byte) (string, string) {
				return configureLocalAgent(ctx, payload, assembly.configurationApplier, assembly.localAgentSessions)
			},
			Messages: []protocol.MessageType{
				protocol.MessageType_EXECUTION_CALL,
				protocol.MessageType_LOCAL_TURN_CONTROL,
				protocol.MessageType_LOCAL_TURN_RESULT,
			},
			Operations: studioExecutionOperations,
			StudioStreams: func() map[string]capability.StudioStream {
				if assembly.localTurns == nil {
					return nil
				}
				return map[string]capability.StudioStream{
					"agent-turn": {Priority: 1, Serve: transport.AgentTurnHandler(assembly.localTurns)},
				}
			}(),
		},
		capability.Registration{
			Name: "lsp", Version: capability.Version("lsp"),
			Configure: func(ctx context.Context, version int64, payload []byte) (string, string) {
				return configureLSP(ctx, version, payload, assembly.configurationApplier, assembly.lspSettings,
					assembly.lspFacade, assembly.environmentConfig.AwaitSettled, assembly.loadLogin, assembly.loginPath)
			},
		},
		capability.Registration{
			Name: "mcp", Version: capability.Version("mcp"),
			Configure: func(ctx context.Context, _ int64, payload []byte) (string, string) {
				return configureMCP(ctx, payload, assembly.configurationApplier, assembly.mcpServers)
			},
		},
	)

	if build, err := installedCodeServerBuild(initial.DistributionDir); err == nil {
		registrations = append(registrations, capability.Registration{
			Name: "ide", Version: capability.Version("ide"), RuntimeBuild: build,
			Messages: []protocol.MessageType{protocol.MessageType_IDE_COMMAND, protocol.MessageType_IDE_RESULT},
			StudioStreams: map[string]capability.StudioStream{
				"ide-http": {Priority: 1, Serve: c.IDEHTTPHandler(assembly.ideService)},
			},
			PeerStreams: map[string]capability.PeerStream{
				"ide-data": {Serve: transport.IDEDataPeerHandler(assembly.ideService)},
			},
		})
	} else {
		slog.Debug("managed IDE unavailable for capability negotiation", "error", err)
	}
	return registrations
}
