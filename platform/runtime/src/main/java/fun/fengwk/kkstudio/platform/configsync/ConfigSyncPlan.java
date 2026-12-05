package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;

import java.util.List;

/** 导入计划中的配置事实，依赖判定与解析均已在写事务外完成。 */
public record ConfigSyncPlan(
    List<ConfigSyncParser.ProviderSpec> providers,
    List<ConfigSyncParser.ModelSpec> models,
    List<ConfigSyncParser.EnvironmentSpec> environments,
    List<ConfigSyncParser.AgentSpec> agents,
    List<PluginImport> plugins,
    SettingsUpdate settings,
    List<ConfigSyncRef> imported,
    List<ConfigSyncSkipped> skipped) {

  public ConfigSyncPlan {
    providers = List.copyOf(providers);
    models = List.copyOf(models);
    environments = List.copyOf(environments);
    agents = List.copyOf(agents);
    plugins = List.copyOf(plugins);
    imported = List.copyOf(imported);
    skipped = List.copyOf(skipped);
  }

  /** 插件配置只含安装身份、计划期 CAS 版本及归一化的普通值。 */
  public record PluginImport(String pluginId, long expectedVersion, String valuesJson) {}

  /** 已按完整配置契约校验的 settings 更新及其计划期 CAS 版本。 */
  public record SettingsUpdate(SystemSettingsSectionsDTO sections, long expectedVersion) {}
}
