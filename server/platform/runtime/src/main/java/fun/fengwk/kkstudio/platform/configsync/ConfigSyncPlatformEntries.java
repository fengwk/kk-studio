package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.RESOURCE;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.requireObject;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.AgentSkillNames;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.EnvironmentSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDefinitionDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO;

import java.util.ArrayList;
import java.util.List;

/** 环境及独立资产只接受可移植字段。 */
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
    boolean variablesRequired = entry.optBoolean("variablesRequired");
    var servers = names(entry, "mcpServerNames");
    var packages = names(entry, "skillPackageNames");
    for (String packageName : packages) {
      if ("builtin".equalsIgnoreCase(packageName)) {
        throw DomainException.validation(RESOURCE, "builtin is reserved");
      }
      try {
        AgentSkillNames.require(packageName);
      } catch (IllegalArgumentException error) {
        throw DomainException.validation(RESOURCE, "invalid skill package name");
      }
    }
    var config = definition(entry, "daemonConfig", EnvironmentDefinitionDTO.class);
    EnvironmentService.validateName(name);
    return new EnvironmentSpec(
        name,
        EnvironmentService.validateNote(note),
        EnvironmentService.validateDefinition(config),
        servers,
        packages,
        variablesRequired);
  }

  McpServerCreateDTO parseServer(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");
    declared.add(name);
    var config = definition(entry, "config", McpServerConfigDTO.class);
    return new McpServerCreateDTO(name, McpServerService.validateDefinition(name, config), null);
  }

  SkillPackageSaveRequestDTO parsePackage(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");
    declared.add(name);
    var request =
        new SkillPackageSaveRequestDTO(
            null,
            entry.reqName("repository"),
            entry.reqName("branch"),
            null,
            ConfigSyncEntrySupport.optStringList(entry, "includePatterns"),
            name,
            entry.optString("description"),
            entry.reqString("commitId"),
            null,
            null);
    requireKnown(entry);
    return SkillPackageService.portableDefinition(request);
  }

  private static List<String> names(ConfigSyncEntry entry, String key) {
    var names = ConfigSyncEntrySupport.optStringList(entry, key);
    if ((entry.contains(key) && entry.node(key) == null)
        || names.stream().anyMatch(n -> n.isBlank() || !n.equals(n.strip()))
        || names.stream().distinct().count() != names.size()) {
      throw DomainException.validation(RESOURCE, "expected distinct asset names");
    }
    return names;
  }

  private static void requireKnown(ConfigSyncEntry entry) {
    if (!entry.unknownKeys().isEmpty()) {
      throw DomainException.validation(RESOURCE, "entry contains unsupported fields");
    }
  }

  private <T> T definition(ConfigSyncEntry entry, String key, Class<T> type) {
    Object node = requireObject(entry, key);
    requireKnown(entry);
    List<String> removed = new ArrayList<>();
    String path = entry.path() + "." + key;
    var cleaned = yaml.removeUnknownProperties(type, node, path, removed);
    if (!removed.isEmpty()) {
      throw DomainException.validation(RESOURCE, "configuration contains unsupported fields");
    }
    return yaml.convert(cleaned, type, path);
  }
}
