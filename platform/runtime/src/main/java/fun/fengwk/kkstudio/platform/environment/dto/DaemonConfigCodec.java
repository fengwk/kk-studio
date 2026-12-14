package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvironmentConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.environment.server.DaemonConfigProtocolMapper;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 卡片 Daemon 配置的唯一结构与取值校验边界。
 *
 * <p>错误只包含字段路径与规则，不包含输入值或解析器异常。parse 严格校验 JSON 的实际类型且拒绝未知字段；validate 同样校验程序构造的模型，返回独立、 规范化的完整配置。
 *
 * <p>上限直接引用协议侧定义：字段上限来自 {@link ControlProtocolValidator} 的 {@code MAX_*} 常量；基础配置和各 capability
 * 配置分别按对应的实际信封与单帧预算校验，capability payload 包含已合并的 MCP secrets。
 */
public final class DaemonConfigCodec {
  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final ObjectMapper CANONICAL =
      JsonMapper.builder()
          .changeDefaultPropertyInclusion(
              inclusion -> inclusion.withValueInclusion(JsonInclude.Include.ALWAYS))
          .build();
  private static final Pattern LSP_ENV_KEY_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
  private static final Pattern WINDOWS_DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:[\\\\/].*");

  private DaemonConfigCodec() {}

  /** 从持久化或本地信封中的 {@code daemonConfig} 对象读取配置。 */
  public static DaemonConfigDTO read(String json) {
    if (json == null) {
      throw new IllegalArgumentException("daemonConfig: must be an object");
    }
    JsonNode node;
    try {
      node = MAPPER.readTree(json);
    } catch (JacksonException error) {
      throw new IllegalArgumentException(
          "daemonConfig: must be valid JSON without duplicate keys or trailing data");
    }
    return parse(node);
  }

  public static DaemonConfigDTO parse(JsonNode node) {
    object(
        node,
        "daemonConfig",
        Set.of(
            "bashExecutable",
            "lsp",
            "proxyUrl",
            "mcpServers",
            "builtinAgentsMdPaths",
            "localAgent"));
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setBashExecutable(text(node.get("bashExecutable"), "daemonConfig.bashExecutable"));
    JsonNode lsp = node.get("lsp");
    config.setLsp(absent(lsp) ? null : parseLspNode(lsp));
    config.setProxyUrl(text(node.get("proxyUrl"), "daemonConfig.proxyUrl"));
    JsonNode mcpServers = node.get("mcpServers");
    config.setMcpServers(absent(mcpServers) ? null : parseMcpServers(mcpServers));
    JsonNode builtinAgentsMdPaths = node.get("builtinAgentsMdPaths");
    if (builtinAgentsMdPaths != null) {
      if (builtinAgentsMdPaths.isNull()) {
        throw invalid("daemonConfig.builtinAgentsMdPaths", "must be an array");
      }
      config.setBuiltinAgentsMdPaths(
          textList(builtinAgentsMdPaths, "daemonConfig.builtinAgentsMdPaths"));
    }
    JsonNode localAgent = node.get("localAgent");
    if (localAgent != null) {
      config.setLocalAgent(absent(localAgent) ? null : parseLocalAgent(localAgent));
    }
    return validate(config);
  }

  private static Map<String, DaemonMcpServerConfiguration> parseMcpServers(JsonNode node) {
    if (!node.isObject()) {
      throw invalid("daemonConfig.mcpServers", "must be an object");
    }
    Map<String, DaemonMcpServerConfiguration> servers = new LinkedHashMap<>();
    node.properties()
        .forEach(
            entry -> {
              String id = entry.getKey();
              serverId(id);
              String path = "daemonConfig.mcpServers." + id;
              JsonNode server = entry.getValue();
              object(
                  server,
                  path,
                  Set.of(
                      "enabled",
                      "description",
                      "timeoutSeconds",
                      "cwd",
                      "includeTools",
                      "excludeTools",
                      "type",
                      "command",
                      "args",
                      "url",
                      "env",
                      "headers"));
              DaemonMcpServerConfiguration parsed = new DaemonMcpServerConfiguration();
              parsed.setEnabled(booleanValue(server.get("enabled"), path + ".enabled", true));
              parsed.setDescription(text(server.get("description"), path + ".description"));
              parsed.setTimeoutSeconds(
                  integerValue(server.get("timeoutSeconds"), path + ".timeoutSeconds"));
              parsed.setCwd(text(server.get("cwd"), path + ".cwd"));
              parsed.setIncludeTools(textList(server.get("includeTools"), path + ".includeTools"));
              parsed.setExcludeTools(textList(server.get("excludeTools"), path + ".excludeTools"));
              parsed.setType(text(server.get("type"), path + ".type"));
              parsed.setCommand(text(server.get("command"), path + ".command"));
              parsed.setArgs(textList(server.get("args"), path + ".args"));
              parsed.setUrl(text(server.get("url"), path + ".url"));
              parsed.setEnv(stringMap(server.get("env"), path + ".env"));
              parsed.setHeaders(stringMap(server.get("headers"), path + ".headers"));
              servers.put(id, parsed);
            });
    return servers;
  }

