package fun.fengwk.kkstudio.platform.configsync;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 导入计划：在事务外完成配置依赖判定。
 *
 * <p>文件条目的静态输入校验（缺必填、类型、有效值与未知字段）已在 {@link ConfigSyncParser} 解析期完成；Planner 只负责与快照相关的依赖判定。
 *
 * <p>只做确定性决策，不写数据库；真正写入交给事务内 {@link ConfigSyncApplier}。
 *
 * <p>文件内声明但被跳过（不支持）的同名条目会被从可用依赖池中剔除，避免依赖借此绕过 skip；文件未声明的既有依赖仍可满足。
 *
 * <p>插件安装身份与普通值已在解析期校验，这里记录配置修订用于导入事务内的 CAS。
 *
 * <p>Model 与 Agent 的池判定各自下沉到同包协作者，本类只负责步骤次序与计划装配。
 */
@Component
public final class ConfigSyncPlanner {

  private final HarnessCatalog harnessCatalog;
  private final DirectPluginToolCatalog directTools;
  private final ConfigSyncModelPlanning modelPlanning;
  private final ConfigSyncAgentPlanning agentPlanning = new ConfigSyncAgentPlanning();

  public ConfigSyncPlanner(
      HarnessCatalog harnessCatalog,
      ModelRuntimeConfigParser configParser,
      ModelGroupConfigCodec groupConfigCodec,
      DirectPluginToolCatalog directTools) {
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    this.directTools = Objects.requireNonNull(directTools, "directTools");
    this.modelPlanning = new ConfigSyncModelPlanning(configParser, groupConfigCodec);
  }

  /** 在给定快照上校验并构建可写入计划；预检查与执行复用同一套规则。 */
  public ConfigSyncPlan plan(
      Long ownerUserId, ConfigSyncParser.ParsedDocument document, ConfigSyncSnapshot snapshot) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");

    List<ConfigSyncSkipped> skipped = new ArrayList<>(document.skipped());
    List<ConfigSyncRef> imported = new ArrayList<>();

    Set<String> availableProviders = planProviders(document, snapshot, skipped, imported);
    ConfigSyncModelPlanning.ModelPlan models =
        modelPlanning.plan(document, snapshot, availableProviders, skipped, imported);
    // 模型池就绪后、外部准备前：Agent 显式 variant 必须由导入后将生效的 Model config 声明，GROUP 不得带 variant。
    ConfigSyncAgentPlanning.rejectUnknownModelVariants(document.agents(), models.available());
    List<ConfigSyncParser.EnvironmentSpec> environments = planEnvironments(document, imported);
    Set<String> availableEnvironmentNames = new LinkedHashSet<>();
    for (Environment environment : snapshot.availableEnvironments()) {
      availableEnvironmentNames.add(environment.getName());
    }
    for (ConfigSyncParser.EnvironmentSpec environment : environments) {
      availableEnvironmentNames.add(environment.name());
    }
    Set<String> requestedTools = new LinkedHashSet<>();
    for (var spec : document.agents()) {
      if (spec.properties().getTools() != null) {
        requestedTools.addAll(spec.properties().getTools());
      }
    }
    var direct = directTools.select(ownerUserId, requestedTools);
    var agents =
        agentPlanning.plan(
            document.agents(),
            snapshot,
            models.available().keySet(),
            availableEnvironmentNames,
            harnessCatalog,
            direct,
            skipped,
            imported);
    List<ConfigSyncPlan.PluginImport> pluginImports = planPlugins(document, snapshot, imported);

    return new ConfigSyncPlan(
        document.providers(),
        models.ordered(),
        environments,
        agents,
        pluginImports,
        imported,
        skipped);
  }

  /** Provider 没有依赖：文件条目全部进入导入池，快照中已被跳过的同名 Provider 不可用。 */
  private static Set<String> planProviders(
      ConfigSyncParser.ParsedDocument document,
      ConfigSyncSnapshot snapshot,
      List<ConfigSyncSkipped> skipped,
      List<ConfigSyncRef> imported) {
    Set<String> skippedProviders = ConfigSyncSkippedNames.of(skipped, ConfigSyncKind.PROVIDERS);
    Set<String> availableProviders = new LinkedHashSet<>();
    for (var provider : snapshot.providers()) {
      if (!skippedProviders.contains(provider.name())) {
        availableProviders.add(provider.name());
      }
    }
    for (ConfigSyncParser.ProviderSpec spec : document.providers()) {
      availableProviders.add(spec.name());
      imported.add(ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, spec.name()));
    }
    return availableProviders;
  }

  /** Environment 无导入期依赖：条目全部进入计划并登记导入引用。 */
  private static List<ConfigSyncParser.EnvironmentSpec> planEnvironments(
      ConfigSyncParser.ParsedDocument document, List<ConfigSyncRef> imported) {
    List<ConfigSyncParser.EnvironmentSpec> environments = new ArrayList<>(document.environments());
    for (ConfigSyncParser.EnvironmentSpec spec : environments) {
      imported.add(ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, spec.name()));
    }
    return environments;
  }

  private List<ConfigSyncPlan.PluginImport> planPlugins(
      ConfigSyncParser.ParsedDocument document,
      ConfigSyncSnapshot snapshot,
      List<ConfigSyncRef> imported) {
    List<ConfigSyncPlan.PluginImport> pluginImports = new ArrayList<>();
    Map<String, Long> pluginVersions = new LinkedHashMap<>();
    for (PluginConfigurationRow row : snapshot.plugins()) {
      pluginVersions.put(row.pluginId(), row.version());
    }
    for (ConfigSyncParser.PluginSpec spec : document.plugins()) {
      long version = pluginVersions.getOrDefault(spec.pluginId(), 1L);
      pluginImports.add(
          new ConfigSyncPlan.PluginImport(spec.pluginId(), version, spec.valuesJson()));
      imported.add(ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, spec.pluginId()));
    }
    return pluginImports;
  }
}
