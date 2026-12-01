package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillCatalogService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillCatalogService.PreparedGitImport;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportResultDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncInventoryDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncItem;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 设置同步编排：inventory 与 export 在单一只读快照上完成，确保跨集合一致；checkImport 与 import 的计划快照同样取自 {@link
 * ConfigSyncSnapshotReader#read()}，MCP 发现与 Git 准备全程在任何事务之外，写事务委托给 {@link ConfigSyncApplier}。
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
  private final SkillCatalogService skillCatalogService;

  /** 返回可导出条目及其可导出依赖闭包；不含配置值与凭据。 */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncInventoryDTO inventory() {
    ConfigSyncSnapshot snapshot = snapshotReader.read();
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncItem> items = new ArrayList<>();
    for (ConfigSyncRef ref : prepared.exportableRefs()) {
      items.add(new ConfigSyncItem(ref.getKind(), ref.getName(), graph.closure(prepared, ref)));
    }
    return new ConfigSyncInventoryDTO(items);
  }

  /** 按选择补齐依赖闭包后导出完整 YAML（含凭据与 MCP headers 原值、Environment 凭证摘要）。 */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncExportDTO export(ConfigSyncExportRequestDTO request) {
    List<ConfigSyncRef> selected = request == null ? null : request.getItems();
    ConfigSyncSnapshot snapshot = snapshotReader.read();
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncRef> expanded = graph.expand(prepared, selected);
    return new ConfigSyncExportDTO(exporter.export(snapshot, expanded));
  }

  /** 不写数据库，预览将新增、覆盖与跳过的条目；非法文件直接拒绝。 */
  public ConfigSyncImportCheckDTO checkImport(ConfigSyncImportCheckRequestDTO request) {
    ConfigSyncParser.ParsedDocument document =
        parser.parse(request == null ? null : request.getYaml());
    ConfigSyncSnapshot snapshot = snapshotReader.read();
    ConfigSyncPlan plan = planner.plan(document, snapshot);
    Set<ConfigSyncRef> existing = new HashSet<>(graph.existingRefs(snapshot));
    List<ConfigSyncRef> created = new ArrayList<>();
    List<ConfigSyncRef> updated = new ArrayList<>();
    for (ConfigSyncRef ref : plan.imported()) {
      if (existing.contains(ref)) {
        updated.add(ref);
      } else {
        created.add(ref);
      }
    }
    return new ConfigSyncImportCheckDTO(
        created, updated, plan.skipped(), applier.pluginCredentialResets(plan, snapshot));
  }

  /** 重新校验并在事务外准备所有 Git 归档后事务导入；跳过项必须获得显式部分导入授权。 */
  @Transactional(propagation = Propagation.NEVER)
  public ConfigSyncImportResultDTO importYaml(ConfigSyncImportRequestDTO request) {
    String yaml = request == null ? null : request.getYaml();
    ConfigSyncParser.ParsedDocument document = parser.parse(yaml);
    ConfigSyncPlan plan = planner.plan(document);
    if (!plan.skipped().isEmpty() && !Boolean.TRUE.equals(request.getAllowPartial())) {
      throw DomainException.validation(RESOURCE, "partial import requires explicit confirmation");
    }
    if (plan.imported().isEmpty()) {
      return new ConfigSyncImportResultDTO(plan.imported(), plan.skipped());
    }
    List<String> confirmed = request.getConfirmedPluginCredentialResets();
    Set<String> confirmedPluginCredentialResets =
        confirmed == null ? Set.of() : new HashSet<>(confirmed);
    List<PreparedGitImport> preparedSkills = new ArrayList<>();
    boolean committed = false;
    try {
      for (ConfigSyncPlan.SkillImport skill : plan.skillPackages()) {
        preparedSkills.add(
            skillCatalogService.prepareGitImport(
                skill.packageName(),
                skill.description(),
                skill.repositoryUrl(),
                skill.branch(),
                skill.token()));
      }
      applier.apply(plan, preparedSkills, confirmedPluginCredentialResets);
      committed = true;
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.VALIDATION) {
        throw error;
      }
      // 已知校验失败：不透传可能包含真实值的下游 DTO/服务错误文本（尤其凭据片段），只给安全导入错误；
      // unexpected 异常与数据库 cause 不回显，也不被吞。
      throw DomainException.validation(RESOURCE, "config import is invalid");
    } finally {
      if (!committed) {
        for (PreparedGitImport prepared : preparedSkills) {
          skillCatalogService.cancelPreparedGitImport(prepared);
        }
      }
    }
    return new ConfigSyncImportResultDTO(plan.imported(), plan.skipped());
  }
}
