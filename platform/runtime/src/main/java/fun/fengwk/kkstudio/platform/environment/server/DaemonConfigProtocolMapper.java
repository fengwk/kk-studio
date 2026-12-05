package fun.fengwk.kkstudio.platform.environment.server;

import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspServer;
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

/** 把持久化卡片配置转换为冻结的控制协议类型；repeated LSP 服务器保持原 LinkedHashMap 声明顺序。 */
public final class DaemonConfigProtocolMapper {

  private DaemonConfigProtocolMapper() {}

  public static DaemonConfiguration toProtocol(DaemonConfigDTO config) {
    Objects.requireNonNull(config, "config");
    DaemonConfiguration.Builder builder =
        DaemonConfiguration.newBuilder().setStudioUrl(config.getStudioUrl());
    if (config.getBashExecutable() != null) {
      builder.setBashExecutable(config.getBashExecutable());
    }
    DaemonLocalAgentConfiguration localAgent = config.getLocalAgent();
    if (localAgent != null) {
      builder.setLocalAgent(
          LocalAgentConfiguration.newBuilder()
              .setMaxConcurrentSessions(localAgent.getMaxConcurrentSessions())
              .build());
    }
    DaemonLspConfiguration lsp = config.getLsp();
    if (lsp != null) {
      LspConfiguration.Builder lspBuilder = LspConfiguration.newBuilder();
      for (Map.Entry<String, DaemonLspServerConfiguration> entry : lsp.getServers().entrySet()) {
        DaemonLspServerConfiguration server = entry.getValue();
        lspBuilder.addServers(
            LspServer.newBuilder()
                .setId(entry.getKey())
                .addAllCommand(list(server.getCommand()))
                .addAllExtensions(list(server.getExtensions()))
                .addAllRootMarkers(list(server.getRootMarkers()))
                .addAllFirstMatchMarkers(list(server.getFirstMatchMarkers()))
                .build());
      }
      builder.setLsp(lspBuilder.build());
    }
    if (config.getProxyUrl() != null) {
      builder.setProxyUrl(config.getProxyUrl());
    }
    if (config.getMcpServers() != null) {
      new TreeMap<>(config.getMcpServers())
          .forEach(
              (id, server) -> {
                McpServer.Builder mcpServer = McpServer.newBuilder().setId(id);
                if ("stdio".equals(server.getType())) {
                  List<String> command = new ArrayList<>();
                  command.add(server.getCommand());
                  command.addAll(list(server.getArgs()));
                  McpStdio.Builder stdio = McpStdio.newBuilder().addAllCommand(command);
                  if (server.getEnv() != null) {
                    stdio.putAllEnv(server.getEnv());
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
                builder.addMcpServers(mcpServer.build());
              });
    }
    return builder.build();
  }

  private static List<String> list(List<String> values) {
    return values == null ? List.of() : values;
  }
}
