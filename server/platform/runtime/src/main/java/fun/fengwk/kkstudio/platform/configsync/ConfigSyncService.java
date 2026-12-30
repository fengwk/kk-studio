package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportResultDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncInventoryDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncItem;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 设置同步编排：inventory 与 export 在单一只读快照上完成，确保跨集合一致；checkImport 与 import 的计划快照同样取自 {@link
 * ConfigSyncSnapshotReader#read(Long)}，写事务委托给 {@link ConfigSyncApplier}。
 */
@AllArgsConstructor
@Service
public class ConfigSyncService {

  private static final String RESOURCE = "config_sync";

  private final ConfigSyncSnapshotReader snapshotReader;
  private final ConfigSyncGraph graph;
  private final ConfigSyncExporter exporter;
  private final ConfigSyncParser parser;
  private final ConfigSyncPlanner planner;
  private final ConfigSyncApplier applier;
  private final PluginRegistry pluginRegistry;
  private final ConfigSyncOutboundValidation outboundValidation;
  private final SkillPackageService packages;

  /** 返回可导出条目及其可导出依赖闭包；不含配置值与凭据。 */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncInventoryDTO inventory(Long ownerUserId) {
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncItem> items = new ArrayList<>();
    for (ConfigSyncRef ref : prepared.exportableRefs()) {
      items.add(new ConfigSyncItem(ref.getKind(), ref.getName(), graph.closure(prepared, ref)));
    }
    return new ConfigSyncInventoryDTO(items);
  }

  /** 导出所选本人配置及依赖，不包含凭据和运行身份。 */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncExportDTO export(Long ownerUserId, ConfigSyncExportRequestDTO request) {
    List<ConfigSyncRef> selected = request == null ? null : request.getItems();
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncRef> expanded = graph.expand(prepared, selected);
    return new ConfigSyncExportDTO(exporter.export(snapshot, expanded));
  }

  /** 预览保留同名项时的导入结果；不写数据库。 */
  public ConfigSyncImportCheckDTO checkImport(
      Long ownerUserId, ConfigSyncImportCheckRequestDTO request) {
    ConfigSyncParser.ParsedDocument document =
        parser.parse(request == null ? null : request.getYaml());
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    List<ConfigSyncRef> conflicts = conflicts(document, snapshot);
    ConfigSyncPlan plan = plan(ownerUserId, document, snapshot, conflicts);
    return new ConfigSyncImportCheckDTO(
        plan.imported(), conflicts, plan.skipped(), credentialsRequired(plan));
  }

  /** 重新校验后事务导入；跳过项必须获得显式部分导入授权。 */
  @Transactional(propagation = Propagation.NEVER)
  public ConfigSyncImportResultDTO importYaml(
      Long ownerUserId, ConfigSyncImportRequestDTO request) {
    String yaml = request == null ? null : request.getYaml();
    ConfigSyncParser.ParsedDocument document = parser.parse(yaml);
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    List<ConfigSyncRef> conflicts = conflicts(document, snapshot);
    Set<ConfigSyncRef> confirmed =
        request.getConfirmedConflicts() == null
            ? Set.of()
            : new HashSet<>(request.getConfirmedConflicts());
    if ((!conflicts.isEmpty() && !Boolean.TRUE.equals(request.getKeepExisting()))
        || !confirmed.equals(new HashSet<>(conflicts))) {
      throw DomainException.conflict(
          "CONFIG_SYNC_CONFLICTS", "review the current conflicts before importing");
    }
    ConfigSyncPlan plan = plan(ownerUserId, document, snapshot, conflicts);
    List<ConfigSyncRef> credentialsRequired = credentialsRequired(plan);
    if (!plan.skipped().isEmpty() && !Boolean.TRUE.equals(request.getAllowPartial())) {
      throw DomainException.validation(RESOURCE, "partial import requires explicit confirmation");
    }
    List<ConfigSyncSkipped> skipped = new ArrayList<>(plan.skipped());
    for (ConfigSyncRef conflict : conflicts) {
      skipped.add(
          new ConfigSyncSkipped(
              conflict.getKind(), conflict.getName(), "existing configuration kept"));
    }
    if (plan.imported().isEmpty()) {
      return new ConfigSyncImportResultDTO(plan.imported(), skipped, credentialsRequired);
    }
    try {
      if (plan.skillPackages().isEmpty()) {
        applier.apply(ownerUserId, plan);
      } else {
        packages.withStagedImports(
            ownerUserId, plan.skillPackages(), create -> applier.apply(ownerUserId, plan, create));
      }
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.VALIDATION) {
        throw error;
      }
      // 下游校验错误可能携带导入的配置原值或凭据片段。
      throw DomainException.validation(RESOURCE, "config import is invalid");
    }
    return new ConfigSyncImportResultDTO(plan.imported(), skipped, credentialsRequired);
  }

  private List<ConfigSyncRef> conflicts(
      ConfigSyncParser.ParsedDocument document, ConfigSyncSnapshot snapshot) {
    Set<ConfigSyncRef> existing = new HashSet<>();
    graph.existingRefs(snapshot).forEach(ref -> existing.add(ConfigSyncRefs.nameKey(ref)));
    Set<ConfigSyncRef> requested = new LinkedHashSet<>();
    document
        .providers()
        .forEach(spec -> requested.add(ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, spec.name())));
    document.models().forEach(spec -> requested.add(ConfigSyncRefs.model(spec.name())));
    document
        .agents()
        .forEach(spec -> requested.add(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, spec.key())));
    document
        .environments()
        .forEach(
            spec -> requested.add(ConfigSyncRefs.ref(ConfigSyncKind.ENVIRONMENTS, spec.name())));
    document
        .plugins()
        .forEach(
            spec -> requested.add(ConfigSyncRefs.ref(ConfigSyncKind.PLUGINS, spec.pluginId())));
    document
        .mcpServers()
        .forEach(s -> requested.add(ConfigSyncRefs.ref(ConfigSyncKind.MCP_SERVERS, s.name())));
    document
        .skillPackages()
        .forEach(s -> requested.add(ConfigSyncRefs.ref(ConfigSyncKind.SKILL_PACKAGES, s.name())));
    return requested.stream()
        .filter(ref -> existing.contains(ConfigSyncRefs.nameKey(ref)))
        .toList();
  }

  private ConfigSyncPlan plan(
      Long ownerUserId,
      ConfigSyncParser.ParsedDocument document,
      ConfigSyncSnapshot snapshot,
      List<ConfigSyncRef> conflicts) {
    Set<ConfigSyncRef> kept = new HashSet<>(conflicts);
    var additions =
        new ConfigSyncParser.ParsedDocument(
            additions(
                document.providers(),
                ConfigSyncKind.PROVIDERS,
                ConfigSyncParser.ProviderSpec::name,
                kept),
            additions(
                document.models(), ConfigSyncKind.MODELS, ConfigSyncParser.ModelSpec::name, kept),
            additions(
                document.agents(), ConfigSyncKind.AGENTS, ConfigSyncParser.AgentSpec::key, kept),
            additions(
                document.environments(),
                ConfigSyncKind.ENVIRONMENTS,
                ConfigSyncParser.EnvironmentSpec::name,
                kept),
            additions(
                document.plugins(),
                ConfigSyncKind.PLUGINS,
                ConfigSyncParser.PluginSpec::pluginId,
                kept),
            additions(
                document.mcpServers(), ConfigSyncKind.MCP_SERVERS, McpServerCreateDTO::name, kept),
            additions(
                document.skillPackages(),
                ConfigSyncKind.SKILL_PACKAGES,
                SkillPackageSaveRequestDTO::name,
                kept),
            document.skipped());
    ConfigSyncPlan plan = planner.plan(ownerUserId, additions, snapshot);
    outboundValidation.validate(plan);
    return plan;
  }

  private static <T> List<T> additions(
      List<T> entries, ConfigSyncKind kind, Function<T, String> name, Set<ConfigSyncRef> kept) {
    return entries.stream()
        .filter(entry -> !kept.contains(ConfigSyncRefs.ref(kind, name.apply(entry))))
        .toList();
  }

  private List<ConfigSyncRef> credentialsRequired(ConfigSyncPlan plan) {
    return plan.imported().stream()
        .filter(
            ref ->
                switch (ref.getKind()) {
                  case PROVIDERS -> true;
                  case PLUGINS -> !(pluginRegistry
                          .find(ref.getName())
                          .orElseThrow()
                          .authenticationSpec()
                      instanceof PluginAuthSpec.None);
                  case MCP_SERVERS, SKILL_PACKAGES -> true;
                  case ENVIRONMENTS -> plan.environments().stream()
                      .anyMatch(
                          spec -> spec.name().equals(ref.getName()) && spec.variablesRequired());
                  default -> false;
                })
        .toList();
  }
}
