package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agent;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agentConfig;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.skillRef;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshot;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.uploadSkillPackage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.mcp.McpServerRepository;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillCatalogService;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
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
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.testing.TestCatalogSources;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 测试意图：锁定应用服务编排——inventory/export 在单一只读快照上构图与展开依赖；import 把解析、计划与事务写入串起来，并保证
 * 下游校验失败只暴露安全错误文本（不透传可能含真实值的下游消息）。
 */
class ConfigSyncServiceTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncGraph graph =
      new ConfigSyncGraph(
          ConfigSyncFixtures.AGENT_CONFIG_CODEC,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          ConfigSyncFixtures.agentDependencies());
  private final ConfigSyncExporter exporter =
      new ConfigSyncExporter(
          ConfigSyncFixtures.PROVIDER_CONFIG_CODEC,
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          ConfigSyncFixtures.AGENT_CONFIG_CODEC,
          new SystemSettingsCodec(),
          yaml);
  private final ConfigSyncParser parser = ConfigSyncFixtures.parser(yaml);

  private final ConfigSyncSnapshotReader snapshotReader = mock(ConfigSyncSnapshotReader.class);
  private final ConfigSyncApplier applier = mock(ConfigSyncApplier.class);
  private final ConfigSyncMcpDiscovery mcpDiscovery = mock(ConfigSyncMcpDiscovery.class);
  private final McpServerRepository mcpServerRepository = mock(McpServerRepository.class);
  private final RuntimeToolCatalog toolCatalog = mock(RuntimeToolCatalog.class);
  private final SkillCatalogService skillCatalogService = mock(SkillCatalogService.class);
  private final ConfigSyncPlanner planner =
      new ConfigSyncPlanner(
          snapshotReader,
          mcpDiscovery,
          mcpServerRepository,
          TestCatalogSources.singleLease(toolCatalog),
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          ConfigSyncFixtures.agentDependencies());

  private final ConfigSyncService service =
      new ConfigSyncService(
          snapshotReader, graph, exporter, parser, planner, applier, skillCatalogService);

  private ConfigSyncSnapshot richSnapshot() {
    return snapshot(
        List.of(provider("p")),
        List.of(model("p", "m")),
        List.of(
            agent(
                "a", "m", agentConfig(List.of(), List.of(skillRef("upload-pkg", "s")), List.of()))),
        List.of(uploadSkillPackage("upload-pkg", "s")),
        List.of(),
        List.of(),
        List.of());
  }

  private ConfigSyncSnapshot emptySnapshot() {
    return snapshot(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  private static ConfigSyncItem item(
      ConfigSyncInventoryDTO inventory, ConfigSyncKind kind, String name) {
    return inventory.getItems().stream()
        .filter(entry -> entry.getKind() == kind && entry.getName().equals(name))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void inventoryBuildsItemsWithTransitiveDependencies() {
    when(snapshotReader.read()).thenReturn(richSnapshot());

    ConfigSyncInventoryDTO inventory = service.inventory();

    assertEquals(4, inventory.getItems().size());
    // 上传包既不是可选条目，也不进入所引用 Agent 的可选依赖。
    assertFalse(
        inventory.getItems().stream()
            .anyMatch(item -> item.getKind() == ConfigSyncKind.SKILL_PACKAGES));
    ConfigSyncItem agentItem = item(inventory, ConfigSyncKind.AGENTS, "a");
    assertTrue(agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(
        agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertFalse(
        agentItem
            .getDependencies()
            .contains(new ConfigSyncRef(ConfigSyncKind.SKILL_PACKAGES, "upload-pkg")));
    // 闭包不含自身。
    assertFalse(
        agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
    assertTrue(item(inventory, ConfigSyncKind.SETTINGS, "settings").getDependencies().isEmpty());
  }

  @Test
  void exportExpandsClosureIntoYaml() {
    when(snapshotReader.read()).thenReturn(richSnapshot());
    ConfigSyncExportRequestDTO request = new ConfigSyncExportRequestDTO();
    request.setItems(List.of(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));

    String exported = service.export(request).getYaml();
    Map<String, Object> document = yaml.parse(exported);

    // 选择 Model 必须补齐其 Provider 闭包，且不携带无关 Agent。
    assertTrue(document.containsKey("providers"));
    assertTrue(document.containsKey("models"));
    assertFalse(document.containsKey("agents"));
  }

  @Test
  void exportKeepsAgentSkillReferenceAndImportRequiresPublishedUploadPackage() {
    // 备份保留引用而非上传包；目标缺包时预检报告跳过，已发布时可照常覆盖 Agent。
    ConfigSyncSnapshot published = richSnapshot();
    when(snapshotReader.read()).thenReturn(published);
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    ConfigSyncRef agentRef = new ConfigSyncRef(ConfigSyncKind.AGENTS, "a");
    ConfigSyncExportRequestDTO export = new ConfigSyncExportRequestDTO();
    export.setItems(List.of(agentRef));

    String exported = service.export(export).getYaml();
    ConfigSyncParser.ParsedDocument document = parser.parse(exported);
    assertEquals(
        List.of("a"), document.agents().stream().map(ConfigSyncParser.AgentSpec::name).toList());
    assertEquals(
        List.of(skillRef("upload-pkg", "s")),
        document.agents().getFirst().properties().getConfig().getSkills());
    assertTrue(document.skillPackages().isEmpty());

    ConfigSyncImportCheckRequestDTO check = new ConfigSyncImportCheckRequestDTO();
    check.setYaml(exported);
    when(snapshotReader.read()).thenReturn(emptySnapshot());
    ConfigSyncImportCheckDTO missing = service.checkImport(check);
    assertEquals(
        List.of(
            new ConfigSyncSkipped(ConfigSyncKind.AGENTS, "a", "missing skill package: upload-pkg")),
        missing.getSkipped());
    when(snapshotReader.read()).thenReturn(published);
    ConfigSyncImportCheckDTO available = service.checkImport(check);
    assertTrue(available.getUpdated().contains(agentRef));
    assertTrue(available.getSkipped().isEmpty());
  }

  @Test
  void exportWithoutSelectionIsRejected() {
    when(snapshotReader.read()).thenReturn(richSnapshot());

    assertThrows(DomainException.class, () -> service.export(new ConfigSyncExportRequestDTO()));
    assertThrows(DomainException.class, () -> service.export(null));
  }

  @Test
  void importParsesPlansAndApplies() {
    when(snapshotReader.read()).thenReturn(richSnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportResultDTO result = service.importYaml(request);

    verify(applier).apply(any(), any(), eq(Set.of()));
    assertTrue(result.getImported().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(result.getImported().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(result.getSkipped().isEmpty());
  }

  @Test
  void importInvalidYamlIsRejectedBeforePlanning() {
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml("providers: [not-an-object]\n");

    assertThrows(DomainException.class, () -> service.importYaml(request));
    assertThrows(DomainException.class, () -> service.importYaml(null));
  }

  @Test
  void checkImportClassifiesCreatedWithoutWriting() {
    when(snapshotReader.read()).thenReturn(emptySnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    ConfigSyncImportCheckRequestDTO request = new ConfigSyncImportCheckRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportCheckDTO check = service.checkImport(request);

    assertTrue(check.getCreated().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(check.getCreated().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(check.getUpdated().isEmpty());
    assertTrue(check.getSkipped().isEmpty());
    verify(applier, never()).apply(any(), any(), any());
  }

  @Test
  void checkImportClassifiesExistingAsUpdatedWithoutWriting() {
    when(snapshotReader.read()).thenReturn(richSnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    ConfigSyncImportCheckRequestDTO request = new ConfigSyncImportCheckRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportCheckDTO check = service.checkImport(request);

    assertTrue(check.getCreated().isEmpty());
    assertTrue(check.getUpdated().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(check.getUpdated().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    verify(applier, never()).apply(any(), any(), any());
  }

  @Test
  void importWithSkippedEntriesRequiresExplicitPartialConfirmation() {
    when(snapshotReader.read()).thenReturn(richSnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml("unknownThing: []\n");

    assertThrows(DomainException.class, () -> service.importYaml(request));
    verify(applier, never()).apply(any(), any(), any());

    request.setAllowPartial(true);
    ConfigSyncImportResultDTO result = service.importYaml(request);

    assertTrue(result.getImported().isEmpty());
    assertEquals(1, result.getSkipped().size());
    verify(applier, never()).apply(any(), any(), any());
  }

  @Test
  void downstreamValidationErrorIsReplacedWithSafeMessage() {
    when(snapshotReader.read()).thenReturn(richSnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    doThrow(DomainException.validation("config_sync", "leaked-secret-value"))
        .when(applier)
        .apply(any(), any(), eq(Set.of()));
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    DomainException error = assertThrows(DomainException.class, () -> service.importYaml(request));

    assertEquals("config import is invalid", error.getMessage());
    assertFalse(error.getMessage().contains("leaked-secret-value"));
  }

  @Test
  void importPreparesGitSkillPackagesBeforeApplying() {
    // 测试意图：Git 技能包必须在写事务外先准备，准备结果随计划交给 applier，成功时不取消暂存。
    when(snapshotReader.read()).thenReturn(emptySnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    SkillCatalogService.PreparedGitImport prepared = preparedGitImport();
    when(skillCatalogService.prepareGitImport(
            "pkg", null, "https://example.com/pkg.git", "main", null))
        .thenReturn(prepared);
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(skillPackageYaml());

    ConfigSyncImportResultDTO result = service.importYaml(request);

    verify(skillCatalogService)
        .prepareGitImport("pkg", null, "https://example.com/pkg.git", "main", null);
    verify(applier).apply(any(), eq(List.of(prepared)), eq(Set.of()));
    verify(skillCatalogService, never()).cancelPreparedGitImport(any());
    assertTrue(
        result.getImported().contains(new ConfigSyncRef(ConfigSyncKind.SKILL_PACKAGES, "pkg")));
  }

  @Test
  void importCancelsPreparedGitSkillsWhenApplyFails() {
    // 测试意图：已准备的 Git 暂存上传必须在下游非校验失败时取消，并原样抛出该失败。
    when(snapshotReader.read()).thenReturn(emptySnapshot());
    when(mcpServerRepository.selectReferencedToolNames()).thenReturn(List.of());
    SkillCatalogService.PreparedGitImport prepared = preparedGitImport();
    when(skillCatalogService.prepareGitImport(
            "pkg", null, "https://example.com/pkg.git", "main", null))
        .thenReturn(prepared);
    doThrow(DomainException.conflict("PLUGIN_CREDENTIAL_RESET_CONFIRMATION", "write failed"))
        .when(applier)
        .apply(any(), any(), eq(Set.of()));
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(skillPackageYaml());

    DomainException error = assertThrows(DomainException.class, () -> service.importYaml(request));

    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals("PLUGIN_CREDENTIAL_RESET_CONFIRMATION", error.reason());
    verify(skillCatalogService).cancelPreparedGitImport(prepared);
  }

  private static String skillPackageYaml() {
    return "skillPackages:\n"
        + "  - packageName: pkg\n"
        + "    repositoryUrl: https://example.com/pkg.git\n"
        + "    branch: main\n";
  }

  private static SkillCatalogService.PreparedGitImport preparedGitImport() {
    return new SkillCatalogService.PreparedGitImport(
        "pkg",
        null,
        "https://example.com/pkg.git",
        "main",
        null,
        "commit-1",
        List.of(),
        UUID.randomUUID());
  }
}
