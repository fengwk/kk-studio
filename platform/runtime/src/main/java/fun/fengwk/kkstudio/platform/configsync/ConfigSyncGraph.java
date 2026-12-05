package fun.fengwk.kkstudio.platform.configsync;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.harness.builtin.BuiltinConfigSyncAdapter;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 基于一次快照构建配置引用依赖图并计算传递闭包。 */
@Component
public final class ConfigSyncGraph {

  private static final String RESOURCE = "config_sync";

  private final AgentConfigCodec agentConfigCodec;
  private final ModelGroupConfigCodec modelGroupConfigCodec;
  private final PluginAgentDependencies pluginAgentDependencies;

  public ConfigSyncGraph(
      AgentConfigCodec agentConfigCodec,
      ModelGroupConfigCodec modelGroupConfigCodec,
      PluginAgentDependencies pluginAgentDependencies) {
    this.agentConfigCodec = agentConfigCodec;
    this.modelGroupConfigCodec = modelGroupConfigCodec;
    this.pluginAgentDependencies = pluginAgentDependencies;
  }

  public Graph graph(ConfigSyncSnapshot snapshot) {
    Map<ConfigSyncRef, List<ConfigSyncRef>> edges = new LinkedHashMap<>();
    for (Provider provider : snapshot.providers()) {
      edges.put(providerRef(provider), List.of());
    }
    for (Model model : snapshot.models()) {
      edges.put(ConfigSyncRefs.model(model.name()), modelDependencies(model));
    }
    for (Agent agent : snapshot.agents()) {
      edges.put(agentRef(agent), agentDependencies(agent));
    }
    for (Environment env : snapshot.environments()) {
      edges.put(environmentRef(env), List.of());
    }
    edges.put(ConfigSyncRefs.ref(ConfigSyncKind.SETTINGS, "settings"), List.of());
    for (PluginConfigurationRow plugin : snapshot.plugins()) {
      edges.put(pluginRef(plugin), pluginDependencies(plugin));
    }
    return new Graph(edges);
  }

  public List<ConfigSyncRef> existingRefs(ConfigSyncSnapshot snapshot) {
    List<ConfigSyncRef> refs = new ArrayList<>();
    snapshot.providers().forEach(provider -> refs.add(providerRef(provider)));
    snapshot.models().forEach(model -> refs.add(ConfigSyncRefs.model(model.name())));
    snapshot.agents().forEach(agent -> refs.add(agentRef(agent)));
    snapshot.environments().forEach(env -> refs.add(environmentRef(env)));
    refs.add(ConfigSyncRefs.ref(ConfigSyncKind.SETTINGS, "settings"));
    snapshot.plugins().forEach(plugin -> refs.add(pluginRef(plugin)));
    return refs;
  }

  /** 列出可导出条目的依赖闭包，不含自身。 */
  public List<ConfigSyncRef> closure(Graph graph, ConfigSyncRef root) {
    return closure(graph, root, false);
  }

  /** 补齐导出选择的依赖闭包，保持稳定顺序。 */
  public List<ConfigSyncRef> expand(Graph graph, List<ConfigSyncRef> selected) {
    if (selected == null || selected.isEmpty()) {
      throw DomainException.validation(RESOURCE, "export requires at least one config item");
    }
    Set<ConfigSyncRef> ordered = new LinkedHashSet<>();
    for (ConfigSyncRef ref : selected) {
      if (ref == null || !graph.exportableRefs().contains(ref)) {
        throw DomainException.validation(RESOURCE, "export references an unknown config item");
      }
      ordered.add(ref);
      ordered.addAll(closure(graph, ref, true));
    }
    return List.copyOf(ordered);
  }

  private List<ConfigSyncRef> closure(Graph graph, ConfigSyncRef root, boolean strict) {
    Set<ConfigSyncRef> visited = new LinkedHashSet<>();
    visited.add(root);
    List<ConfigSyncRef> result = new ArrayList<>();
    ArrayDeque<ConfigSyncRef> queue = new ArrayDeque<>();
    queue.add(root);
    while (!queue.isEmpty()) {
      ConfigSyncRef current = queue.poll();
      for (ConfigSyncRef dependency : graph.edges().getOrDefault(current, List.of())) {
        if (!graph.exportableRefs().contains(dependency)) {
          if (strict) {
            throw DomainException.validation(
                RESOURCE, "export item has a missing dependency: " + dependency.getName());
          }
          continue;
        }
        if (visited.add(dependency)) {
          result.add(dependency);
          queue.add(dependency);
        }
      }
    }
    return List.copyOf(result);
  }

  private List<ConfigSyncRef> modelDependencies(Model model) {
    if (model.kind() == ModelKind.MODEL) {
      return List.of(ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, model.providerName()));
    }
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    modelGroupConfigCodec
        .decode(model.groupConfigJson(), model.groupMembers())
        .getMembers()
        .forEach(member -> deps.add(ConfigSyncRefs.model(member.getModelName())));
    return List.copyOf(deps);
  }

  private List<ConfigSyncRef> agentDependencies(Agent agent) {
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    var model = BuiltinConfigSyncAdapter.model(agent.execution());
    if (model != null) {
      deps.add(ConfigSyncRefs.model(model.modelName()));
    }
    var config = agentConfigCodec.decode(agent.configJson());
    if (config.getSubagents() != null) {
      for (String subagent : config.getSubagents()) {
        deps.add(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, subagent));
      }
    }
    return List.copyOf(deps);
  }

  private List<ConfigSyncRef> pluginDependencies(PluginConfigurationRow plugin) {
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    for (String agent :
        pluginAgentDependencies.declaredAgentNames(
            plugin.pluginId(), plugin.version(), plugin.valuesJson())) {
      deps.add(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, agent));
    }
    return List.copyOf(deps);
  }

  private static ConfigSyncRef providerRef(Provider provider) {
    return ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, provider.name());
  }

  private static ConfigSyncRef agentRef(Agent agent) {
    return ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, agent.name());
  }

  private static ConfigSyncRef environmentRef(Environment env) {
    return ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, env.getName());
  }

  private static ConfigSyncRef pluginRef(PluginConfigurationRow plugin) {
    return ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, plugin.pluginId());
  }

  public record Graph(Map<ConfigSyncRef, List<ConfigSyncRef>> edges) {

    public Graph {
      edges = Collections.unmodifiableMap(new LinkedHashMap<>(edges));
    }

    public Set<ConfigSyncRef> exportableRefs() {
      return edges.keySet();
    }
  }
}
