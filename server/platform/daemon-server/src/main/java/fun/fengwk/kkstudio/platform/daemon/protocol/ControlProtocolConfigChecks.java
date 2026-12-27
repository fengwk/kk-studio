package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireCapabilityId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireHttpOrigin;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireInt64;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePattern;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireSingleLine;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_BASH_EXECUTABLE_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_CONFIG_URL_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LSP_ENV_ENTRIES;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LSP_ENV_KEY_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_LSP_ENV_VALUE_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_MCP_CWD_CHARS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_MCP_TIMEOUT_SECONDS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_MCP_TOOL_NAMES;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_MCP_TOOL_NAME_CHARS;

import com.google.protobuf.InvalidProtocolBufferException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class ControlProtocolConfigChecks {

  private ControlProtocolConfigChecks() {}

  private static final Pattern LSP_ENV_KEY_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
  private static final Pattern WINDOWS_DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:[\\\\/].*");
  private static final Pattern CONFIG_ERROR_CODE_PATTERN =
      Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");

  static void validatePayload(Envelope envelope) {
    switch (envelope.getMessageType()) {
      case ENVIRONMENT_CONFIG -> {
        requirePayload(envelope, Envelope.PayloadCase.ENVIRONMENT_CONFIG, "ENVIRONMENT_CONFIG");
        validateEnvironmentConfig(envelope.getEnvironmentConfig());
      }
      case CAPABILITY_CONFIG -> {
        requirePayload(envelope, Envelope.PayloadCase.CAPABILITY_CONFIG, "CAPABILITY_CONFIG");
        validateCapabilityConfig(envelope.getCapabilityConfig());
      }
      case CAPABILITY_CONFIG_RESULT -> {
        requirePayload(
            envelope, Envelope.PayloadCase.CAPABILITY_CONFIG_RESULT, "CAPABILITY_CONFIG_RESULT");
        validateCapabilityConfigResult(envelope.getCapabilityConfigResult());
      }
      default -> throw new ControlProtocolException(
          "unsupported messageType: " + envelope.getMessageType());
    }
  }

  private static void validateCapabilityConfig(CapabilityConfig config) {
    requireNoUnknown(config, "capabilityConfig");
    requireCapabilityId(config.getCapability());
    requireInt64(true, config.getVersion(), "capabilityConfig.version", 0, Long.MAX_VALUE);
    try {
      switch (config.getCapability()) {
        case "lsp" -> validateLspConfiguration(LspConfiguration.parseFrom(config.getPayload()));
        case "mcp" -> validateMcpConfiguration(McpConfiguration.parseFrom(config.getPayload()));
        default -> {
          // Other capability payloads are defined by their owning capability.
        }
      }
    } catch (InvalidProtocolBufferException error) {
      throw new ControlProtocolException("capabilityConfig.payload is invalid", error);
    }
  }

  private static void validateLspConfiguration(LspConfiguration configuration) {
    for (LspServer server : configuration.getServersList()) {
      validateEnvironment(server.getEnvMap(), "lsp.server.env");
    }
  }

  private static void validateEnvironment(Map<String, String> environment, String name) {
    if (environment.size() > MAX_LSP_ENV_ENTRIES) {
      throw new ControlProtocolException(name + " exceeds " + MAX_LSP_ENV_ENTRIES + " entries");
    }
    for (Map.Entry<String, String> entry : environment.entrySet()) {
      requirePattern(true, entry.getKey(), name + " key", LSP_ENV_KEY_PATTERN);
      requireText(true, entry.getKey(), name + " key", MAX_LSP_ENV_KEY_CHARS, true);
      String value =
          requireText(true, entry.getValue(), name + " value", MAX_LSP_ENV_VALUE_CHARS, false);
      requireNoIsoControls(value, name + " value");
    }
  }

  private static void validateMcpConfiguration(McpConfiguration configuration) {
    for (McpServer server : configuration.getServersList()) {
      int timeoutSeconds = server.getTimeoutSeconds();
      if (timeoutSeconds < 0 || timeoutSeconds > MAX_MCP_TIMEOUT_SECONDS) {
        throw new ControlProtocolException(
            "mcp.server.timeoutSeconds must be 0 or in 1.." + MAX_MCP_TIMEOUT_SECONDS);
      }
      validateToolNames(server.getIncludeToolsList(), "mcp.server.includeTools");
      validateToolNames(server.getExcludeToolsList(), "mcp.server.excludeTools");
      if (server.hasStdio() && !server.getStdio().getCwd().isEmpty()) {
        String cwd =
            requireText(
                true, server.getStdio().getCwd(), "mcp.server.stdio.cwd", MAX_MCP_CWD_CHARS, true);
        requireNoIsoControls(cwd, "mcp.server.stdio.cwd");
        if (!(cwd.equals("~") || cwd.startsWith("~/") || isAbsolutePath(cwd))) {
          throw new ControlProtocolException("mcp.server.stdio.cwd must be absolute, ~, or ~/...");
        }
      }
    }
  }

  private static void validateToolNames(List<String> names, String name) {
    if (names.size() > MAX_MCP_TOOL_NAMES) {
      throw new ControlProtocolException(name + " exceeds " + MAX_MCP_TOOL_NAMES + " items");
    }
    Set<String> uniqueNames = new HashSet<>();
    for (String item : names) {
      requireText(true, item, name, MAX_MCP_TOOL_NAME_CHARS, true);
      requireNoIsoControls(item, name);
      if (!uniqueNames.add(item)) {
        throw new ControlProtocolException(name + " must not contain duplicate names");
      }
    }
  }

  private static boolean isAbsolutePath(String path) {
    return path.startsWith("/")
        || WINDOWS_DRIVE_PREFIX.matcher(path).matches()
        || path.startsWith("\\\\");
  }

  private static void requireNoIsoControls(String value, String name) {
    if (value.codePoints().anyMatch(Character::isISOControl)
        || value.indexOf('\u2028') >= 0
        || value.indexOf('\u2029') >= 0) {
      throw new ControlProtocolException(name + " must not contain control characters");
    }
  }

  private static void validateCapabilityConfigResult(CapabilityConfigResult result) {
    requireNoUnknown(result, "capabilityConfigResult");
    requireCapabilityId(result.getCapability());
    requireInt64(true, result.getVersion(), "capabilityConfigResult.version", 0, Long.MAX_VALUE);
    if (!result.getCode().isEmpty()) {
      requirePattern(
          true, result.getCode(), "capabilityConfigResult.code", CONFIG_ERROR_CODE_PATTERN);
      if (!result.getField().isEmpty()) {
        requireSingleLine(true, result.getField(), "capabilityConfigResult.field", 256);
      }
    } else if (!result.getField().isEmpty()) {
      throw new ControlProtocolException("capabilityConfigResult.field requires an error code");
    }
  }

  private static void validateEnvironmentConfig(EnvironmentConfig environmentConfig) {
    requireInt64(
        environmentConfig.hasVersion(),
        environmentConfig.getVersion(),
        "environmentConfig.version",
        0,
        Long.MAX_VALUE);
    if (!environmentConfig.hasConfig()) {
      throw new ControlProtocolException("environmentConfig.config is required");
    }
    validateDaemonConfiguration(environmentConfig.getConfig(), "environmentConfig.config");
  }

  private static void validateDaemonConfiguration(DaemonConfiguration config, String path) {
    if (config.hasBashExecutable()) {
      requireSingleLine(
          true, config.getBashExecutable(), path + ".bashExecutable", MAX_BASH_EXECUTABLE_CHARS);
    }
    if (config.hasProxyUrl()) {
      requireProxyUrl(config.getProxyUrl(), path + ".proxyUrl");
    }
  }

  static void validateConfigurationStatus(ConfigurationStatus configuration, String path) {
    if (configuration.hasAppliedVersion()) {
      requireInt64(
          true, configuration.getAppliedVersion(), path + ".appliedVersion", 0, Long.MAX_VALUE);
    }
    if (configuration.hasProxyUrl()) {
      if (!configuration.hasAppliedVersion()) {
        throw new ControlProtocolException(path + ".proxyUrl requires appliedVersion");
      }
      requireProxyUrl(configuration.getProxyUrl(), path + ".proxyUrl");
    }
    if (configuration.hasError()) {
      ConfigurationError error = configuration.getError();
      requireInt64(
          error.hasVersion(), error.getVersion(), path + ".error.version", 0, Long.MAX_VALUE);
      String code = requireText(true, error.getCode(), path + ".error.code", 64, true);
      if (!CONFIG_ERROR_CODE_PATTERN.matcher(code).matches()) {
        throw new ControlProtocolException(
            path + ".error.code must be a stable upper-snake-case identifier");
      }
      if (error.hasField()) {
        requireSingleLine(true, error.getField(), path + ".error.field", 256);
      }
    }
  }

  private static void requireProxyUrl(String value, String path) {
    requireHttpOrigin(requireText(true, value, path, MAX_CONFIG_URL_CHARS, true), path, true);
  }
}
