package fun.fengwk.kkstudio.platform.configsync;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SkillRefDTO;
import fun.fengwk.kkstudio.platform.catalog.mcp.McpServer;
import fun.fengwk.kkstudio.platform.catalog.mcp.McpTool;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackage;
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

/**
 * 基于一次快照构建配置引用依赖图并计算传递闭包。
 *
 * <p>有向边完全来自现有业务事实：Model → Provider；Agent → Model / Skill Package / Subagent / MCP Service（经 MCP
 * 工具名 归属）；Plugin → 该插件普通配置声明的 Agent。闭包做去重并对互相引用的 Agent 终止。Environment 是独立条目，没有反向扩展。
 */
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

  /** 为一次快照预构建可导出条目的依赖图，并记录已发布但需独立恢复的上传包。 */
  public Graph graph(ConfigSyncSnapshot snapshot) {
    Map<String, String> toolServer = new LinkedHashMap<>();
    for (McpTool tool : snapshot.mcpTools()) {
      toolServer.put(tool.name(), tool.serverName());
    }
    Map<ConfigSyncRef, List<ConfigSyncRef>> edges = new LinkedHashMap<>();
    for (Provider provider : snapshot.providers()) {
      edges.put(providerRef(provider), List.of());
    }
    for (Model model : snapshot.models()) {
      edges.put(ConfigSyncRefs.model(model.name()), modelDependencies(model));
    }
    for (Agent agent : snapshot.agents()) {
      edges.put(agentRef(agent), agentDependencies(agent, toolServer));
    }
    Set<ConfigSyncRef> externalUploadPackages = new LinkedHashSet<>();
    for (SkillPackage pkg : snapshot.skillPackages()) {
      if (pkg.isGit()) {
        edges.put(skillRef(pkg), List.of());
      } else {
        externalUploadPackages.add(skillRef(pkg));
      }
    }
    for (Environment env : snapshot.environments()) {
      edges.put(environmentRef(env), List.of());
    }
    for (McpServer server : snapshot.mcpServers()) {
      edges.put(mcpRef(server), List.of());
    }
    edges.put(ConfigSyncRefs.ref(ConfigSyncKind.SETTINGS, "settings"), List.of());
    for (PluginConfigurationRow plugin : snapshot.plugins()) {
      edges.put(pluginRef(plugin), pluginDependencies(plugin));
    }
    return new Graph(edges, externalUploadPackages);
  }

  /** 导入预检使用全部现存条目（含不可导出的上传包）判断同名覆盖。 */
  public List<ConfigSyncRef> existingRefs(ConfigSyncSnapshot snapshot) {
    List<ConfigSyncRef> refs = new ArrayList<>();
    snapshot.providers().forEach(provider -> refs.add(providerRef(provider)));
    snapshot.models().forEach(model -> refs.add(ConfigSyncRefs.model(model.name())));
    snapshot.agents().forEach(agent -> refs.add(agentRef(agent)));
    snapshot.skillPackages().forEach(pkg -> refs.add(skillRef(pkg)));
    snapshot.environments().forEach(env -> refs.add(environmentRef(env)));
    snapshot.mcpServers().forEach(server -> refs.add(mcpRef(server)));
    refs.add(ConfigSyncRefs.ref(ConfigSyncKind.SETTINGS, "settings"));
    snapshot.plugins().forEach(plugin -> refs.add(pluginRef(plugin)));
    return refs;
  }

  /** 按 BFS 发现顺序列出可导出的依赖（不含自身）。inventory 不列出外部上传包或缺失依赖。 */
  public List<ConfigSyncRef> closure(Graph graph, ConfigSyncRef root) {
    return closure(graph, root, false);
  }

  /**
   * 把导出选择补齐为闭包（含选择本身），保持稳定顺序。
   *
   * <p>拒绝空选择、不可选条目和真正缺失的依赖。已发布的上传包不加入闭包，引用它的配置仍可导出。
   */
  public List<ConfigSyncRef> expand(Graph graph, List<ConfigSyncRef> selected) {
    if (selected == null || selected.isEmpty()) {
      throw DomainException.validation(RESOURCE, "export requires at least one config item");
    }
    Set<ConfigSyncRef> ordered = new LinkedHashSet<>();
    for (ConfigSyncRef ref : selected) {
      if (ref == null || !graph.exportableRefs().contains(ref)) {
        if (ref != null && graph.externalUploadPackages().contains(ref)) {
          throw DomainException.validation(RESOURCE, "uploaded skill packages cannot be exported");
        }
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
          if (strict && !graph.externalUploadPackages().contains(dependency)) {
            throw DomainException.validation(
                RESOURCE, "export item has a missing dependency: " + dependency.getName());
          }
          continue;
        }
        if (!visited.add(dependency)) {
          continue;
        }
        result.add(dependency);
        queue.add(dependency);
      }
    }
    return List.copyOf(result);
  }

  /** MODEL 直接依赖 Provider；GROUP 依赖各成员 Model，组版本与运行态冷却不进依赖图。 */
  private List<ConfigSyncRef> modelDependencies(Model model) {
    if (model.kind() == ModelKind.MODEL) {
      return List.of(ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, model.providerName()));
    }
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    modelGroupConfigCodec
        .decode(model.groupConfigJson())
        .getMembers()
        .forEach(member -> deps.add(ConfigSyncRefs.model(member.getModelName())));
    return List.copyOf(deps);
  }

  /** Agent 引用的 subagent 作为 Agent 依赖参与闭包。 */
  private List<ConfigSyncRef> agentDependencies(Agent agent, Map<String, String> toolServer) {
    Set<ConfigSyncRef> deps = new LinkedHashSet<>();
    var model = BuiltinConfigSyncAdapter.model(agent.execution());
    if (model != null) {
      deps.add(ConfigSyncRefs.model(model.modelName()));
    }
    AgentConfigDTO config = agentConfigCodec.decode(agent.configJson());
    if (config.getSkills() != null) {
      for (SkillRefDTO skill : config.getSkills()) {
        deps.add(ConfigSyncRefs.ref(ConfigSyncKind.SKILL_PACKAGES, skill.getPackageName()));
      }
    }
    if (config.getSubagents() != null) {
      for (String subagent : config.getSubagents()) {
        deps.add(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, subagent));
      }
    }
    if (config.getTools() != null) {
      for (String tool : config.getTools()) {
        String server = toolServer.get(tool);
        if (server != null) {
          deps.add(ConfigSyncRefs.ref(ConfigSyncKind.MCP_SERVERS, server));
        }
      }
    }
    return List.copyOf(deps);
  }

  /** 插件对 Agent 的依赖取自插件自身的 {@code requiredAgentNames} 声明；无依赖插件不制造依赖。 */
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

  private static ConfigSyncRef skillRef(SkillPackage pkg) {
    return ConfigSyncRefs.ref(ConfigSyncKind.SKILL_PACKAGES, pkg.packageName());
  }

  private static ConfigSyncRef environmentRef(Environment env) {
    return ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, env.getName());
  }

  private static ConfigSyncRef mcpRef(McpServer server) {
    return ConfigSyncRefs.ref(ConfigSyncKind.MCP_SERVERS, server.name());
  }

  private static ConfigSyncRef pluginRef(PluginConfigurationRow plugin) {
    return ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, plugin.pluginId());
  }

  /** 依赖图的键是按清单顺序排列的可导出条目；已发布的外部上传包单独记录。 */
  public record Graph(
      Map<ConfigSyncRef, List<ConfigSyncRef>> edges, Set<ConfigSyncRef> externalUploadPackages) {

    public Graph {
      edges = Collections.unmodifiableMap(new LinkedHashMap<>(edges));
      externalUploadPackages = Set.copyOf(externalUploadPackages);
    }

    public Set<ConfigSyncRef> exportableRefs() {
      return edges.keySet();
    }
  }
}
