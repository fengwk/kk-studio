package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 把一次快照按引用选择导出为纯结构 YAML 文档。
 *
 * <p>只导出可移植业务字段，不含身份事实或秘密。插件只导出安装身份与普通值文本。
 */
@AllArgsConstructor
@Component
public final class ConfigSyncExporter {

  private final ModelRuntimeConfigParser modelConfigParser;
  private final ModelGroupConfigCodec modelGroupConfigCodec;
  private final ConfigSyncYaml yaml;
  private final PluginRegistry pluginRegistry;

  /** 按已补齐闭包的引用集合构建 YAML 文本。 */
  public String export(ConfigSyncSnapshot snapshot, List<ConfigSyncRef> refs) {
    Set<ConfigSyncRef> selected = new LinkedHashSet<>(refs);
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("format", ConfigSyncParser.FORMAT);

    List<Object> providers = new ArrayList<>();
    for (Provider provider : snapshot.providers()) {
      if (selected.contains(ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, provider.name()))) {
        providers.add(exportProvider(provider));
      }
    }
    putIfNotEmpty(document, ConfigSyncKind.PROVIDERS, providers);

    List<Object> models = new ArrayList<>();
    for (Model model : snapshot.models()) {
      if (selected.contains(ConfigSyncRefs.model(model.name()))) {
        models.add(exportModel(model));
      }
    }
    putIfNotEmpty(document, ConfigSyncKind.MODELS, models);