  private static DaemonLocalAgentConfiguration parseLocalAgent(JsonNode node) {
    object(node, "daemonConfig.localAgent", Set.of("maxConcurrentSessions"));
    JsonNode limit = node.get("maxConcurrentSessions");
    if (limit != null && !limit.isNull() && !limit.isIntegralNumber()) {
      throw invalid("daemonConfig.localAgent.maxConcurrentSessions", "must be an integer");
    }
    DaemonLocalAgentConfiguration parsed = new DaemonLocalAgentConfiguration();
    if (limit == null) {
      parsed.setMaxConcurrentSessions(4);
    } else if (limit.isNull()) {
      parsed.setMaxConcurrentSessions(null);
    } else {
      try {
        parsed.setMaxConcurrentSessions(Integer.valueOf(limit.toString()));
      } catch (NumberFormatException error) {
        throw invalid("daemonConfig.localAgent.maxConcurrentSessions", "must be an integer");
      }
    }
    return parsed;
  }

  private static Map<String, String> stringMap(JsonNode node, String path) {
    if (absent(node)) {
      return null;
    }
    if (!node.isObject()) {
      throw invalid(path, "must be an object of strings");
    }
    Map<String, String> values = new LinkedHashMap<>();
    node.properties()
        .forEach(
            entry -> {
              if (!entry.getValue().isString()) {
                throw invalid(path, "must be an object of strings");
              }
              values.put(entry.getKey(), entry.getValue().stringValue());
            });
    return values;
  }

  private static DaemonLspConfiguration parseLspNode(JsonNode node) {
    object(node, "daemonConfig.lsp", Set.of("servers"));
    JsonNode servers = node.get("servers");
    if (servers == null || !servers.isObject()) {
      throw invalid("daemonConfig.lsp.servers", "must be an object");
    }
    Map<String, DaemonLspServerConfiguration> parsed = new LinkedHashMap<>();
    servers
        .properties()
        .forEach(
            entry -> {
              String id = entry.getKey();
              serverId(id);
              String path = "daemonConfig.lsp.servers." + id;
              JsonNode server = entry.getValue();
              object(
                  server,
                  path,
                  Set.of(
                      "enabled",
                      "command",
                      "extensions",
                      "rootMarkers",
                      "firstMatchMarkers",
                      "env"));
              DaemonLspServerConfiguration value = new DaemonLspServerConfiguration();
              value.setEnabled(booleanValue(server.get("enabled"), path + ".enabled", true));
              value.setCommand(textList(server.get("command"), path + ".command"));
              value.setExtensions(textList(server.get("extensions"), path + ".extensions"));
              value.setRootMarkers(textList(server.get("rootMarkers"), path + ".rootMarkers"));
              value.setFirstMatchMarkers(
                  textList(server.get("firstMatchMarkers"), path + ".firstMatchMarkers"));
              value.setEnv(stringMap(server.get("env"), path + ".env"));
              parsed.put(id, value);
            });
    DaemonLspConfiguration config = new DaemonLspConfiguration();
    config.setServers(parsed);
    return config;
  }

  public static DaemonConfigDTO validate(DaemonConfigDTO config) {
    if (config == null) {
      throw invalid("daemonConfig", "must be an object");
    }
    DaemonConfigDTO result = new DaemonConfigDTO();
    result.setBashExecutable(bashExecutable(config.getBashExecutable()));
    result.setLsp(config.getLsp() == null ? null : validateLsp(config.getLsp()));
    result.setProxyUrl(proxy(config.getProxyUrl()));
    result.setMcpServers(validateMcpServers(config.getMcpServers()));
    result.setBuiltinAgentsMdPaths(builtinAgentsMdPaths(config.getBuiltinAgentsMdPaths()));
    result.setLocalAgent(validateLocalAgent(config.getLocalAgent()));
    requireDeliverable(result);
    return result;
  }

  /** Maximum protobuf message bytes that fit in a single outbound frame, including its prefix. */
  private static final int MAX_DELIVERABLE_MESSAGE_BYTES =
      Math.min(
          ControlFraming.MAX_MESSAGE_BYTES,
          ControlFraming.MAX_OUTBOUND_BYTES - ControlFraming.PREFIX_BYTES);

  /**
   * Envelope metadata uses a canonical UUID and the largest valid version for worst-case sizing.
   */
  private static final String SERIALIZED_ENVIRONMENT_ID = "00000000-0000-4000-8000-000000000000";

