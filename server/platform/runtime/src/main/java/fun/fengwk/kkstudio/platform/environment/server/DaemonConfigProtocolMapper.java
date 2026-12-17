package fun.fengwk.kkstudio.platform.environment.server;

import com.google.protobuf.ByteString;

import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspServer;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpHttp;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpServer;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpStdio;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLspConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLspServerConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Maps persisted card configuration to foundation settings and separate capability payloads. */
public final class DaemonConfigProtocolMapper {
  private DaemonConfigProtocolMapper() {}

  /** Foundation settings contain only bash and proxy configuration. */
  public static DaemonConfiguration toProtocol(DaemonConfigDTO config) {
    Objects.requireNonNull(config, "config");
    DaemonConfiguration.Builder builder = DaemonConfiguration.newBuilder();
    if (config.getBashExecutable() != null) {
      builder.setBashExecutable(config.getBashExecutable());
    }
    if (config.getProxyUrl() != null) {
      builder.setProxyUrl(config.getProxyUrl());
    }
    return builder.build();
  }

  /**
   * Every capability is present so an empty payload clears any previously applied configuration.
   */
  public static Map<String, ByteString> toCapabilityConfigs(DaemonConfigDTO config) {
    Objects.requireNonNull(config, "config");
    Map<String, ByteString> capabilityConfigs = new TreeMap<>();

    LspConfiguration.Builder lspBuilder = LspConfiguration.newBuilder();
    DaemonLspConfiguration lsp = config.getLsp();
    if (lsp != null) {
      for (Map.Entry<String, DaemonLspServerConfiguration> entry : lsp.getServers().entrySet()) {
        DaemonLspServerConfiguration server = entry.getValue();
        if (!server.isEnabled()) {
          continue;
        }
        LspServer.Builder protocolServer =
            LspServer.newBuilder()
                .setId(entry.getKey())
                .addAllCommand(list(server.getCommand()))
                .addAllExtensions(list(server.getExtensions()))
                .addAllRootMarkers(list(server.getRootMarkers()))
                .addAllFirstMatchMarkers(list(server.getFirstMatchMarkers()));
        if (server.getEnv() != null) {
          protocolServer.putAllEnv(server.getEnv());
        }
        lspBuilder.addServers(protocolServer.build());
      }
    }
    capabilityConfigs.put("lsp", lspBuilder.build().toByteString());

    LocalAgentConfiguration.Builder localAgentBuilder = LocalAgentConfiguration.newBuilder();
    DaemonLocalAgentConfiguration localAgent = config.getLocalAgent();
    if (localAgent != null) {
      localAgentBuilder.setMaxConcurrentSessions(localAgent.getMaxConcurrentSessions());
    }
    capabilityConfigs.put("local-agent", localAgentBuilder.build().toByteString());

    McpConfiguration.Builder mcpBuilder = McpConfiguration.newBuilder();
    if (config.getMcpServers() != null) {
      new TreeMap<>(config.getMcpServers())
          .forEach(
              (id, server) -> {
                if (!server.isEnabled()) {
                  return;
                }
                McpServer.Builder mcpServer = McpServer.newBuilder().setId(id);
                if (server.getTimeoutSeconds() != null) {
                  mcpServer.setTimeoutSeconds(server.getTimeoutSeconds());
                }
                mcpServer.addAllIncludeTools(list(server.getIncludeTools()));
                mcpServer.addAllExcludeTools(list(server.getExcludeTools()));
                if ("stdio".equals(server.getType())) {
                  List<String> command = new ArrayList<>();
                  command.add(server.getCommand());
                  command.addAll(list(server.getArgs()));
                  McpStdio.Builder stdio = McpStdio.newBuilder().addAllCommand(command);
                  if (server.getEnv() != null) {
                    stdio.putAllEnv(server.getEnv());
                  }
                  if (server.getCwd() != null) {
                    stdio.setCwd(server.getCwd());
                  }
                  mcpServer.setStdio(stdio.build());
                } else if ("http".equals(server.getType())) {
                  McpHttp.Builder http = McpHttp.newBuilder().setUrl(server.getUrl());
                  if (server.getHeaders() != null) {
                    http.putAllHeaders(server.getHeaders());
                  }
                  mcpServer.setHttp(http.build());
                } else {
                  throw new IllegalArgumentException("daemonConfig.mcpServers.type is invalid");
                }
                mcpBuilder.addServers(mcpServer.build());
              });
    }
    capabilityConfigs.put("mcp", mcpBuilder.build().toByteString());
    return Map.copyOf(capabilityConfigs);
  }

  private static List<String> list(List<String> values) {
    return values == null ? List.of() : values;
  }
}
