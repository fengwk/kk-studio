package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.RESOURCE;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.reportUnknownConfig;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.requireObject;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.skipUnknown;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.validateEntry;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.AgentSpec;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.BuiltinModelSpec;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.ModelSpec;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.ProviderSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provider / Model / Agent 条目的读取与预校验。
 *
 * <p>Model 携带嵌套的强类型配置块（{@code config}/{@code group}）；嵌套未声明字段与条目级未声明字段一样按条目
 * skip，缺必填或非法值必须先被写入路径的校验器拒绝，不能被 skip 掩盖。
 */
final class ConfigSyncCatalogEntries {

  private final ConfigSyncYaml yaml;
  private final ProviderService providerService;
  private final ModelService modelService;
  private final AgentService agentService;

  ConfigSyncCatalogEntries(
      ConfigSyncYaml yaml,
      ProviderService providerService,
      ModelService modelService,
      AgentService agentService) {
    this.yaml = yaml;
    this.providerService = providerService;
    this.modelService = modelService;
    this.agentService = agentService;
  }

  ProviderSpec parseProvider(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");
    declared.add(name);
    if (entry.contains("credential")) {
      throw DomainException.validation(RESOURCE, entry.path() + ".credential is not portable");
    }
    String providerType = entry.reqString("providerType");
    if (providerType.isBlank()) {
      throw DomainException.validation(RESOURCE, entry.path() + ".providerType is required");
    }
    ProviderType type;
    try {
      type = ProviderType.fromWireValue(providerType);
    } catch (IllegalArgumentException error) {
      skipped.add(
          new ConfigSyncSkipped(ConfigSyncKind.PROVIDERS, name, "unsupported provider protocol"));
      return null;
    }
    ProviderCreateDTO properties = new ProviderCreateDTO();
    properties.setName(name);
    properties.setDescription(entry.optString("description"));
    properties.setProviderType(type);
    properties.setBaseUrl(entry.optString("baseUrl"));
    properties.setModelCallTimeoutMillis(entry.optLong("modelCallTimeoutMillis"));
    properties.setModelCallIdleTimeoutMillis(entry.optLong("modelCallIdleTimeoutMillis"));
    properties.setModelHttpRetryStatusCodes(entry.optIntegerList("modelHttpRetryStatusCodes"));
    // 先用写入路径校验已知字段，未知字段不能绕过缺必填与非法值。
    validateEntry(ConfigSyncKind.PROVIDERS, name, () -> providerService.validateImport(properties));
    if (skipUnknown(entry, ConfigSyncKind.PROVIDERS, name, skipped)) {
      return null;
    }
    return new ProviderSpec(name, properties);
  }

