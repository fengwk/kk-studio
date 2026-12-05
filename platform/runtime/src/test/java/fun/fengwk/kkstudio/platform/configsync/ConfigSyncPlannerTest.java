package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agentConfig;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.providerAndModelYaml;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshot;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshotWithPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;
import fun.fengwk.kkstudio.platform.testing.TestCatalogSources;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 测试意图：锁定 Planner 的模型、Agent、插件与 settings 依赖判定，包括未满足依赖的明确 skip、模型配置校验与插件 Agent 依赖处理。 */
class ConfigSyncPlannerTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncParser parser = ConfigSyncFixtures.parser(yaml);
  private final ConfigSyncSnapshotReader snapshotReader = mock(ConfigSyncSnapshotReader.class);
  private final RuntimeToolCatalog toolCatalog = mock(RuntimeToolCatalog.class);

  private final ConfigSyncPlanner planner =
      new ConfigSyncPlanner(
          snapshotReader,
          TestCatalogSources.singleLease(toolCatalog),
          ConfigSyncFixtures.MODEL_CONFIG_PARSER,
          ConfigSyncFixtures.GROUP_CONFIG_CODEC,
          ConfigSyncFixtures.agentDependencies());

  private ConfigSyncSnapshot emptySnapshot() {
    return snapshot(List.of(), List.of(), List.of(), List.of());
  }

  private static final String PLUGIN_ID = "acme.plugin";

  private static ConfigSyncFixtures.AgentDependencyPlugin syntheticPlugin() {
    return new ConfigSyncFixtures.AgentDependencyPlugin(PLUGIN_ID);
  }

  /** 与 planner 共用同一安装目录的 Parser，保证插件条目与依赖判定看到同一份声明。 */
  private ConfigSyncParser pluginParser() {
    return ConfigSyncFixtures.parser(yaml, ConfigSyncFixtures.registry(syntheticPlugin()));
  }

  private ConfigSyncPlanner pluginPlanner() {
    return new ConfigSyncPlanner(
        snapshotReader,
        TestCatalogSources.singleLease(toolCatalog),
        ConfigSyncFixtures.MODEL_CONFIG_PARSER,
        ConfigSyncFixtures.GROUP_CONFIG_CODEC,
        ConfigSyncFixtures.agentDependencies(syntheticPlugin()));
  }

  private static String pluginEntry(String agentName) {
    return "plugins:\n"
        + "  - pluginId: "
        + PLUGIN_ID
        + "\n    valuesJson: '{\"promptAgentName\":\""
        + agentName
        + "\"}'\n";
  }

  private ConfigSyncPlan plan(String yamlText) {
    return planner.plan(ConfigSyncFixtures.OWNER_USER_ID, parser.parse(yamlText));
  }

  private static final String PROVIDER_AND_MODEL = providerAndModelYaml();

  /** 同一不受支持档位经保存和导入走同一 validation 错误。 */
  @Test
  void saveAndImportRejectUnsupportedRetentionIdentically() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    String unsupported =
        PROVIDER_AND_MODEL
            .replace("providerType: openai", "providerType: google")
            .replace("promptCacheRetention: NONE", "promptCacheRetention: LONG");
    DomainException imported = assertThrows(DomainException.class, () -> plan(unsupported));

    ProviderRepository providers = mock(ProviderRepository.class);
    when(providers.getByNameForUpdate(ConfigSyncFixtures.OWNER_USER_ID, "p"))
        .thenReturn(Provider.builder().name("p").providerType(ProviderType.GOOGLE).build());
    ModelService service =
        new ModelService(
            mock(ModelRepository.class),
            providers,
            new AgentEditableSupport(),
            ConfigSyncFixtures.MODEL_CONFIG_PARSER,
            ConfigSyncFixtures.GROUP_CONFIG_CODEC);
    var config = ConfigSyncFixtures.modelConfig();
    config.getVariants().getFirst().setPromptCacheRetention(PromptCacheRetention.LONG);
    SingleModelCreateDTO create = new SingleModelCreateDTO();
    create.setProviderName("p");
    create.setName("m");
    create.setModelId("gpt");
    create.setConfig(config);
    DomainException saved =
        assertThrows(
            DomainException.class,
            () -> service.createModel(ConfigSyncFixtures.OWNER_USER_ID, create));
    assertEquals(saved.code(), imported.code());
    assertEquals(saved.resource(), imported.resource());
    assertEquals(saved.getMessage(), imported.getMessage());
  }

  @Test
  void validatesImportedRetentionAgainstOptionsAndCanonicalDefault() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());
    String providerAndModel =
        PROVIDER_AND_MODEL
            .replace(
                "providerType: openai\n",
                "providerType: openai\n    baseUrl: https://api.openai.com/v1\n")
            .replace("promptCacheRetention: NONE", "promptCacheRetention: SHORT");
    String unsupportedLong =
        providerAndModel
            .replace("modelId: gpt", "modelId: gpt-5.6")
            .replace("promptCacheRetention: SHORT", "promptCacheRetention: LONG");
    assertThrows(DomainException.class, () -> plan(unsupportedLong));

    assertEquals(1, plan(providerAndModel).models().size());
    // Older official models expose SHORT but not NONE.
    String unsupportedNone =
        providerAndModel.replace("promptCacheRetention: SHORT", "promptCacheRetention: NONE");
    assertThrows(DomainException.class, () -> plan(unsupportedNone));

    String supportedLong =
        providerAndModel
            .replace("modelId: gpt", "modelId: gpt-5.5")
            .replace("promptCacheRetention: SHORT", "promptCacheRetention: LONG");
    assertEquals(1, plan(supportedLong).models().size());

    assertEquals(1, plan(PROVIDER_AND_MODEL).models().size());
    String nonDefaultForCompatibleChat =
        PROVIDER_AND_MODEL.replace("promptCacheRetention: NONE", "promptCacheRetention: SHORT");
    assertThrows(DomainException.class, () -> plan(nonDefaultForCompatibleChat));
  }

  /** 拼接一个 document 内的 Agent 条目；configLines 使用 6 空格缩进。 */
  private static String agent(String name, String model, String configLines) {
    return "  - name: "
        + name
        + "\n    execution:\n      driver: builtin\n      settings:\n        modelName: "
        + model
        + "\n        variant: null\n    config:\n"
        + configLines;
  }

  private static String agentConfigLines() {
    return "      tools: []\n      skills: []\n      subagents: []\n";
  }

  private static boolean skipped(List<ConfigSyncSkipped> skipped, String kind, String name) {
    return skipped.stream()
        .anyMatch(
            entry ->
                entry.getKind() != null
                    && kind.equals(entry.getKind().wireValue())
                    && name.equals(entry.getName()));
  }

  private static String reason(List<ConfigSyncSkipped> skipped, String kind, String name) {
    return skipped.stream()
        .filter(
            entry ->
                entry.getKind() != null
                    && kind.equals(entry.getKind().wireValue())
                    && name.equals(entry.getName()))
        .map(ConfigSyncSkipped::getReason)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void agentUnresolvedDependenciesAreSkippedAndSkillNamesDoNotRequireCatalogEntries() {
    // 缺失模型与 subagent 仍会 skip；skill 名称不参与 Studio 侧依赖判定。
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(
                    ConfigSyncFixtures.agent(
                        "existing",
                        "m",
                        ConfigSyncFixtures.agentConfig(List.of(), List.of(), List.of()))),
                List.of()));

    String yamlText =
        "agents:\n"
            + agent("missing_model", "x", agentConfigLines())
            + agent(
                "skills_without_catalog_entries",
                "m",
                "      tools: []\n      skills: [no-catalog-skill]\n      subagents: []\n")
            + agent(
                "missing_sub", "m", "      tools: []\n      skills: []\n      subagents: [ghost]\n")
            + "environments:\n"
            + "  - name: env\n"
            + "    registrationTokenHash: 1a7674eb4ee78df7e1ac439a93c3fa8e3c945784d4dec9fd8e3011738b2f1d62\n"
            + "    daemonConfig:\n"
            + "      studioUrl: https://studio.example.com\n"
            + "      bashExecutable: null\n"
            + "      lsp: null\n"
            + "      proxyUrl: null\n";
    ConfigSyncPlan plan = plan(yamlText);

    assertEquals("missing model: x", reason(plan.skipped(), "agents", "missing_model"));
    assertTrue(
        plan.imported()
            .contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "skills_without_catalog_entries")));
    assertEquals("missing subagent: ghost", reason(plan.skipped(), "agents", "missing_sub"));
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "env")));
  }

  /**
   * 快照中的组按成员事实被移出模型池，每种成因带自己的原因；能解析到单 MODEL 成员的组留在池中并进入写入计划。
   *
   * <p>组只能引用单 MODEL：内层组即使自身可用也不能当成员。
   */
  @Test
  void snapshotGroupsLeaveThePoolWithTheirUnsatisfiedMemberReason() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(
                List.of(provider("p")),
                List.of(
                    model("p", "m"),
                    ConfigSyncFixtures.groupModel(
                        "missing-member",
                        List.of(ConfigSyncFixtures.groupMember("ghost", "default"))),
                    ConfigSyncFixtures.groupModel(
                        "nested-group",
                        List.of(ConfigSyncFixtures.groupMember("inner", "default"))),
                    ConfigSyncFixtures.groupModel(
                        "unknown-variant", List.of(ConfigSyncFixtures.groupMember("m", "nope"))),
                    ConfigSyncFixtures.groupModel(
                        "inner", List.of(ConfigSyncFixtures.groupMember("m", "default")))),
                List.of(),
                List.of()));

    ConfigSyncPlan plan = plan("providers:\n  - name: p\n    providerType: openai\n");

    assertEquals("missing group member: ghost", reason(plan.skipped(), "models", "missing-member"));
    assertEquals(
        "group member is not a model: inner", reason(plan.skipped(), "models", "nested-group"));
    assertEquals(
        "group member references unknown variant: m",
        reason(plan.skipped(), "models", "unknown-variant"));
    assertFalse(skipped(plan.skipped(), "models", "inner"));
  }

  @Test
  void unsupportedProviderPoisonsModelEvenWhenExistingSameNameProvider() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(List.of(provider("p")), List.of(model("p", "m")), List.of(), List.of()));

    String yamlText =
        "providers:\n"
            + "  - name: p\n"
            + "    providerType: unsupported_protocol\n"
            + ConfigSyncFixtures.resourceYaml("model-entry.yaml")
            + "agents:\n"
            + agent("a", "m", agentConfigLines());
    ConfigSyncPlan plan = plan(yamlText);

    assertFalse(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(plan.models().isEmpty());
    assertTrue(skipped(plan.skipped(), "models", "m"));
    // 被 poison 的 Model 不能被 Agent 借用。
    assertEquals("missing model: m", reason(plan.skipped(), "agents", "a"));
    assertFalse(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
  }

  @Test
  void settingsUpdateCarriesSnapshotVersion() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            new ConfigSyncSnapshot(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                ConfigSyncFixtures.settings(5L),
                List.of()));

    ConfigSyncPlan plan =
        plan(ConfigSyncFixtures.settingsYaml(ConfigSyncFixtures.defaultSettings()));

    assertNotNull(plan.settings());
    assertEquals(5L, plan.settings().expectedVersion());
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.SETTINGS, "settings")));
  }

  @Test
  void settingsInvalidFieldIsRejected() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(emptySnapshot());

    SystemSettingsSectionsDTO sections = ConfigSyncFixtures.defaultSettings();
    String yamlText =
        ConfigSyncFixtures.settingsYaml(sections)
            .replace("retryBackoffStrategy: EXPONENTIAL", "retryBackoffStrategy: BOGUS");
    assertThrows(DomainException.class, () -> plan(yamlText));
  }

  @Test
  void toolCatalogIsUsedForBuiltinTools() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(List.of(provider("p")), List.of(model("p", "m")), List.of(), List.of()));
    when(toolCatalog.findTool("builtin")).thenReturn(Optional.empty());

    String yamlText =
        PROVIDER_AND_MODEL
            + "agents:\n"
            + agent("a", "m", "      tools: [builtin]\n      skills: []\n      subagents: []\n");
    ConfigSyncPlan plan = plan(yamlText);

    assertFalse(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
    assertTrue(skipped(plan.skipped(), "agents", "a"));
  }

  /** 既有 Model 未声明 Agent 显式 variant 时预检查硬拒绝；错误只带安全条目名，不回显 raw variant。缺 Model 仍走依赖 skip，不被此规则遮蔽。 */
  @Test
  void agentVariantMustBeDeclaredByAvailableModel() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(List.of(provider("p")), List.of(model("p", "m")), List.of(), List.of()));

    Map<String, Object> unknown =
        document(
            agent(
                "a",
                "m",
                "raw-variant-xyz",
                ConfigSyncFixtures.agentConfig(List.of(), List.of(), List.of())));
    DomainException error =
        assertThrows(DomainException.class, () -> plan(ConfigSyncFixtures.documentYaml(unknown)));
    assertTrue(error.getMessage().contains("unknown model variant"));
    assertTrue(error.getMessage().contains("a"));
    assertFalse(error.getMessage().contains("raw-variant-xyz"));

    // 缺 Model 的 Agent 不因 variant 被硬拒绝，而是按既有依赖政策 skip。
    Map<String, Object> missingModel =
        document(
            agent(
                "b",
                "x",
                "raw-variant-xyz",
                ConfigSyncFixtures.agentConfig(List.of(), List.of(), List.of())));
    ConfigSyncPlan plan = plan(ConfigSyncFixtures.documentYaml(missingModel));
    assertEquals("missing model: x", reason(plan.skipped(), "agents", "b"));
  }

  /** null variant 不触发声明校验；空白 variant 不符合新执行选择契约，必须硬拒绝。 */
  @Test
  void agentWithoutVariantIsNotDeclaredChecked() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshot(List.of(provider("p")), List.of(model("p", "m")), List.of(), List.of()));

    AgentConfigDTO config = ConfigSyncFixtures.agentConfig(List.of(), List.of(), List.of());
    ConfigSyncPlan plan =
        plan(ConfigSyncFixtures.documentYaml(document(agent("no_variant", "m", null, config))));
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "no_variant")));
    assertThrows(
        DomainException.class,
        () ->
            plan(
                ConfigSyncFixtures.documentYaml(
                    document(agent("blank_variant", "m", "   ", config)))));
  }

  /** 文件顺序 Group 先于 Model：计划仍先写 Model 再写 Group，且组成员按全局 Model 名解析。 */
  @Test
  void modelIsWrittenBeforeGroupEvenWhenGroupAppearsFirstInFile() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(snapshot(List.of(provider("p")), List.of(), List.of(), List.of()));

    Map<String, Object> model =
        ConfigSyncFixtures.mapOf(
            "kind",
            "MODEL",
            "providerName",
            "p",
            "name",
            "m",
            "modelId",
            "gpt",
            "config",
            ConfigSyncFixtures.modelConfigMap(ConfigSyncFixtures.modelConfig()));
    Map<String, Object> group =
        ConfigSyncFixtures.mapOf(
            "kind",
            "GROUP",
            "name",
            "g",
            "group",
            ConfigSyncFixtures.mapOf(
                "members",
                    List.of(ConfigSyncFixtures.mapOf("modelName", "m", "variant", "default")),
                "fallbackStatusCodes", List.of(429),
                "cooldownSeconds", 0));
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("models", List.of(group, model));

    ConfigSyncPlan plan = plan(ConfigSyncFixtures.documentYaml(document));

    assertEquals(
        List.of("m", "g"), plan.models().stream().map(ConfigSyncParser.ModelSpec::name).toList());
    assertEquals(
        "m",
        ((ModelGroupCreateDTO) plan.models().get(1).properties())
            .getGroup()
            .getMembers()
            .get(0)
            .getModelName());
    // 即便组及成员都将被导入，组级 Variant 仍必须在预检中拒绝。
    document.put(
        "agents",
        List.of(
            agent("group-agent", "g", "default", agentConfig(List.of(), List.of(), List.of()))));
    DomainException error =
        assertThrows(DomainException.class, () -> plan(ConfigSyncFixtures.documentYaml(document)));
    assertTrue(error.getMessage().contains("model group with variant"));
  }

  /** 文件内同名 Model config 覆盖快照：文件新增的 variant 通过，快照独有而被移除的 variant 被拒。 */
  @Test
  void fileModelConfigOverridesSnapshotForVariantPrecheck() {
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
            "m",
            "modelId",
            "gpt",
            "config",
            ConfigSyncFixtures.modelConfigMap(
                ConfigSyncFixtures.modelConfigWithVariants(List.of("new"), "new")));

    Map<String, Object> withNew =
        documentWithModel(
            fileModel,
            agent(
                "a", "m", "new", ConfigSyncFixtures.agentConfig(List.of(), List.of(), List.of())));
    ConfigSyncPlan plan = plan(ConfigSyncFixtures.documentYaml(withNew));
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));

    Map<String, Object> withOld =
        documentWithModel(
            fileModel,
            agent(
                "a", "m", "old", ConfigSyncFixtures.agentConfig(List.of(), List.of(), List.of())));
    assertThrows(DomainException.class, () -> plan(ConfigSyncFixtures.documentYaml(withOld)));
  }

  private static Map<String, Object> document(Map<String, Object> agent) {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("agents", List.of(agent));
    return document;
  }

  private static Map<String, Object> documentWithModel(
      Map<String, Object> model, Map<String, Object> agent) {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("models", List.of(model));
    document.put("agents", List.of(agent));
    return document;
  }

  private static Map<String, Object> agent(
      String name, String model, String variant, AgentConfigDTO config) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("name", name);
    entry.put(
        "execution",
        ConfigSyncFixtures.mapOf(
            "driver",
            "builtin",
            "settings",
            ConfigSyncFixtures.mapOf("modelName", model, "variant", variant)));
    entry.put("config", ConfigSyncFixtures.agentConfigMap(config));
    return entry;
  }

  /** 插件条目在快照里有该 Agent 时被导入，并携带计划期的配置修订作为 CAS 坐标。 */
  @Test
  void pluginImportCarriesRevision() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshotWithPlugins(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(
                    ConfigSyncFixtures.agent(
                        "h3", "m", agentConfig(List.of(), List.of(), List.of()))),
                List.of(),
                List.of(
                    ConfigSyncFixtures.pluginRow(PLUGIN_ID, 7L, "{\"promptAgentName\":\"h3\"}"))));

    ConfigSyncPlan plan =
        pluginPlanner()
            .plan(ConfigSyncFixtures.OWNER_USER_ID, pluginParser().parse(pluginEntry("h3")));

    assertEquals(
        List.of(new ConfigSyncPlan.PluginImport(PLUGIN_ID, 7L, "{\"promptAgentName\":\"h3\"}")),
        plan.plugins());
    assertTrue(plan.imported().contains(new ConfigSyncRef(ConfigSyncKind.PLUGINS, PLUGIN_ID)));
    assertTrue(plan.skipped().isEmpty());
  }

  /** 已安装插件缺少所有者配置行时，导入仍以默认 revision 1 为 CAS 坐标。 */
  @Test
  void pluginImportWithoutConfigurationRowUsesDefaultRevision() {
    ConfigSyncParser.ParsedDocument document = pluginParser().parse(pluginEntry("h3"));
    ConfigSyncPlan plan =
        pluginPlanner()
            .plan(
                ConfigSyncFixtures.OWNER_USER_ID,
                document,
                snapshotWithPlugins(
                    List.of(provider("p")),
                    List.of(model("p", "m")),
                    List.of(
                        ConfigSyncFixtures.agent(
                            "h3", "m", agentConfig(List.of(), List.of(), List.of()))),
                    List.of(),
                    List.of()));

    assertEquals(1L, plan.plugins().getFirst().expectedVersion());
    assertEquals(
        document.plugins().getFirst().valuesJson(), plan.plugins().getFirst().valuesJson());
  }

  /** 插件声明的 Agent 不在导入后将生效的 Agent 池中时按既有依赖 skip 模式上报，不写入插件。 */
  @Test
  void pluginWithMissingAgentIsSkipped() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshotWithPlugins(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(),
                List.of(),
                List.of(
                    ConfigSyncFixtures.pluginRow(
                        PLUGIN_ID, 7L, "{\"promptAgentName\":\"ghost\"}"))));

    ConfigSyncPlan plan =
        pluginPlanner()
            .plan(ConfigSyncFixtures.OWNER_USER_ID, pluginParser().parse(pluginEntry("ghost")));

    assertTrue(plan.plugins().isEmpty());
    assertEquals("missing agent: ghost", reason(plan.skipped(), "plugins", PLUGIN_ID));
  }

  /** 文件内声明但失败的 Agent 已被移出依赖池：插件不得靠旧快照同名 Agent 兜底，同样按缺失依赖 skip。 */
  @Test
  void pluginDoesNotFallBackToSkippedSameNameAgent() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshotWithPlugins(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(
                    ConfigSyncFixtures.agent(
                        "a", "m", agentConfig(List.of(), List.of(), List.of()))),
                List.of(),
                List.of(
                    ConfigSyncFixtures.pluginRow(PLUGIN_ID, 7L, "{\"promptAgentName\":\"a\"}"))));
    // 文件内同名 Agent 引用不存在的工具：它必须被跳过，且不能以旧快照同名 Agent 满足插件依赖。
    when(toolCatalog.findTool(anyString())).thenReturn(Optional.empty());

    ConfigSyncPlan plan =
        pluginPlanner()
            .plan(
                ConfigSyncFixtures.OWNER_USER_ID,
                pluginParser()
                    .parse(
                        pluginEntry("a")
                            + "agents:\n"
                            + agent(
                                "a",
                                "m",
                                "      tools: [ghost_tool]\n      skills: []\n      subagents: []\n")));

    assertTrue(skipped(plan.skipped(), "agents", "a"));
    assertTrue(plan.plugins().isEmpty());
    assertEquals("missing agent: a", reason(plan.skipped(), "plugins", PLUGIN_ID));
  }

  /** 插件拒绝自身普通配置是已知输入边界：计划必须硬失败，绝不降级为 skip，也不回显配置值。 */
  @Test
  void pluginDeclarationInputErrorFailsThePlan() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshotWithPlugins(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(),
                List.of(),
                List.of(
                    ConfigSyncFixtures.pluginRow(PLUGIN_ID, 7L, "{\"promptAgentName\":\"h3\"}"))));

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                pluginPlanner()
                    .plan(
                        ConfigSyncFixtures.OWNER_USER_ID,
                        pluginParser().parse(pluginEntry("!secret-marker"))));

    assertEquals("plugin configuration is invalid: " + PLUGIN_ID, error.getMessage());
    assertTrue(error.getCause() == null);
  }

  /** 插件声明解析抛出的未知错误原样上抛，绝不伪装成校验失败或 skip。 */
  @Test
  void unexpectedPluginDeclarationErrorPropagates() {
    when(snapshotReader.read(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(
            snapshotWithPlugins(
                List.of(provider("p")),
                List.of(model("p", "m")),
                List.of(),
                List.of(),
                List.of(ConfigSyncFixtures.pluginRow(PLUGIN_ID, 1L, "{}"))));
    ConfigSyncPlanner failingPlanner =
        new ConfigSyncPlanner(
            snapshotReader,
            TestCatalogSources.singleLease(toolCatalog),
            ConfigSyncFixtures.MODEL_CONFIG_PARSER,
            ConfigSyncFixtures.GROUP_CONFIG_CODEC,
            ConfigSyncFixtures.agentDependencies(
                new ConfigSyncFixtures.FailingAgentDeclarationPlugin(PLUGIN_ID)));

    assertThrows(
        IllegalStateException.class,
        () ->
            failingPlanner.plan(
                ConfigSyncFixtures.OWNER_USER_ID, pluginParser().parse(pluginEntry("h3"))));
  }
}