  /**
   * Validate the exact independently framed foundation and capability payloads sent by the daemon.
   */
  private static void requireDeliverable(DaemonConfigDTO config) {
    Envelope foundation =
        Envelope.newBuilder()
            .setMessageType(MessageType.ENVIRONMENT_CONFIG)
            .setEnvironmentId(SERIALIZED_ENVIRONMENT_ID)
            .setEnvironmentConfig(
                EnvironmentConfig.newBuilder()
                    .setVersion(Long.MAX_VALUE)
                    .setConfig(DaemonConfigProtocolMapper.toProtocol(config))
                    .build())
            .build();
    requireFrameSize(foundation, "ENVIRONMENT_CONFIG");

    DaemonConfigProtocolMapper.toCapabilityConfigs(config).entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            entry -> {
              Envelope capability =
                  Envelope.newBuilder()
                      .setMessageType(MessageType.CAPABILITY_CONFIG)
                      .setEnvironmentId(SERIALIZED_ENVIRONMENT_ID)
                      .setCapabilityConfig(
                          CapabilityConfig.newBuilder()
                              .setCapability(entry.getKey())
                              .setVersion(Long.MAX_VALUE)
                              .setPayload(entry.getValue())
                              .build())
                      .build();
              requireFrameSize(capability, "CAPABILITY_CONFIG");
            });
  }

  private static void requireFrameSize(Envelope envelope, String messageType) {
    if (envelope.getSerializedSize() > MAX_DELIVERABLE_MESSAGE_BYTES) {
      throw invalid(
          "daemonConfig",
          "must fit in a " + MAX_DELIVERABLE_MESSAGE_BYTES + " byte " + messageType + " message");
    }
  }

  /**
   * bashExecutable 与控制协议 {@code requireSingleLine} 同口径：非空白、无控制字符、无首尾空白、限长。
   *
   * <p>首尾空白或超长值会让 {@code ENVIRONMENT_CONFIG} 在出站时被拒，导致环境永远无法进入 READY。
   */
  private static String bashExecutable(String value) {
    if (value == null) {
      return null;
    }
    String path = "daemonConfig.bashExecutable";
    nonblank(value, path);
    if (!value.equals(value.strip())) {
      throw invalid(path, "must not have surrounding whitespace");
    }
    bounded(value, path, ControlProtocolValidator.MAX_BASH_EXECUTABLE_CHARS);
    return value;
  }

  private static String proxy(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String path = "daemonConfig.proxyUrl";
    URI uri;
    try {
      uri = new URI(value);
    } catch (URISyntaxException error) {
      throw invalid(path, "must be an unauthenticated HTTP proxy origin");
    }
    String scheme = uri.getScheme();
    if (scheme == null
        || !scheme.equalsIgnoreCase("http")
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || (uri.getRawPath() != null
            && !uri.getRawPath().isEmpty()
            && !uri.getRawPath().equals("/"))
        || uri.getPort() < 1
        || uri.getPort() > 65535) {
      throw invalid(
          path, "must be an unauthenticated http://host:port proxy without path or query");
    }
    String proxy = "http://" + uri.getRawAuthority();
    bounded(proxy, path, ControlProtocolValidator.MAX_CONFIG_URL_CHARS);
    return proxy;
  }

  private static Map<String, DaemonMcpServerConfiguration> validateMcpServers(
      Map<String, DaemonMcpServerConfiguration> servers) {
    if (servers == null) {
      return null;
    }
    if (servers.size() > ControlProtocolValidator.MAX_MCP_SERVERS) {
      throw invalid(
          "daemonConfig.mcpServers",
          "must not exceed " + ControlProtocolValidator.MAX_MCP_SERVERS + " servers");
    }
    Map<String, DaemonMcpServerConfiguration> result = new LinkedHashMap<>();
    servers.forEach(
        (id, server) -> {
          serverId(id);
          String path = "daemonConfig.mcpServers." + id;
          if (server == null) {
            throw invalid(path, "must be an object");
          }
          DaemonMcpServerConfiguration validated = new DaemonMcpServerConfiguration();
          validated.setEnabled(server.isEnabled());
          validated.setDescription(description(server.getDescription(), path + ".description"));
          validated.setTimeoutSeconds(
              timeoutSeconds(server.getTimeoutSeconds(), path + ".timeoutSeconds"));
          String type = server.getType();
          if ("stdio".equals(type)) {
            String command = server.getCommand();
            nonblank(command, path + ".command");
            bounded(command, path + ".command", ControlProtocolValidator.MAX_LSP_ITEM_CHARS);
            if (server.getUrl() != null) {
              throw invalid(path + ".url", "is only valid for http servers");
            }
            if (server.getHeaders() != null) {
              throw invalid(path + ".headers", "is only valid for http servers");
            }
            if (server.getArgs() != null
                && server.getArgs().size() + 1 > ControlProtocolValidator.MAX_MCP_COMMAND_PARTS) {
              throw invalid(
                  path + ".args",
                  "command must not exceed "
                      + ControlProtocolValidator.MAX_MCP_COMMAND_PARTS
                      + " items");
            }
            validated.setType(type);
            validated.setCommand(command);
            validated.setArgs(list(server.getArgs(), path + ".args", false, false, false));
            validated.setCwd(cwd(server.getCwd(), path + ".cwd"));
          } else if ("http".equals(type)) {
            if (server.getCommand() != null || server.getArgs() != null) {
              throw invalid(path, "http servers must not define command or args");
            }
            if (server.getEnv() != null) {
              throw invalid(path + ".env", "is only valid for stdio servers");
            }
            if (server.getCwd() != null) {
              throw invalid(path + ".cwd", "is only valid for stdio servers");
            }
            validated.setType(type);
            validated.setUrl(mcpUrl(server.getUrl(), path + ".url"));
          } else {
            throw invalid(path + ".type", "must be stdio or http");
          }
          validated.setIncludeTools(toolNames(server.getIncludeTools(), path + ".includeTools"));
          validated.setExcludeTools(toolNames(server.getExcludeTools(), path + ".excludeTools"));
          validated.setEnv(secretMap(server.getEnv(), path + ".env"));
          validated.setHeaders(secretMap(server.getHeaders(), path + ".headers"));
          result.put(id, validated);
        });
    return result;
  }

  private static Map<String, String> secretMap(Map<String, String> values, String path) {
    if (values == null) {
      return null;
    }
    if (values.size() > ControlProtocolValidator.MAX_MCP_SECRET_ENTRIES) {
      throw invalid(
          path, "must not exceed " + ControlProtocolValidator.MAX_MCP_SECRET_ENTRIES + " entries");
    }
    Map<String, String> result = new LinkedHashMap<>();
    values.forEach(
        (key, value) -> {
          nonblank(key, path + ".<key>");
          bounded(key, path + ".<key>", ControlProtocolValidator.MAX_MCP_SECRET_KEY_CHARS);
          if (value == null) {
            throw invalid(path, "secret values must not be null");
          }
          requireValidUnicode(value, path);
          noControls(value, path);
          bounded(value, path, ControlProtocolValidator.MAX_LSP_ITEM_CHARS);
          result.put(key, value);
        });
    return result;
  }

  private static String description(String value, String path) {
    if (value == null) {
      return null;
    }
    requireValidUnicode(value, path);
    noControls(value, path);
    value = value.trim();
    if (value.isEmpty()) {
      return null;
    }
    bounded(value, path, 200);
    return value;
  }

  private static Integer timeoutSeconds(Integer value, String path) {
    if (value != null && (value < 1 || value > ControlProtocolValidator.MAX_MCP_TIMEOUT_SECONDS)) {
      throw invalid(path, "must be in 1.." + ControlProtocolValidator.MAX_MCP_TIMEOUT_SECONDS);
    }
    return value;
  }

  private static String cwd(String value, String path) {
    if (value == null) {
      return null;
    }
    nonblank(value, path);
    boolean absolute =
        value.startsWith("/")
            || WINDOWS_DRIVE_PREFIX.matcher(value).matches()
            || value.startsWith("\\\\")
            || value.equals("~")
            || value.startsWith("~/");
    if (!absolute) {
      throw invalid(path, "must be an absolute or home-relative path");
    }
    bounded(value, path, ControlProtocolValidator.MAX_MCP_CWD_CHARS);
    return value;
  }

  private static List<String> toolNames(List<String> values, String path) {
    if (values == null) {
      return List.of();
    }
    if (values.size() > ControlProtocolValidator.MAX_MCP_TOOL_NAMES) {
      throw invalid(
          path, "must not exceed " + ControlProtocolValidator.MAX_MCP_TOOL_NAMES + " names");
    }
    Set<String> unique = new HashSet<>();
    List<String> result = new ArrayList<>();
    for (int index = 0; index < values.size(); index++) {
      String name = values.get(index);
      String itemPath = path + "[" + index + "]";
      nonblank(name, itemPath);
      bounded(name, itemPath, ControlProtocolValidator.MAX_MCP_TOOL_NAME_CHARS);
      if (!unique.add(name)) {
        throw invalid(itemPath, "names must be unique");
      }
      result.add(name);
    }
    return List.copyOf(result);
  }

  private static Map<String, String> lspEnvironment(Map<String, String> values, String path) {
    if (values == null) {
      return Map.of();
    }
    if (values.size() > ControlProtocolValidator.MAX_LSP_ENV_ENTRIES) {
      throw invalid(
          path, "must not exceed " + ControlProtocolValidator.MAX_LSP_ENV_ENTRIES + " entries");
    }
    Map<String, String> result = new LinkedHashMap<>();
    values.forEach(
        (key, value) -> {
          if (key == null
              || key.length() > ControlProtocolValidator.MAX_LSP_ENV_KEY_CHARS
              || !LSP_ENV_KEY_PATTERN.matcher(key).matches()) {
            throw invalid(
                path + ".<key>",
                "must match [A-Za-z_][A-Za-z0-9_]* and be at most "
                    + ControlProtocolValidator.MAX_LSP_ENV_KEY_CHARS
                    + " characters");
          }
          if (value == null) {
            throw invalid(path, "values must not be null");
          }
          requireValidUnicode(value, path);
          noControls(value, path);
          bounded(value, path, ControlProtocolValidator.MAX_LSP_ENV_VALUE_CHARS);
          result.put(key, value);
        });
    return result;
  }

  private static String mcpUrl(String value, String path) {
    nonblank(value, path);
    URI uri;
    try {
      uri = new URI(value);
    } catch (URISyntaxException error) {
      throw invalid(path, "must be an HTTP(S) URL without credentials or fragment");
    }
    if (uri.getHost() == null
        || uri.getScheme() == null
        || (!uri.getScheme().equalsIgnoreCase("http") && !uri.getScheme().equalsIgnoreCase("https"))
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535))
        || uri.getRawAuthority().endsWith(":")) {
      throw invalid(path, "must be an HTTP(S) URL without credentials, query or fragment");
    }
    bounded(value, path, ControlProtocolValidator.MAX_CONFIG_URL_CHARS);
    return value;
  }

  private static List<String> builtinAgentsMdPaths(List<String> values) {
    String path = "daemonConfig.builtinAgentsMdPaths";
    if (values == null) {
      throw invalid(path, "must be an array");
    }
    if (values.size() > 16) {
      throw invalid(path, "must not exceed 16 paths");
    }
    Set<String> unique = new HashSet<>();
    List<String> result = new ArrayList<>();
    for (int index = 0; index < values.size(); index++) {
      String value = values.get(index);
      String itemPath = path + "[" + index + "]";
      nonblank(value, itemPath);
      bounded(value, itemPath, ControlProtocolValidator.MAX_LSP_ITEM_CHARS);
      boolean homePath =
          value.equals("~")
              || value.startsWith("~/")
              || value.startsWith("~\\")
              || value.equals("$HOME")
              || value.startsWith("$HOME/")
              || value.startsWith("$HOME\\")
              || value.equals("${HOME}")
              || value.startsWith("${HOME}/")
              || value.startsWith("${HOME}\\");
      boolean absolute =
          value.startsWith("/")
              || value.matches("^[A-Za-z]:[\\\\/].*")
              || absoluteUncPath(value)
              || homePath;
      if (!absolute) {
        throw invalid(itemPath, "must be an absolute or home-relative path");
      }
      if (!unique.add(value)) {
        throw invalid(itemPath, "paths must be unique");
      }
      result.add(value);
    }
    return List.copyOf(result);
  }

  private static boolean absoluteUncPath(String value) {
    if (!value.startsWith("\\\\")) {
      return false;
    }
    int shareSeparator = value.indexOf('\\', 2);
    return shareSeparator > 2
        && shareSeparator + 1 < value.length()
        && value.charAt(shareSeparator + 1) != '\\';
  }

  private static DaemonLocalAgentConfiguration validateLocalAgent(
      DaemonLocalAgentConfiguration config) {
    if (config == null) {
      return new DaemonLocalAgentConfiguration();
    }
    if (config.getMaxConcurrentSessions() == null
        || config.getMaxConcurrentSessions() < 1
        || config.getMaxConcurrentSessions()
            > ControlProtocolValidator.MAX_LOCAL_AGENT_CONCURRENT_SESSIONS) {
      throw invalid(
          "daemonConfig.localAgent.maxConcurrentSessions",
          "must be in 1.." + ControlProtocolValidator.MAX_LOCAL_AGENT_CONCURRENT_SESSIONS);
    }
    DaemonLocalAgentConfiguration result = new DaemonLocalAgentConfiguration();
    result.setMaxConcurrentSessions(config.getMaxConcurrentSessions());
    return result;
  }

  private static DaemonLspConfiguration validateLsp(DaemonLspConfiguration config) {
    Map<String, DaemonLspServerConfiguration> servers = config.getServers();
    if (servers == null || servers.isEmpty()) {
      throw invalid("daemonConfig.lsp.servers", "must declare at least one server");
    }
    Map<String, DaemonLspServerConfiguration> result = new LinkedHashMap<>();
    servers.forEach(
        (id, server) -> {
          serverId(id);
          String path = "daemonConfig.lsp.servers." + id;
          if (server == null) {
            throw invalid(path, "must be an object");
          }
          DaemonLspServerConfiguration value = new DaemonLspServerConfiguration();
          value.setEnabled(server.isEnabled());
          value.setCommand(list(server.getCommand(), path + ".command", true, false, false));
          value.setExtensions(
              list(server.getExtensions(), path + ".extensions", true, true, false));
          value.setRootMarkers(
              list(server.getRootMarkers(), path + ".rootMarkers", false, false, true));
          value.setFirstMatchMarkers(
              list(server.getFirstMatchMarkers(), path + ".firstMatchMarkers", false, false, true));
          value.setEnv(lspEnvironment(server.getEnv(), path + ".env"));
          result.put(id, value);
        });
    DaemonLspConfiguration validated = new DaemonLspConfiguration();
    validated.setServers(result);
    return validated;
  }

  private static List<String> list(
      List<String> values, String path, boolean required, boolean extension, boolean marker) {
    if (values == null || values.isEmpty()) {
      if (required) {
        throw invalid(path, "must be a nonempty array of strings");
      }
      return List.of();
    }
    List<String> result = new ArrayList<>();
    for (int index = 0; index < values.size(); index++) {
      String field = path + "[" + index + "]";
      String value = values.get(index);
      nonblank(value, field);
      if (extension) {
        value = value.trim().toLowerCase(Locale.ROOT);
        if (value.length() < 2
            || !value.startsWith(".")
            || value.contains("/")
            || value.contains("\\")) {
          throw invalid(field, "must be a file extension with a leading dot and no separators");
        }
      }
      if (marker) {
        value = value.trim();
        if (value.startsWith("/")
            || value.startsWith("\\")
            || value.contains(":")
            || List.of(value.replace('\\', '/').split("/", -1)).stream()
                .anyMatch(part -> part.equals("..") || part.equals(".") || part.isEmpty())) {
          throw invalid(field, "must be project-relative without traversal");
        }
      }
      bounded(value, field, ControlProtocolValidator.MAX_LSP_ITEM_CHARS);
      result.add(value);
    }
    return List.copyOf(result);
  }

  private static void serverId(String id) {
    if (id == null || !id.matches("[A-Za-z0-9_.-]+")) {
      throw invalid("daemonConfig.lsp.servers", "server IDs must match [A-Za-z0-9_.-]+");
    }
    if (id.length() > ControlProtocolValidator.MAX_LSP_SERVER_ID_CHARS) {
      throw invalid(
          "daemonConfig.lsp.servers",
          "server IDs must not exceed "
              + ControlProtocolValidator.MAX_LSP_SERVER_ID_CHARS
              + " characters");
    }
  }

  /** 按完整 canonical 结构写入持久化 JSON，显式的 null 表示直连或未配置。 */
  public static String write(DaemonConfigDTO config) {
    try {
      DaemonConfigDTO validated = validate(config);
      ObjectNode tree = CANONICAL.valueToTree(validated);
      if (validated.getMcpServers() != null) {
        JsonNode servers = tree.get("mcpServers");
        validated
            .getMcpServers()
            .forEach(
                (id, configServer) -> {
                  ObjectNode server = (ObjectNode) servers.get(id);
                  if (configServer.getEnv() != null) {
                    server.set("env", CANONICAL.valueToTree(configServer.getEnv()));
                  }
                  if (configServer.getHeaders() != null) {
                    server.set("headers", CANONICAL.valueToTree(configServer.getHeaders()));
                  }
                });
      }
      return CANONICAL.writeValueAsString(tree);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot serialize daemonConfig", error);
    }
  }

  private static void addSecretStatus(
      Map<String, Boolean> status, String kind, Map<String, String> secrets) {
    if (secrets != null) {
      secrets.forEach(
          (name, value) -> status.put(kind + "." + name, value != null && !value.isBlank()));
    }
  }

  /** 移除所有 MCP 秘密，不保留键名或状态。 */
  public static DaemonConfigDTO redact(DaemonConfigDTO config) {
    return redact(config, false);
  }

  /** 本人设置投影保留 MCP 秘密键名与配置状态，不返回值。 */
  public static DaemonConfigDTO redactForOwner(DaemonConfigDTO config) {
    return redact(config, true);
  }

  private static DaemonConfigDTO redact(DaemonConfigDTO config, boolean includeStatus) {
    DaemonConfigDTO result = validate(config);
    if (result.getMcpServers() != null) {
      result
          .getMcpServers()
          .values()
          .forEach(
              server -> {
                if (includeStatus) {
                  Map<String, Boolean> secretConfigured = new LinkedHashMap<>();
                  addSecretStatus(secretConfigured, "env", server.getEnv());
                  addSecretStatus(secretConfigured, "headers", server.getHeaders());
                  server.setSecretConfigured(secretConfigured);
                }
                server.setEnv(null);
                server.setHeaders(null);
              });
    }
    return result;
  }

  /** Apply the separate request-level secret patch to a copy of the config. */
  public static DaemonConfigDTO applySecretUpdates(
      DaemonConfigDTO input, DaemonConfigDTO current, Map<String, McpSecretUpdateDTO> secretPatch) {
    DaemonConfigDTO result = copy(input);
    Map<String, DaemonMcpServerConfiguration> previous =
        current == null ? null : current.getMcpServers();
    Map<String, McpSecretUpdateDTO> patches = secretPatch == null ? Map.of() : secretPatch;
    if (!patches.isEmpty() && result.getMcpServers() == null) {
      throw invalid("mcpSecretPatch", "requires configured MCP servers");
    }
    for (Map.Entry<String, McpSecretUpdateDTO> entry : patches.entrySet()) {
      String id = entry.getKey();
      DaemonMcpServerConfiguration server = result.getMcpServers().get(id);
      McpSecretUpdateDTO patch = entry.getValue();
      if (server == null || patch == null) {
        throw invalid("mcpSecretPatch", "must reference a configured MCP server and patch object");
      }
      DaemonMcpServerConfiguration old = previous == null ? null : previous.get(id);
      server.setEnv(
          applySecretMap(old == null ? null : old.getEnv(), patch.getEnv(), current == null));
      server.setHeaders(
          applySecretMap(
              old == null ? null : old.getHeaders(), patch.getHeaders(), current == null));
    }
    if (result.getMcpServers() != null) {
      result
          .getMcpServers()
          .forEach(
              (id, server) -> {
                if (server != null && !patches.containsKey(id)) {
                  DaemonMcpServerConfiguration old = previous == null ? null : previous.get(id);
                  server.setEnv(old == null ? null : copySecrets(old.getEnv()));
                  server.setHeaders(old == null ? null : copySecrets(old.getHeaders()));
                }
              });
    }
    return result;
  }

  private static Map<String, String> applySecretMap(
      Map<String, String> previous, Map<String, SecretUpdate> updates, boolean creating) {
    Map<String, String> result = previous == null ? new LinkedHashMap<>() : copySecrets(previous);
    if (updates == null) {
      return result.isEmpty() && previous == null ? null : result;
    }
    List<String> keys = new ArrayList<>(updates.keySet());
    if (keys.contains(null)) {
      throw invalid("mcpSecretPatch", "secret update keys must not be null");
    }
    keys.sort(String::compareTo);
    for (String key : keys) {
      SecretUpdate update = updates.get(key);
      if (update == null) {
        throw invalid("mcpSecretPatch", "secret update entries must not be null");
      }
      switch (update.operation()) {
        case KEEP -> {
          if (creating) {
            throw invalid("mcpSecretPatch", "KEEP is not valid when creating an Environment");
          }
        }
        case SET -> result.put(key, update.value());
        case CLEAR -> {
          if (creating) {
            throw invalid("mcpSecretPatch", "CLEAR is not valid when creating an Environment");
          }
          result.remove(key);
        }
      }
    }
    return result.isEmpty() ? null : result;
  }

  private static Map<String, String> copySecrets(Map<String, String> values) {
    return values == null ? null : new LinkedHashMap<>(values);
  }

  private static DaemonConfigDTO copy(DaemonConfigDTO input) {
    if (input == null) {
      throw invalid("daemonConfig", "must be an object");
    }
    DaemonConfigDTO result = new DaemonConfigDTO();
    result.setBashExecutable(input.getBashExecutable());
    result.setProxyUrl(input.getProxyUrl());
    result.setBuiltinAgentsMdPaths(copyList(input.getBuiltinAgentsMdPaths()));
    result.setLsp(copyLsp(input.getLsp()));
    if (input.getLocalAgent() != null) {
      DaemonLocalAgentConfiguration localAgent = new DaemonLocalAgentConfiguration();
      localAgent.setMaxConcurrentSessions(input.getLocalAgent().getMaxConcurrentSessions());
      result.setLocalAgent(localAgent);
    } else {
      result.setLocalAgent(null);
    }
    if (input.getMcpServers() != null) {
      Map<String, DaemonMcpServerConfiguration> servers = new LinkedHashMap<>();
      input
          .getMcpServers()
          .forEach(
              (id, source) -> {
                if (source == null) {
                  servers.put(id, null);
                  return;
                }
                DaemonMcpServerConfiguration server = new DaemonMcpServerConfiguration();
                server.setEnabled(source.isEnabled());
                server.setDescription(source.getDescription());
                server.setTimeoutSeconds(source.getTimeoutSeconds());
                server.setCwd(source.getCwd());
                server.setIncludeTools(copyList(source.getIncludeTools()));
                server.setExcludeTools(copyList(source.getExcludeTools()));
                server.setType(source.getType());
                server.setCommand(source.getCommand());
                server.setArgs(source.getArgs() == null ? null : new ArrayList<>(source.getArgs()));
                server.setUrl(source.getUrl());
                server.setEnv(
                    source.getEnv() == null ? null : new LinkedHashMap<>(source.getEnv()));
                server.setHeaders(
                    source.getHeaders() == null ? null : new LinkedHashMap<>(source.getHeaders()));
                servers.put(id, server);
              });
      result.setMcpServers(servers);
    }
    return result;
  }

  private static DaemonLspConfiguration copyLsp(DaemonLspConfiguration source) {
    if (source == null) {
      return null;
    }
    DaemonLspConfiguration result = new DaemonLspConfiguration();
    if (source.getServers() != null) {
      Map<String, DaemonLspServerConfiguration> servers = new LinkedHashMap<>();
      source
          .getServers()
          .forEach(
              (id, server) -> {
                if (server == null) {
                  servers.put(id, null);
                  return;
                }
                DaemonLspServerConfiguration value = new DaemonLspServerConfiguration();
                value.setEnabled(server.isEnabled());
                value.setCommand(copyList(server.getCommand()));
                value.setExtensions(copyList(server.getExtensions()));
                value.setRootMarkers(copyList(server.getRootMarkers()));
                value.setFirstMatchMarkers(copyList(server.getFirstMatchMarkers()));
                value.setEnv(server.getEnv() == null ? null : new LinkedHashMap<>(server.getEnv()));
                servers.put(id, value);
              });
      result.setServers(servers);
    }
    return result;
  }

  private static <T> List<T> copyList(List<T> source) {
    return source == null ? null : new ArrayList<>(source);
  }

  /** Generate an export JSON tree without MCP secrets or their configuration status. */
  public static JsonNode tree(DaemonConfigDTO config) {
    return CANONICAL.valueToTree(redact(config));
  }

  private static void object(JsonNode node, String path, Set<String> fields) {
    if (node == null || !node.isObject()) {
      throw invalid(path, "must be an object");
    }
    node.propertyNames()
        .forEach(
            field -> {
              if (!fields.contains(field)) {
                String suffix = field.matches("[A-Za-z0-9_.-]+") ? "." + field : "";
                throw invalid(path + suffix, "unknown field");
              }
            });
  }

  private static boolean booleanValue(JsonNode node, String path, boolean defaultValue) {
    if (node == null) {
      return defaultValue;
    }
    if (!node.isBoolean()) {
      throw invalid(path, "must be a boolean");
    }
    return node.booleanValue();
  }

  private static Integer integerValue(JsonNode node, String path) {
    if (absent(node)) {
      return null;
    }
    if (!node.isIntegralNumber()) {
      throw invalid(path, "must be an integer");
    }
    try {
      return Integer.valueOf(node.toString());
    } catch (NumberFormatException error) {
      throw invalid(path, "must be an integer");
    }
  }

  private static String text(JsonNode node, String path) {
    if (absent(node)) {
      return null;
    }
    if (!node.isString()) {
      throw invalid(path, "must be a string");
    }
    return node.stringValue();
  }

  private static List<String> textList(JsonNode node, String path) {
    if (absent(node)) {
      return null;
    }
    if (!node.isArray()) {
      throw invalid(path, "must be an array of strings");
    }
    List<String> values = new ArrayList<>();
    for (int index = 0; index < node.size(); index++) {
      values.add(text(node.get(index), path + "[" + index + "]"));
    }
    return values;
  }

  private static boolean absent(JsonNode node) {
    return node == null || node.isNull();
  }

  private static void nonblank(String value, String path) {
    if (value == null || value.isBlank()) {
      throw invalid(path, "must be a nonblank string");
    }
    noControls(value, path);
    requireValidUnicode(value, path);
  }

  /** 与控制协议一致：不成对的代理项无法进入 UTF-8 wire，必须在保存阶段就拒绝。 */
  private static void requireValidUnicode(String value, String path) {
    try {
      ResourceRef.utf8Length(value, path);
    } catch (IllegalArgumentException error) {
      throw invalid(path, "must be valid Unicode");
    }
  }

  private static void bounded(String value, String path, int maxChars) {
    if (value.length() > maxChars) {
      throw invalid(path, "must not exceed " + maxChars + " characters");
    }
  }

  private static void noControls(String value, String path) {
    if (value.codePoints().anyMatch(Character::isISOControl)
        || value.indexOf('\u2028') >= 0
        || value.indexOf('\u2029') >= 0) {
      throw invalid(path, "must not contain control characters");
    }
  }

  private static IllegalArgumentException invalid(String path, String rule) {
    return new IllegalArgumentException(path + ": " + rule);
  }
}