  ModelSpec parseModel(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");
    declared.add(name);
    String kindText = entry.reqString("kind");
    ModelKind kind;
    try {
      kind = ModelKind.valueOf(kindText);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, entry.path() + ".kind must be MODEL or GROUP");
    }
    String description = entry.optString("description");
    List<String> removed = new ArrayList<>();
    ModelCreateDTO properties;
    if (kind == ModelKind.MODEL) {
      Object configNode = requireObject(entry, "config");
      Object cleanedConfig =
          yaml.removeUnknownProperties(
              ModelConfigDTO.class, configNode, entry.path() + ".config", removed);
      SingleModelCreateDTO single = new SingleModelCreateDTO();
      single.setName(name);
      single.setDescription(description);
      single.setProviderName(entry.reqName("providerName"));
      single.setModelId(entry.reqString("modelId"));
      single.setConfig(yaml.convert(cleanedConfig, ModelConfigDTO.class, entry.path() + ".config"));
      properties = single;
    } else {
      Object groupNode = requireObject(entry, "group");
      Object cleanedGroup =
          yaml.removeUnknownProperties(
              ModelGroupConfigDTO.class, groupNode, entry.path() + ".group", removed);
      ModelGroupCreateDTO group = new ModelGroupCreateDTO();
      group.setName(name);
      group.setDescription(description);
      group.setGroup(
          yaml.convert(cleanedGroup, ModelGroupConfigDTO.class, entry.path() + ".group"));
      properties = group;
    }
    // 先用写入路径校验 known 字段（含嵌套 config/group 缺必填/非法值），未知字段不能绕过硬错误。
    validateEntry(ConfigSyncKind.MODELS, name, () -> modelService.validateImport(name, properties));
    if (properties instanceof ModelGroupCreateDTO group) {
      requireDistinctGroupMembers(name, group.getGroup());
    }
    if (skipUnknown(entry, ConfigSyncKind.MODELS, name, skipped)) {
      return null;
    }
    if (reportUnknownConfig(removed, ConfigSyncKind.MODELS, name, skipped)) {
      return null;
    }
    return new ModelSpec(name, kind, properties);
  }

  private static void requireDistinctGroupMembers(String name, ModelGroupConfigDTO group) {
    Map<String, Set<String>> variantsByModel = new HashMap<>();
    for (var member : group.getMembers()) {
      if (!variantsByModel
          .computeIfAbsent(ConfigSyncRefs.modelKey(member.getModelName()), key -> new HashSet<>())
          .add(member.getVariant())) {
        throw DomainException.validation(RESOURCE, "models entry is invalid: " + name);
      }
    }
  }

  AgentSpec parseAgent(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");

    String description = entry.optString("description");
    String driver = entry.reqString("driver");
    AgentEditablePropertiesDTO properties = new AgentEditablePropertiesDTO();
    properties.setDescription(description);
    properties.setDriver(driver);
    BuiltinModelSpec modelSelection = null;
    String variant = entry.optString("variant");
    String systemPrompt = entry.optString("systemPrompt");
    List<String> tools = optStringList(entry, "tools");
    List<String> subagents = portableSubagents(entry);
    properties.setSystemPrompt(systemPrompt);
    properties.setVariant(variant);
    properties.setTools(tools);
    if (entry.contains("cliPermissions")) {
      if (entry.node("cliPermissions") == null) {
        throw DomainException.validation(RESOURCE, entry.path() + ".cliPermissions must be a list");
      }
      properties.setCliPermissions(optStringList(entry, "cliPermissions"));
    }
    properties.setRuntime(entry.contains("runtime") ? entry.reqString("runtime") : null);
    properties.setModel(entry.optString("model"));
    properties.setEffort(entry.optString("effort"));
    properties.setNativeAgent(entry.optString("nativeAgent"));
    properties.setLaunchArgs(optStringList(entry, "launchArgs"));
    String environmentName = null;
    if ("builtin".equals(driver)) {
      String modelName = entry.reqName("defaultModelName");
      if (entry.contains("environmentName")) {
        throw DomainException.validation(
            RESOURCE, entry.path() + ".environmentName is only valid for local agents");
      }
      try {
        modelSelection = new BuiltinModelSpec(modelName, variant);
      } catch (IllegalArgumentException error) {
        throw DomainException.validation(
            RESOURCE, entry.path() + ".defaultModelName or variant is invalid");
      }
    } else if ("local".equals(driver)) {
      if (entry.contains("defaultModelName")) {
        throw DomainException.validation(
            RESOURCE, entry.path() + ".defaultModelName is only valid for builtin agents");
      }
      if (entry.contains("subagents")) {
        throw DomainException.validation(
            RESOURCE, entry.path() + ".subagents are not supported for local agents");
      }
      subagents = List.of();
      environmentName = entry.reqName("environmentName");
    } else {
      throw DomainException.validation(RESOURCE, entry.path() + ".driver must be builtin or local");
    }
    declared.add(environmentName == null ? name : environmentName + "/" + name);
    final String resolvedEnvironmentName = environmentName;
    validateEntry(ConfigSyncKind.AGENTS, name, () -> agentService.validateImport(name, properties));
    if (skipUnknown(
        entry,
        ConfigSyncKind.AGENTS,
        environmentName == null ? name : environmentName + "/" + name,
        skipped)) {
      return null;
    }
    return new AgentSpec(name, modelSelection, properties, subagents, resolvedEnvironmentName);
  }

  private List<String> portableSubagents(ConfigSyncEntry entry) {
    Object raw = entry.node("subagents");
    if (raw == null) {
      return List.of();
    }
    if (!(raw instanceof List<?> values)) {
      throw DomainException.validation(RESOURCE, "subagents must be a list");
    }
    try {
      return values.stream()
          .map(
              value ->
                  AgentNameReference.parse(HarnessJson.STRICT_DECIMAL.valueToTree(value)).key())
          .toList();
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, "invalid subagent reference");
    }
  }

  private List<String> optStringList(ConfigSyncEntry entry, String key) {
    Object value = entry.node(key);
    if (value == null) {
      return List.of();
    }
    if (!(value instanceof List<?> list)) {
      throw DomainException.validation(
          RESOURCE, entry.path() + "." + key + " must be a list of strings");
    }
    List<String> result = new ArrayList<>(list.size());
    for (Object item : list) {
      if (!(item instanceof String text)) {
        throw DomainException.validation(
            RESOURCE, entry.path() + "." + key + " must be a list of strings");
      }
      result.add(text);
    }
    return List.copyOf(result);
  }
}
