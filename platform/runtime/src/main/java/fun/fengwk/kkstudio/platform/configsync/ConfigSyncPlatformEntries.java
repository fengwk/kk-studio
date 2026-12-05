package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.RESOURCE;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.requireObject;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.EnvironmentSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Environment 条目的读取与预校验；只承载可移植的普通 Daemon 配置。 */
final class ConfigSyncPlatformEntries {

  private final ConfigSyncYaml yaml;

  ConfigSyncPlatformEntries(ConfigSyncYaml yaml) {
    this.yaml = yaml;
  }

  EnvironmentSpec parseEnvironment(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");
    declared.add(name);
    String note = entry.optString("note");
    Object configNode = requireObject(entry, "daemonConfig");
    if (!entry.unknownKeys().isEmpty()) {
      throw DomainException.validation(RESOURCE, "environment entry contains unsupported fields");
    }
    rejectMcpSecrets(configNode);
    List<String> removed = new ArrayList<>();
    Object cleanedConfig =
        yaml.removeUnknownProperties(
            DaemonConfigDTO.class, configNode, entry.path() + ".daemonConfig", removed);
    if (!removed.isEmpty()) {
      throw DomainException.validation(
          RESOURCE, "environment daemonConfig contains unsupported fields");
    }
    DaemonConfigDTO config =
        yaml.convert(cleanedConfig, DaemonConfigDTO.class, entry.path() + ".daemonConfig");
    EnvironmentService.validateName(name);
    note = EnvironmentService.validateNote(note);
    config = EnvironmentService.validateDaemonConfig(config);
    return new EnvironmentSpec(name, note, config);
  }

  private static void rejectMcpSecrets(Object configNode) {
    if (!(configNode instanceof Map<?, ?> configMap)) {
      return;
    }
    Object mcpServers = configMap.get("mcpServers");
    if (!(mcpServers instanceof Map<?, ?> servers)) {
      return;
    }
    for (Object serverNode : servers.values()) {
      if (serverNode instanceof Map<?, ?> server
          && (server.containsKey("env") || server.containsKey("headers"))) {
        throw DomainException.validation(
            RESOURCE, "environment MCP secret maps cannot be imported");
      }
    }
  }
}
