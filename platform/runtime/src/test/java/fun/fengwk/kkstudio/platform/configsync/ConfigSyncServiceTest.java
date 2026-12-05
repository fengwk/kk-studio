package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agent;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agentConfig;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshot;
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

import fun.fengwk.kkstudio.common.error.DomainException;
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
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.testing.TestCatalogSources;

import java.util.List;
import java.util.Map;
import java.util.Set;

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
  private final RuntimeToolCatalog toolCatalog = mock(RuntimeToolCatalog.class);
  private final ConfigSyncPlanner planner =
      new ConfigSyncPlanner(
          snapshotReader,
          TestCatalogSources.singleLease(toolCatalog),
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          ConfigSyncFixtures.agentDependencies());

  private final ConfigSyncService service =
      new ConfigSyncService(snapshotReader, graph, exporter, parser, planner, applier);

  private ConfigSyncSnapshot richSnapshot() {
    return snapshot(
        List.of(provider("p")),
        List.of(model("p", "m")),
        List.of(agent("a", "m", agentConfig(List.of(), List.of("not-installed-skill"), List.of()))),
        List.of());
  }

  private ConfigSyncSnapshot emptySnapshot() {
    return snapshot(List.of(), List.of(), List.of(), List.of());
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
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());

    ConfigSyncInventoryDTO inventory = service.inventory(ConfigSyncFixtures.OWNER_USER_ID);

    assertEquals(4, inventory.getItems().size());
    ConfigSyncItem agentItem = item(inventory, ConfigSyncKind.AGENTS, "a");
    assertTrue(agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(
        agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    // 闭包不含自身。
    assertFalse(
        agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
    assertTrue(item(inventory, ConfigSyncKind.SETTINGS, "settings").getDependencies().isEmpty());
  }

  @Test
  void exportExpandsClosureIntoYaml() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncExportRequestDTO request = new ConfigSyncExportRequestDTO();
    request.setItems(List.of(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));

    String exported = service.export(ConfigSyncFixtures.OWNER_USER_ID, request).getYaml();
    Map<String, Object> document = yaml.parse(exported);

    // 选择 Model 必须补齐其 Provider 闭包，且不携带无关 Agent。
    assertTrue(document.containsKey("providers"));
    assertTrue(document.containsKey("models"));
    assertFalse(document.containsKey("agents"));
  }

  @Test
  void exportAndImportKeepsSkillNamesWithoutCatalogEntries() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncRef agentRef = new ConfigSyncRef(ConfigSyncKind.AGENTS, "a");
    ConfigSyncExportRequestDTO export = new ConfigSyncExportRequestDTO();
    export.setItems(List.of(agentRef));

    String exported = service.export(ConfigSyncFixtures.OWNER_USER_ID, export).getYaml();
    ConfigSyncParser.ParsedDocument document = parser.parse(exported);
    assertEquals(
        List.of("not-installed-skill"),
        document.agents().getFirst().properties().getConfig().getSkills());

    ConfigSyncImportCheckRequestDTO check = new ConfigSyncImportCheckRequestDTO();
    check.setYaml(exported);
    ConfigSyncImportCheckDTO result = service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, check);
    assertTrue(result.getUpdated().contains(agentRef));
    assertTrue(result.getSkipped().isEmpty());
  }

  @Test
  void exportWithoutSelectionIsRejected() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());

    assertThrows(
        DomainException.class,
        () -> service.export(ConfigSyncFixtures.OWNER_USER_ID, new ConfigSyncExportRequestDTO()));
    assertThrows(
        DomainException.class, () -> service.export(ConfigSyncFixtures.OWNER_USER_ID, null));
  }

  @Test
  void importParsesPlansAndApplies() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportResultDTO result =
        service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request);

    verify(applier).apply(eq(ConfigSyncFixtures.OWNER_USER_ID), any(), eq(Set.of()));
    assertTrue(result.getImported().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(result.getImported().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(result.getSkipped().isEmpty());
  }

  @Test
  void importInvalidYamlIsRejectedBeforePlanning() {
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml("providers: [not-an-object]\n");

    assertThrows(
        DomainException.class, () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request));
    assertThrows(
        DomainException.class, () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, null));
  }

  @Test
  void checkImportClassifiesCreatedWithoutWriting() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    ConfigSyncImportCheckRequestDTO request = new ConfigSyncImportCheckRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportCheckDTO check = service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, request);

    assertTrue(check.getCreated().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(check.getCreated().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(check.getUpdated().isEmpty());
    assertTrue(check.getSkipped().isEmpty());
    verify(applier, never()).apply(any(), any(), any());
  }

  @Test
  void checkImportClassifiesExistingAsUpdatedWithoutWriting() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncImportCheckRequestDTO request = new ConfigSyncImportCheckRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportCheckDTO check = service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, request);

    assertTrue(check.getCreated().isEmpty());
    assertTrue(check.getUpdated().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(check.getUpdated().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    verify(applier, never()).apply(any(), any(), any());
  }

  @Test
  void importWithSkippedEntriesRequiresExplicitPartialConfirmation() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml("unknownThing: []\n");

    assertThrows(
        DomainException.class, () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request));
    verify(applier, never()).apply(any(), any(), any());

    request.setAllowPartial(true);
    ConfigSyncImportResultDTO result =
        service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request);

    assertTrue(result.getImported().isEmpty());
    assertEquals(1, result.getSkipped().size());
    verify(applier, never()).apply(any(), any(), any());
  }

  @Test
  void downstreamValidationErrorIsReplacedWithSafeMessage() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    doThrow(DomainException.validation("config_sync", "leaked-secret-value"))
        .when(applier)
        .apply(any(), any(), eq(Set.of()));
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request));

    assertEquals("config import is invalid", error.getMessage());
    assertFalse(error.getMessage().contains("leaked-secret-value"));
  }
}
