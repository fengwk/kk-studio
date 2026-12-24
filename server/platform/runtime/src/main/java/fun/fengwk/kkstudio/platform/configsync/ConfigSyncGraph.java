package fun.fengwk.kkstudio.platform.configsync;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.environment.Environment;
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
import java.util.UUID;

/** 基于一次快照构建配置引用依赖图并计算传递闭包。 */
@Component
public final class ConfigSyncGraph {

  private static final String RESOURCE = "config_sync";

  private final ModelGroupConfigCodec modelGroupConfigCodec;
  private final PluginAgentDependencies pluginAgentDependencies;

  public ConfigSyncGraph(
      ModelGroupConfigCodec modelGroupConfigCodec,
      PluginAgentDependencies pluginAgentDependencies) {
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
    Map<UUID, String> environmentNames = new LinkedHashMap<>();
    for (Environment env : snapshot.environments()) {
      environmentNames.put(env.getId(), env.getName());
    }
    Set<UUID> blockedAgents = new LinkedHashSet<>();
    snapshot.agents().stream()
        .filter(a -> !snapshot.agentAvailable(a))
        .forEach(a -> blockedAgents.add(a.id()));
    boolean changed;
    do {
      changed = false;
      for (Agent agent : snapshot.agents()) {
        if (agent.subagentIds().stream().anyMatch(blockedAgents::contains)) {
          changed |= blockedAgents.add(agent.id());
        }
      }
    } while (changed);
    Set<ConfigSyncRef> availableAgentRefs = new LinkedHashSet<>();
    for (Agent agent : snapshot.agents()) {
      if (snapshot.agentAvailable(agent)) {
        availableAgentRefs.add(agentRef(agent, snapshot));
        edges.put(agentRef(agent, snapshot), agentDependencies(agent, environmentNames, snapshot));
      }
    }
    Set<ConfigSyncRef> unavailable = new LinkedHashSet<>();
    for (Agent agent : snapshot.agents()) {
      ConfigSyncRef ref = agentRef(agent, snapshot);
      if (blockedAgents.contains(agent.id())
          && (snapshot.agentAvailable(agent) || !availableAgentRefs.contains(ref))) {
        unavailable.add(ref);
      }
    }
    for (Environment env : snapshot.availableEnvironments()) {
      edges.put(environmentRef(env), List.of());
    }
    for (PluginConfigurationRow plugin : snapshot.plugins()) {
      edges.put(pluginRef(plugin), pluginDependencies(plugin, snapshot));
      if (pluginAgentDependencies
          .declaredAgentIds(plugin.pluginId(), plugin.version(), plugin.valuesJson())
          .stream()
          .anyMatch(blockedAgents::contains)) {
        unavailable.add(pluginRef(plugin));
      }
    }
    return new Graph(edges, unavailable);
  }

  public List<ConfigSyncRef> existingRefs(ConfigSyncSnapshot snapshot) {
    List<ConfigSyncRef> refs = new ArrayList<>();
    snapshot.providers().forEach(provider -> refs.add(providerRef(provider)));
    snapshot.models().forEach(model -> refs.add(ConfigSyncRefs.model(model.name())));
    snapshot.agents().stream()
        .filter(snapshot::agentAvailable)
        .forEach(agent -> refs.add(agentRef(agent, snapshot)));
    snapshot.availableEnvironments().forEach(env -> refs.add(environmentRef(env)));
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
      if (ref != null && graph.requiresRebind(ref)) {
        throw ConfigSyncSnapshot.environmentUnavailable();
      }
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

  private List<ConfigSyncRef> agentDependencies(
      Agent agent, Map<UUID, String> environmentNames, ConfigSyncSnapshot snapshot) {
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    if ("builtin".equals(agent.driver()) && agent.defaultModelId() != null) {
      snapshot.models().stream()
          .filter(candidate -> candidate.id().equals(agent.defaultModelId()))
          .findFirst()
          .ifPresent(model -> deps.add(ConfigSyncRefs.model(model.name())));
    }
    if ("local".equals(agent.driver()) && agent.environmentId() != null) {
      String environmentName = environmentNames.get(agent.environmentId());
      if (environmentName != null) {
        deps.add(ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, environmentName));
      }
    }
    for (UUID subagent : agent.subagentIds()) {
      Agent child =
          snapshot.agents().stream().filter(a -> a.id().equals(subagent)).findFirst().orElse(null);
      deps.add(
          child == null
              ? ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, subagent.toString())
              : agentRef(child, snapshot));
    }
    return List.copyOf(deps);
  }

  private List<ConfigSyncRef> pluginDependencies(
      PluginConfigurationRow plugin, ConfigSyncSnapshot snapshot) {
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    for (UUID agentId :
        pluginAgentDependencies.declaredAgentIds(
            plugin.pluginId(), plugin.version(), plugin.valuesJson())) {
      Agent agent =
          snapshot.agents().stream()
              .filter(candidate -> agentId.equals(candidate.id()))
              .findFirst()
              .orElse(null);
      String name =
          agent == null || agent.deleted() ? agentId.toString() : snapshot.agentKey(agent);
      deps.add(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, name));
    }
    return List.copyOf(deps);
  }

  private static ConfigSyncRef providerRef(Provider provider) {
    return ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, provider.name());
  }

  private static ConfigSyncRef agentRef(Agent agent, ConfigSyncSnapshot snapshot) {
    return ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, snapshot.agentKey(agent));
  }

  private static ConfigSyncRef environmentRef(Environment env) {
    return ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, env.getName());
  }

  private static ConfigSyncRef pluginRef(PluginConfigurationRow plugin) {
    return ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, plugin.pluginId());
  }

  public record Graph(
      Map<ConfigSyncRef, List<ConfigSyncRef>> edges, Set<ConfigSyncRef> unavailableRefs) {

    public Graph {
      edges = Collections.unmodifiableMap(new LinkedHashMap<>(edges));
      unavailableRefs = Set.copyOf(unavailableRefs);
    }

    public boolean requiresRebind(ConfigSyncRef root) {
      return unavailableRefs.contains(root);
    }

    public Set<ConfigSyncRef> exportableRefs() {
      Set<ConfigSyncRef> result = new LinkedHashSet<>(edges.keySet());
      result.removeAll(unavailableRefs);
      return Collections.unmodifiableSet(result);
    }
  }
}
