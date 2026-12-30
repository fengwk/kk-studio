package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agent;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshot;
import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 测试意图：锁定应用服务编排——inventory/export 在单一只读快照上构图与展开依赖；import 把解析、计划与事务写入串起来，并保证
 * 下游校验失败只暴露安全错误文本（不透传可能含真实值的下游消息）。
 */
class ConfigSyncServiceTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncGraph graph = new ConfigSyncGraph(ConfigSyncFixtures.GROUP_CONFIG_CODEC);
  private final ConfigSyncExporter exporter =
      new ConfigSyncExporter(
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          yaml,
          ConfigSyncFixtures.registry());
  private final ConfigSyncParser parser = ConfigSyncFixtures.parser(yaml);

  private final ConfigSyncSnapshotReader snapshotReader = mock(ConfigSyncSnapshotReader.class);
  private final ConfigSyncApplier applier = mock(ConfigSyncApplier.class);
  private final ConfigSyncOutboundValidation outboundValidation =
      mock(ConfigSyncOutboundValidation.class);
  private final HarnessCatalog toolCatalog = mock(HarnessCatalog.class);
  private final ConfigSyncPlanner planner =
      new ConfigSyncPlanner(
          toolCatalog,
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          noPlugins(toolCatalog));

  private final ConfigSyncService service = serviceWithGraph(graph);

  private ConfigSyncService serviceWithGraph(ConfigSyncGraph graph) {
    return new ConfigSyncService(
        snapshotReader,
        graph,
        exporter,
        parser,
        planner,
        applier,
        ConfigSyncFixtures.registry(),
        outboundValidation,
        mock(SkillPackageService.class));
  }

  private ConfigSyncSnapshot richSnapshot() {
    return snapshot(
        List.of(provider("p")),
        List.of(model("p", "m")),
        List.of(
            agent("a", "m", List.of(), List.of()).toBuilder().cliPermissions(List.of()).build()),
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
  void unavailableEnvironmentIsIsolatedFromInventoryExportAndImport() {
    var env = ConfigSyncFixtures.environment("retired");
    env.setDeletedAt(Instant.parse("2026-01-01T00:00:00Z"));
    var orphan =
        Agent.builder()
            .id(TestIds.next())
            .name("a")
            .config(new AgentConfig.Local(env.getId(), "pi", null, null, null, List.of()))
            .build();
    var builtin = agent("a", "m", List.of(), List.of());
    var parent =
        agent("root", "m", List.of(), List.of()).toBuilder()
            .subagentIds(List.of(orphan.id()))
            .build();
    var snapshot =
        snapshot(
            List.of(provider("p")),
            List.of(model("p", "m")),
            List.of(orphan, builtin, parent),
            List.of(env));
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(snapshot);
    var inventory = service.inventory(ConfigSyncFixtures.OWNER_USER_ID);
    var refs =
        inventory.getItems().stream()
            .map(item -> new ConfigSyncRef(item.getKind(), item.getName()))
            .toList();
    assertEquals(
        List.of(
            new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p"),
            new ConfigSyncRef(ConfigSyncKind.MODELS, "m"),
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")),
        refs);
    for (var selection : List.of(refs, List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")))) {
      var request = new ConfigSyncExportRequestDTO();
      request.setItems(selection);
      assertTrue(
          service.export(ConfigSyncFixtures.OWNER_USER_ID, request).getYaml().contains("builtin"));
    }
    var check = new ConfigSyncImportCheckRequestDTO();
    check.setYaml(
        "format: kk-studio-user-config-v1\nenvironments:\n  - name: fresh\n    daemonConfig: {}\n");
    assertEquals(
        1, service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, check).getCreated().size());
    for (var blocked :
        List.of(
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "retired/a"),
            new ConfigSyncRef(ConfigSyncKind.AGENTS, "root"))) {
      var request = new ConfigSyncExportRequestDTO();
      request.setItems(List.of(blocked));
      var error =
          assertThrows(
              DomainException.class,
              () -> service.export(ConfigSyncFixtures.OWNER_USER_ID, request));
      assertEquals("AGENT_ENVIRONMENT_UNAVAILABLE", error.reason());
      assertTrue(error.getMessage().contains("rebound"));
    }
  }

  @Test
  void recreatedEnvironmentDoesNotRetargetReferencesToTheOldBinding() {
    var oldEnv = ConfigSyncFixtures.environment("retired");
    oldEnv.setDeletedAt(Instant.parse("2026-01-01T00:00:00Z"));
    var newEnv = ConfigSyncFixtures.environment("retired");
    newEnv.setId(TestIds.next());
    var oldAgent =
        Agent.builder()
            .id(TestIds.next())
            .name("a")
            .config(new AgentConfig.Local(oldEnv.getId(), "pi", null, null, null, List.of()))
            .build();
    var newAgent =
        oldAgent.toBuilder()
            .id(TestIds.next())
            .config(new AgentConfig.Local(newEnv.getId(), "claude", null, null, null, List.of()))
            .build();
    var parent =
        agent("root", "m", List.of(), List.of()).toBuilder()
            .subagentIds(List.of(oldAgent.id()))
            .build();
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(oldAgent, newAgent, parent),
                List.of(oldEnv, newEnv)));
    var inventory = service.inventory(ConfigSyncFixtures.OWNER_USER_ID);
    assertEquals("retired/a", item(inventory, ConfigSyncKind.AGENTS, "retired/a").getName());
    assertFalse(inventory.getItems().stream().anyMatch(i -> i.getName().equals("root")));
    var request = new ConfigSyncExportRequestDTO();
    request.setItems(List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "retired/a")));
    assertTrue(
        service.export(ConfigSyncFixtures.OWNER_USER_ID, request).getYaml().contains("claude"));
    request.setItems(List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "root")));
    assertEquals(
        "AGENT_ENVIRONMENT_UNAVAILABLE",
        assertThrows(
                DomainException.class,
                () -> service.export(ConfigSyncFixtures.OWNER_USER_ID, request))
            .reason());
  }

  @Test
  void inventoryEnumeratesExportableRefsOnceForIndependentProviders() {
    var snapshot =
        snapshot(
            List.of(provider("p3"), provider("p1"), provider("p2")),
            List.of(),
            List.of(),
            List.of());
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(snapshot);
    var prepared = spy(graph.graph(snapshot));
    var observed = spy(graph);
    doReturn(prepared).when(observed).graph(snapshot);

    var items = serviceWithGraph(observed).inventory(ConfigSyncFixtures.OWNER_USER_ID).getItems();
    assertEquals(List.of("p3", "p1", "p2"), items.stream().map(ConfigSyncItem::getName).toList());
    for (var item : items) {
      assertEquals(ConfigSyncKind.PROVIDERS, item.getKind());
      assertEquals(List.of(), item.getDependencies());
    }
    verify(observed).graph(snapshot);
    verify(prepared).exportableRefs();
  }

  @Test
  void inventoryBuildsItemsWithTransitiveDependencies() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());

    ConfigSyncInventoryDTO inventory = service.inventory(ConfigSyncFixtures.OWNER_USER_ID);

    assertEquals(3, inventory.getItems().size());
    ConfigSyncItem agentItem = item(inventory, ConfigSyncKind.AGENTS, "a");
    assertTrue(agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(
        agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    // 闭包不含自身。
    assertFalse(
        agentItem.getDependencies().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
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
  void exportPreservesEmptyPermissionsAndCheckReportsTheExistingAgentConflict() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncRef agentRef = new ConfigSyncRef(ConfigSyncKind.AGENTS, "a");
    ConfigSyncExportRequestDTO export = new ConfigSyncExportRequestDTO();
    export.setItems(List.of(agentRef));

    String exported = service.export(ConfigSyncFixtures.OWNER_USER_ID, export).getYaml();
    ConfigSyncParser.ParsedDocument document = parser.parse(exported);
    assertEquals(List.of(), document.agents().getFirst().properties().getCliPermissions());

    ConfigSyncImportCheckRequestDTO check = new ConfigSyncImportCheckRequestDTO();
    check.setYaml(exported);
    ConfigSyncImportCheckDTO result = service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, check);
    assertTrue(result.getConflicts().contains(agentRef));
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
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportResultDTO result =
        service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request);

    verify(applier).apply(eq(ConfigSyncFixtures.OWNER_USER_ID), any());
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
    assertTrue(check.getConflicts().isEmpty());
    assertTrue(check.getSkipped().isEmpty());
    verify(applier, never()).apply(any(), any());
  }

  @Test
  void checkImportClassifiesExistingAsConflictsWithoutWriting() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(richSnapshot());
    ConfigSyncImportCheckRequestDTO request = new ConfigSyncImportCheckRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    ConfigSyncImportCheckDTO check = service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, request);

    assertTrue(check.getCreated().isEmpty());
    assertTrue(check.getConflicts().contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(check.getConflicts().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    verify(applier, never()).apply(any(), any());
  }

  // 同名 Model 保留既有项：variant 预检按库中保留的模型配置判定，不按文件同名配置覆盖。
  @Test
  void sameNameModelKeepsExistingConfigForVariantPrecheck() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(
                List.of(provider("p")),
                List.of(
                    model(
                        "p",
                        "m",
                        ConfigSyncFixtures.modelConfigWithVariants(List.of("old"), "old"))),
                List.of(),
                List.of()));
    Map<String, Object> fileModel =
        ConfigSyncFixtures.mapOf(
            "kind",
            "MODEL",
            "providerName",
            "p",
            "name",
            "Ｍ",
            "modelId",
            "gpt",
            "config",
            ConfigSyncFixtures.modelConfigMap(
                ConfigSyncFixtures.modelConfigWithVariants(List.of("new"), "new")));
    ConfigSyncRef modelRef = new ConfigSyncRef(ConfigSyncKind.MODELS, "Ｍ");
    ConfigSyncImportCheckRequestDTO checkRequest = new ConfigSyncImportCheckRequestDTO();
    checkRequest.setYaml(
        "format: kk-studio-user-config-v1\n"
            + ConfigSyncFixtures.documentYaml(
                Map.of(
                    "models", List.of(fileModel), "agents", List.of(variantAgent("keep", "old")))));

    ConfigSyncImportCheckDTO check =
        service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, checkRequest);
    assertEquals(List.of(modelRef), check.getConflicts());
    assertEquals(List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "keep")), check.getCreated());

    ConfigSyncImportRequestDTO importRequest = new ConfigSyncImportRequestDTO();
    importRequest.setYaml(checkRequest.getYaml());
    importRequest.setKeepExisting(true);
    importRequest.setConfirmedConflicts(check.getConflicts());
    ConfigSyncImportResultDTO imported =
        service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, importRequest);

    assertEquals(
        List.of(new ConfigSyncSkipped(ConfigSyncKind.MODELS, "Ｍ", "existing configuration kept")),
        imported.getSkipped());
    ArgumentCaptor<ConfigSyncPlan> planCaptor = ArgumentCaptor.forClass(ConfigSyncPlan.class);
    verify(applier).apply(eq(ConfigSyncFixtures.OWNER_USER_ID), planCaptor.capture());
    assertTrue(planCaptor.getValue().models().isEmpty());
    assertEquals(
        List.of("keep"),
        planCaptor.getValue().agents().stream().map(ConfigSyncParser.AgentSpec::key).toList());
    assertEquals("m", planCaptor.getValue().agents().getFirst().builtinModel().modelName());

    ConfigSyncImportCheckRequestDTO rejectedRequest = new ConfigSyncImportCheckRequestDTO();
    rejectedRequest.setYaml(
        "format: kk-studio-user-config-v1\n"
            + ConfigSyncFixtures.documentYaml(
                Map.of(
                    "models",
                    List.of(fileModel),
                    "agents",
                    List.of(variantAgent("newer", "new")))));
    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, rejectedRequest));
    assertTrue(error.getMessage().contains("unknown model variant"));
  }

  private static Map<String, Object> variantAgent(String name, String variant) {
    return ConfigSyncFixtures.mapOf(
        "name",
        name,
        "driver",
        "builtin",
        "defaultModelName",
        "Ｍ",
        "variant",
        variant,
        "tools",
        List.of(),
        "subagents",
        List.of());
  }

  @Test
  void oldFormatIsRejectedBeforeSnapshotReadOrWrite() {
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml("providers: []\n");

    assertThrows(
        DomainException.class, () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request));
    verify(snapshotReader, never()).read(any());
    verify(applier, never()).apply(any(), any());
  }

  // Reconfigure credentials on each imported asset, not just the consuming environment.
  @Test
  void checkImportReportsCredentialsOnPortableAssets() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    ConfigSyncImportCheckRequestDTO request = new ConfigSyncImportCheckRequestDTO();
    request.setYaml(ConfigSyncFixtures.resourceYaml("environment-credentials.yaml"));

    var result = service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, request);

    var withMcp = new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "with-mcp");
    assertEquals(
        List.of(
            new ConfigSyncRef(ConfigSyncKind.MCP_SERVERS, "search"),
            new ConfigSyncRef(ConfigSyncKind.SKILL_PACKAGES, "toolkit"),
            withMcp,
            new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "plain")),
        result.getCreated());
    assertEquals(result.getCreated().subList(0, 3), result.getCredentialsRequired());
    verify(applier, never()).apply(any(), any());
  }

  /** 预检与导入共用依赖判定：裸名称指向绑定环境的 Agent 在两条路径都以缺失引用理由拒绝并报告名称。 */
  @Test
  void checkImportAndImportReportMissingBareReferencesByName() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(),
                List.of(ConfigSyncFixtures.environment("archlinux"))));
    Map<String, Object> document =
        ConfigSyncFixtures.mapOf(
            "format",
            "kk-studio-user-config-v1",
            "agents",
            List.of(
                Map.of(
                    "name",
                    "coder",
                    "driver",
                    "local",
                    "environmentName",
                    "archlinux",
                    "runtime",
                    "claude"),
                Map.of(
                    "name",
                    "parent",
                    "driver",
                    "builtin",
                    "defaultModelName",
                    "m",
                    "tools",
                    List.of(),
                    "subagents",
                    List.of("coder"))));
    String yamlText = ConfigSyncFixtures.documentYaml(document);
    ConfigSyncImportCheckRequestDTO checkRequest = new ConfigSyncImportCheckRequestDTO();
    checkRequest.setYaml(yamlText);
    ConfigSyncImportRequestDTO importRequest = new ConfigSyncImportRequestDTO();
    importRequest.setYaml(yamlText);
    importRequest.setAllowPartial(true);

    ConfigSyncImportCheckDTO check =
        service.checkImport(ConfigSyncFixtures.OWNER_USER_ID, checkRequest);
    ConfigSyncImportResultDTO imported =
        service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, importRequest);

    for (List<ConfigSyncSkipped> skipped : List.of(check.getSkipped(), imported.getSkipped())) {
      assertTrue(
          skipped.stream()
              .anyMatch(
                  entry ->
                      entry.getKind() == ConfigSyncKind.AGENTS
                          && "parent".equals(entry.getName())
                          && "missing subagent: coder".equals(entry.getReason())));
    }
    assertTrue(
        imported
            .getImported()
            .contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "archlinux/coder")));
  }

  // An uninstalled plugin requires partial import consent even when there are no name conflicts.
  @Test
  void skippedPluginRequiresPartialImportConsent() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(
        """
        format: kk-studio-user-config-v1
        plugins:
          - pluginId: not-installed
            valuesJson: '{}'
        """);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request));
    assertEquals("partial import requires explicit confirmation", error.getMessage());
    verify(applier, never()).apply(any(), any());
  }

  // Apply-time conflicts must reach the caller rather than being rewritten as validation errors.
  @Test
  void downstreamConflictIsPreserved() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    DomainException conflict = DomainException.conflict("NAME_ALREADY_EXISTS", "name now exists");
    doThrow(conflict).when(applier).apply(any(), any());
    ConfigSyncImportRequestDTO request = new ConfigSyncImportRequestDTO();
    request.setYaml(ConfigSyncFixtures.providerAndModelYaml());

    assertSame(
        conflict,
        assertThrows(
            DomainException.class,
            () -> service.importYaml(ConfigSyncFixtures.OWNER_USER_ID, request)));
  }

  @Test
  void downstreamValidationErrorIsReplacedWithSafeMessage() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    doThrow(DomainException.validation("config_sync", "leaked-secret-value"))
        .when(applier)
        .apply(any(), any());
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
