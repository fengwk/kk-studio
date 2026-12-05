package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 单次配置同步读取的一致快照。
 *
 * <p>导出与 inventory 都基于同一个快照构建，避免跨集合的读放大不一致；条目已按各自稳定顺序排列。
 *
 * <p>插件条目是已安装插件的当前配置行，只含 pluginId、修订与普通值；修订只用于导入事务内的 CAS，绝不进入 portable 导出。
 */
public record ConfigSyncSnapshot(
    List<Provider> providers,
    List<Model> models,
    List<Agent> agents,
    List<Environment> environments,
    Set<String> archivedEnvironmentNames,
    List<PluginConfigurationRow> plugins) {

  public ConfigSyncSnapshot {
    providers = List.copyOf(Objects.requireNonNull(providers, "providers"));
    models = List.copyOf(Objects.requireNonNull(models, "models"));
    agents = List.copyOf(Objects.requireNonNull(agents, "agents"));
    environments = List.copyOf(Objects.requireNonNull(environments, "environments"));
    archivedEnvironmentNames =
        Set.copyOf(Objects.requireNonNull(archivedEnvironmentNames, "archivedEnvironmentNames"));
    plugins = List.copyOf(Objects.requireNonNull(plugins, "plugins"));
  }

  /** Whether an archived owner Environment already occupies a business name. */
  public boolean hasArchivedEnvironmentNamed(String name) {
    return archivedEnvironmentNames.contains(name);
  }
}
