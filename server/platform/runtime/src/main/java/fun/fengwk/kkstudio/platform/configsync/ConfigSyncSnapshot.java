package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository.Selection;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerDTO;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 单次配置同步读取的一致快照。
 *
 * <p>导出与 inventory 都基于同一个快照构建，避免跨集合的读放大不一致；条目已按各自稳定顺序排列。
 *
 * <p>环境全集包含软删除行，仅用于识别 Agent 原绑定；可用候选与导出使用未删除环境。
 *
 * <p>插件条目是已安装插件的当前配置行，只含 pluginId、修订与普通值；修订只用于导入事务内的 CAS，绝不进入 portable 导出。
 */
public record ConfigSyncSnapshot(
    List<Provider> providers,
    List<Model> models,
    List<Agent> agents,
    List<Environment> environments,
    List<PluginConfigurationRow> plugins,
    List<McpServerDTO> mcpServers,
    List<SkillPackageDTO> skillPackages,
    Map<Long, Selection> selections) {

  Selection selection(Environment env) {
    return Objects.requireNonNull(selections.get(env.getId()), "missing environment selection");
  }

  public List<Environment> availableEnvironments() {
    return environments.stream().filter(e -> e.getDeletedAt() == null).toList();
  }

  public boolean agentAvailable(Agent agent) {
    Long environmentId = environmentId(agent);
    return !agent.deleted()
        && (environmentId == null
            || availableEnvironments().stream().anyMatch(e -> e.getId().equals(environmentId)));
  }

  public void requireAgentAvailable(Agent agent) {
    if (!agentAvailable(agent)) {
      throw environmentUnavailable();
    }
  }

  public static DomainException environmentUnavailable() {
    return DomainException.conflict(
        "AGENT_ENVIRONMENT_UNAVAILABLE",
        "Agent or its dependency must be rebound to an available Environment before export");
  }

  public String agentKey(Agent agent) {
    Long environmentId = environmentId(agent);
    if (environmentId == null) {
      return agent.name();
    }
    String environment =
        environments.stream()
            .filter(e -> e.getId().equals(environmentId))
            .findFirst()
            .orElseThrow(
                () ->
                    DomainException.conflict(
                        "AGENT_ENVIRONMENT_UNAVAILABLE",
                        "Agent must be rebound to an available Environment before export"))
            .getName();
    return environment + "/" + agent.name();
  }

  private static Long environmentId(Agent agent) {
    return agent.config() instanceof AgentConfig.Local local ? local.environmentId() : null;
  }

  public ConfigSyncSnapshot {
    providers = List.copyOf(Objects.requireNonNull(providers, "providers"));
    models = List.copyOf(Objects.requireNonNull(models, "models"));
    agents = List.copyOf(Objects.requireNonNull(agents, "agents"));
    environments = List.copyOf(Objects.requireNonNull(environments, "environments"));
    mcpServers = List.copyOf(mcpServers);
    skillPackages = List.copyOf(skillPackages);
    selections = Map.copyOf(selections);
    plugins = List.copyOf(Objects.requireNonNull(plugins, "plugins"));
  }
}
