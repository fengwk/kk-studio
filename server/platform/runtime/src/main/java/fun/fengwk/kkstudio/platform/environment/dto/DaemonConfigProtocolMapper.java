package fun.fengwk.kkstudio.platform.environment.dto;

import com.google.protobuf.ByteString;

import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpHttp;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpServer;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpStdio;
import fun.fengwk.kkstudio.platform.daemon.protocol.ProcessConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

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

    capabilityConfigs.put(
        "process.exec",
        ProcessConfiguration.newBuilder()
            .putAllVariables(
                variables(config.getEnvironmentVariables(), config.getSkillVariables()))
            .build()
            .toByteString());

    LocalAgentConfiguration.Builder localAgentBuilder =
        LocalAgentConfiguration.newBuilder()
            .setMaxConcurrentSessions(config.getLocalAgent().getMaxConcurrentSessions());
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
                  stdio.putAllEnv(variables(config.getEnvironmentVariables(), server.getEnv()));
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

  private static final Pattern RESERVED =
      Pattern.compile(
          "(?i)(KK_.*|LD_.*|DYLD_.*|BASH_.*|PATH|HOME|USERPROFILE|SYSTEMROOT|WINDIR|COMSPEC|"
              + "PATHEXT|SHELL|SHELLOPTS|ENV|IFS|CDPATH|NODE_OPTIONS|NODE_PATH|PYTHONPATH|"
              + "PYTHONHOME|JAVA_TOOL_OPTIONS|_JAVA_OPTIONS|JDK_JAVA_OPTIONS|RUBYOPT|PERL5OPT)");

  /** Validate a standalone asset even before it is enabled or selected by an environment. */
  public static void validateProcessVariables(Map<String, String> values) {
    variables(Map.of(), values);
  }

  private static Map<String, String> variables(
      Map<String, String> base, Map<String, String> extra) {
    Map<String, String> result = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    addVariables(result, base);
    addVariables(result, extra);
    if (result.size() > ControlProtocolValidator.MAX_MCP_SECRET_ENTRIES) {
      throw new IllegalArgumentException("daemonConfig: too many process variables");
    }
    return result;
  }

  private static void addVariables(Map<String, String> result, Map<String, String> variables) {
    if (variables == null) {
      return;
    }
    variables.forEach(
        (key, value) -> {
          if (key == null
              || key.length() > ControlProtocolValidator.MAX_MCP_SECRET_KEY_CHARS
              || !key.matches("[a-zA-Z_][a-zA-Z0-9_]*")
              || RESERVED.matcher(key).matches()
              || value == null
              || value.length() > ControlProtocolValidator.MAX_CONFIG_STRING_CHARS
              || value
                  .codePoints()
                  .anyMatch(
                      c ->
                          Character.isISOControl(c)
                              || c == 0x2028
                              || c == 0x2029
                              || Character.getType(c) == Character.SURROGATE)
              || (result.containsKey(key) && !result.keySet().stream().anyMatch(key::equals))) {
            throw new IllegalArgumentException(
                "daemonConfig: invalid or reserved process variable");
          }
          result.put(key, value);
        });
  }

  private static List<String> list(List<String> values) {
    return values == null ? List.of() : values;
  }
}