    List<Agent> availableAgents =
        snapshot.agents().stream().filter(snapshot::agentAvailable).toList();
    Set<String> availableAgentKeys = new LinkedHashSet<>();
    availableAgents.forEach(agent -> availableAgentKeys.add(snapshot.agentKey(agent)));
    for (Agent agent : snapshot.agents()) {
      if (!snapshot.agentAvailable(agent)
          && !availableAgentKeys.contains(snapshot.agentKey(agent))
          && selected.contains(
              ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, snapshot.agentKey(agent)))) {
        snapshot.requireAgentAvailable(agent);
      }
    }
    Map<UUID, String> environmentNames = new HashMap<>();
    for (Environment env : snapshot.availableEnvironments()) {
      environmentNames.put(env.getId(), env.getName());
    }
    List<Object> agents = new ArrayList<>();
    for (Agent agent :
        availableAgents.stream().sorted(Comparator.comparing(snapshot::agentKey)).toList()) {
      if (selected.contains(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, snapshot.agentKey(agent)))) {
        agents.add(exportAgent(agent, environmentNames, snapshot));
      }
    }
    putIfNotEmpty(document, ConfigSyncKind.AGENTS, agents);

    List<Object> environments = new ArrayList<>();
    for (Environment env : snapshot.availableEnvironments()) {
      if (selected.contains(ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, env.getName()))) {
        environments.add(exportEnvironment(env));
      }
    }
    putIfNotEmpty(document, ConfigSyncKind.ENVIRONMENTS, environments);

    List<Object> plugins = new ArrayList<>();
    for (PluginConfigurationRow plugin : snapshot.plugins()) {
      if (selected.contains(ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, plugin.pluginId()))) {
        plugins.add(exportPlugin(plugin));
      }
    }
    putIfNotEmpty(document, ConfigSyncKind.PLUGINS, plugins);

    return yaml.dump(document);
  }

  /** 插件条目只带安装身份与普通值文本。 */
  private Map<String, Object> exportPlugin(PluginConfigurationRow plugin) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("pluginId", plugin.pluginId());
    Plugin installed = pluginRegistry.find(plugin.pluginId()).orElseThrow();
    String portableValues;
    Set<URI> destinations;
    try {
      portableValues = installed.configurationSchema().resolveValues(plugin.valuesJson());
      destinations =
          installed.outboundDestinations(new PluginConfig(plugin.version(), portableValues));
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(
          "config_sync", "plugins entry is invalid: " + plugin.pluginId());
    }
    for (URI destination : destinations) {
      ConfigSyncOutboundValidation.portableUrl(destination.toString());
    }
    map.put("valuesJson", portableValues);
    return map;
  }

  private Map<String, Object> exportProvider(Provider provider) {
    ModelCallTimeoutPolicy timeout = provider.timeoutPolicy();
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", provider.name());
    putIfNotNull(map, "description", provider.description());
    map.put("providerType", provider.providerType().wireValue());
    putIfNotNull(map, "baseUrl", provider.baseUrl());
    map.put("modelCallTimeoutMillis", timeout.modelCallTimeout().toMillis());
    map.put("modelCallIdleTimeoutMillis", timeout.modelCallIdleTimeout().toMillis());
    putIfNotNull(map, "modelHttpRetryStatusCodes", provider.httpRetryStatusCodes());
    return map;
  }

  private Map<String, Object> exportModel(Model model) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("kind", model.kind().name());
    map.put("name", model.name());
    putIfNotNull(map, "description", model.description());
    if (model.kind() == ModelKind.MODEL) {
      map.put("providerName", model.providerName());
      map.put("modelId", model.modelId());
      map.put("config", yaml.toMap(modelConfigParser.decode(model.configJson()), "model.config"));
    } else {
      map.put(
          "group",
          yaml.toMap(
              modelGroupConfigCodec.decode(
                  model.groupConfigJson(),
                  ModelGroupConfigCodec.toMemberDtos(model.groupMembers())),
              "model.group"));
    }
    return map;
  }

  private Map<String, Object> exportAgent(
      Agent agent, Map<UUID, String> environmentNames, ConfigSyncSnapshot snapshot) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", agent.name());
    putIfNotNull(map, "description", agent.description());
    map.put("driver", agent.driver());
    if (agent.config() instanceof AgentConfig.Builtin builtin) {
      Model model =
          snapshot.models().stream()
              .filter(candidate -> candidate.id().equals(builtin.defaultModelId()))
              .findFirst()
              .orElseThrow(
                  () ->
                      new IllegalStateException("builtin agent model is missing: " + agent.name()));
      map.put("defaultModelName", model.name());
      putIfNotNull(map, "variant", builtin.variant());
      putIfNotNull(map, "systemPrompt", builtin.systemPrompt());
      map.put("tools", builtin.tools());
      map.put("skills", agent.skillNames());
      putSwitches(map, agent);
      map.put(
          "subagents",
          agent.subagentIds().stream()
              .map(
                  id ->
                      snapshot.agents().stream()
                          .filter(a -> a.id().equals(id))
                          .findFirst()
                          .orElseThrow())
              .map(a -> AgentNameReference.fromKey(snapshot.agentKey(a)).portableValue())
              .toList());
    } else {
      AgentConfig.Local local = (AgentConfig.Local) agent.config();
      String environmentName = environmentNames.get(local.environmentId());
      if (environmentName == null) {
        throw DomainException.conflict(
            "AGENT_ENVIRONMENT_UNAVAILABLE",
            "Agent " + agent.name() + " must be rebound to an available Environment before export");
      }
      map.put("environmentName", environmentName);
      putIfNotNull(map, "runtime", local.runtime());
      putIfNotNull(map, "model", local.model());
      putIfNotNull(map, "effort", local.effort());
      putIfNotNull(map, "nativeAgent", local.nativeAgent());
      map.put("launchArgs", local.launchArgs());
      map.put("skills", agent.skillNames());
      putSwitches(map, agent);
    }
    return map;
  }

  /** 开关默认关闭，只在开启时写出。 */
  private static void putSwitches(Map<String, Object> map, Agent agent) {
    if (agent.useProjectSkills()) {
      map.put("useProjectSkills", true);
    }
    if (agent.allowDelegation()) {
      map.put("allowDelegation", true);
    }
  }

  private Map<String, Object> exportEnvironment(Environment env) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", env.getName());
    putIfNotNull(map, "note", env.getNote());
    Map<String, Object> daemonConfig =
        yaml.toMap(DaemonConfigCodec.read(env.getConfigJson()), "daemonConfig");
    Object mcpServersNode = daemonConfig.get("mcpServers");
    if (mcpServersNode instanceof Map<?, ?> mcpServers) {
      for (Object serverNode : mcpServers.values()) {
        if (serverNode instanceof Map<?, ?> server) {
          server.remove("env");
          server.remove("headers");
        }
      }
    }
    map.put("daemonConfig", daemonConfig);
    return map;
  }

  private static void putIfNotEmpty(
      Map<String, Object> document, ConfigSyncKind kind, List<Object> entries) {
    if (!entries.isEmpty()) {
      document.put(kind.wireValue(), entries);
    }
  }

  private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
    if (value != null) {
      map.put(key, value);
    }
  }
}
