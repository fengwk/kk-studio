package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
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
import java.util.UUID;

/**
 * 设置同步编排：inventory 与 export 在单一只读快照上完成，确保跨集合一致；checkImport 与 import 的计划快照同样取自 {@link
 * ConfigSyncSnapshotReader#read(UUID)}，写事务委托给 {@link ConfigSyncApplier}。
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

  /** 返回可导出条目及其可导出依赖闭包；不含配置值与凭据。 */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncInventoryDTO inventory(UUID ownerUserId) {
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncItem> items = new ArrayList<>();
    for (ConfigSyncRef ref : prepared.exportableRefs()) {
      items.add(new ConfigSyncItem(ref.getKind(), ref.getName(), graph.closure(prepared, ref)));
    }
    return new ConfigSyncInventoryDTO(items);
  }

  /** 按选择补齐依赖闭包后导出完整 YAML（含凭据原值与 Environment 凭证摘要）。 */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConfigSyncExportDTO export(UUID ownerUserId, ConfigSyncExportRequestDTO request) {
    List<ConfigSyncRef> selected = request == null ? null : request.getItems();
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncRef> expanded = graph.expand(prepared, selected);
    return new ConfigSyncExportDTO(exporter.export(snapshot, expanded));
  }

  /** 不写数据库，预览将新增、覆盖与跳过的条目；非法文件直接拒绝。 */
  public ConfigSyncImportCheckDTO checkImport(
      UUID ownerUserId, ConfigSyncImportCheckRequestDTO request) {
    ConfigSyncParser.ParsedDocument document =
        parser.parse(request == null ? null : request.getYaml());
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    ConfigSyncPlan plan = planner.plan(ownerUserId, document, snapshot);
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
        created,
        updated,
        plan.skipped(),
        applier.pluginCredentialResets(ownerUserId, plan, snapshot));
  }

  /** 重新校验后事务导入；跳过项必须获得显式部分导入授权。 */
  @Transactional(propagation = Propagation.NEVER)
  public ConfigSyncImportResultDTO importYaml(
      UUID ownerUserId, ConfigSyncImportRequestDTO request) {
    String yaml = request == null ? null : request.getYaml();
    ConfigSyncParser.ParsedDocument document = parser.parse(yaml);
    ConfigSyncSnapshot snapshot = snapshotReader.read(ownerUserId);
    ConfigSyncPlan plan = planner.plan(ownerUserId, document, snapshot);
    if (!plan.skipped().isEmpty() && !Boolean.TRUE.equals(request.getAllowPartial())) {
      throw DomainException.validation(RESOURCE, "partial import requires explicit confirmation");
    }
    if (plan.imported().isEmpty()) {
      return new ConfigSyncImportResultDTO(plan.imported(), plan.skipped());
    }
    List<String> confirmed = request.getConfirmedPluginCredentialResets();
    Set<String> confirmedPluginCredentialResets =
        confirmed == null ? Set.of() : new HashSet<>(confirmed);
    try {
      applier.apply(ownerUserId, plan, confirmedPluginCredentialResets);
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.VALIDATION) {
        throw error;
      }
      // 下游校验错误可能携带导入的配置原值或凭据片段。
      throw DomainException.validation(RESOURCE, "config import is invalid");
    }
    return new ConfigSyncImportResultDTO(plan.imported(), plan.skipped());
  }
}
