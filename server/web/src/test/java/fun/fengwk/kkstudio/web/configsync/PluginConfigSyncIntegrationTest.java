package fun.fengwk.kkstudio.web.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncApplier;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncPlan;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncPlanner;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncSnapshot;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncSnapshotReader;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncYaml;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 普通插件配置作为 ConfigSync 个人资产的真实 PostgreSQL 集成契约。
 *
 * <p>校验只在这里对真实数据库、真实 Spring 写事务与真实 HTTP 边界成立：portable 导出条目只含安装身份与普通值文本（不含秘密与修订），插件与其它类别在
 * 同一次导入事务内写入，任一条目失败（第二个插件的陈旧修订、并发保存）都完整回滚本次导入的全部事实，且普通导入绝不会为已安装插件创建凭据行。
 *
 * <p>每个用例都推进真实插件配置修订，因此必须 {@link DirtiesContext} 逐方法重建 Context：共享支持基座按 Context 当前快照写回插件配置，本类的写入会
 * 故意让两者不一致。
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class PluginConfigSyncIntegrationTest extends ConfigSyncTestSupport {

  /** 本用例独享的一次性 provider 名；每个用例前都重置数据库，因此固定名不会互相干扰。 */
  private static final String CAS_PROVIDER = "plugin-sync-cas-provider";

  private static final String ROLLBACK_PROVIDER = "plugin-sync-rollback-provider";

  @Autowired private ConfigSyncParser parser;
  @Autowired private ConfigSyncPlanner planner;
  @Autowired private ConfigSyncApplier applier;
  @Autowired private ConfigSyncSnapshotReader snapshotReader;
  @Autowired private PluginManagementService pluginManagementService;
  @Autowired private PluginConfigurationRepository pluginConfigurationRepository;
  @Autowired private SystemSettingsSnapshot systemSettingsSnapshot;
  @MockitoSpyBean private PluginHttpClient pluginHttpClient;

  /** 无所有者配置行的已安装插件不能进入 Config Sync inventory 或 export。 */
  @Test
  void pluginWithoutOwnerConfigurationIsNotExported() throws Exception {
    String pluginId = getData("/api/me/plugins").get(0).path("pluginId").asText();

    JsonNode inventory = getData("/api/me/config-sync");
    assertNull(findItem(inventory.path("items"), "plugins", pluginId));
    perform(
        post("/api/me/config-sync/export")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                objectMapper.writeValueAsString(
                    Map.of("items", List.of(Map.of("kind", "plugins", "name", pluginId))))),
        400);
  }

  /** inventory 与导出把已配置插件作为 Config Sync 个人资产，且 portable 条目只含 pluginId 与 valuesJson。 */
  @SuppressWarnings("unchecked")
  @Test
  void exportsOwnersOrdinaryPluginConfiguration() throws Exception {
    Map<String, String> plugins = installedPluginValues();
    assertFalse(plugins.isEmpty(), "the web context must install at least one Plugin");
    String pluginId = plugins.keySet().iterator().next();
    String valuesJson = plugins.get(pluginId);

    JsonNode inventory = getData("/api/me/config-sync");
    JsonNode pluginItem = findItem(inventory.path("items"), "plugins", pluginId);
    assertNotNull(pluginItem, "inventory must list every installed plugin as its own entry");
    assertEquals(
        3,
        pluginItem.size(),
        "the inventory entry must only carry the reference and its dependency closure");

    JsonNode exported =
        postData(
            "/api/me/config-sync/export",
            Map.of("items", List.of(Map.of("kind", "plugins", "name", pluginId))));
    String yamlText = exported.path("yaml").asText();
    Map<String, Object> document = parseYaml(yamlText);
    assertEquals(
        List.of("format", "plugins"),
        List.copyOf(document.keySet()),
        "only the selected kind is exported");
    List<Map<String, Object>> entries = (List<Map<String, Object>>) document.get("plugins");
    assertEquals(1, entries.size());
    assertEquals(Set.of("pluginId", "valuesJson"), entries.get(0).keySet());
    assertEquals(pluginId, entries.get(0).get("pluginId"));
    assertEquals(
        JsonValues.readTree(valuesJson),
        JsonValues.readTree((String) entries.get(0).get("valuesJson")),
        "the portable entry must carry the authoritative ordinary JSON values");
    assertFalse(yamlText.contains("credential"), "credentials never leave the host");
    assertFalse(yamlText.contains("secrets"), "secret projections never leave the host");
  }

  /** A portable plugin import advances its owner row once and never creates credentials. */
  @Test
  void importsOrdinaryPluginValuesWithoutCredentials() throws Exception {
    String pluginId = "minimax-mavis";
    String values =
        getData("/api/me/plugins/" + pluginId).path("configuration").path("valuesJson").asText();

    String yaml =
        "format: kk-studio-user-config-v1\nplugins:\n"
            + "  - pluginId: "
            + pluginId
            + "\n"
            + "    valuesJson: '"
            + values.replace("'", "''")
            + "'\n";

    JsonNode preview = postData("/api/me/config-sync/check-import", Map.of("yaml", yaml));
    assertEquals(List.of("plugins/" + pluginId), references(preview.path("credentialsRequired")));
    JsonNode result = postData("/api/me/config-sync/import", Map.of("yaml", yaml));
    assertTrue(references(result.path("imported")).contains("plugins/" + pluginId));

    ConfigSyncSnapshot after = snapshotReader.read(testAdminUserId());
    PluginConfigurationRow row = pluginRow(after, pluginId);
    assertEquals(2L, row.version(), "exactly one plugin write");
    assertEquals(values, row.valuesJson());
    assertNotEquals(
        "CONNECTED",
        getData("/api/me/plugins/" + pluginId).path("status").asText(),
        "an ordinary import must never fabricate a credential for an installed plugin");
  }

  @Test
  void openCliImportRejectsUndeclaredSettingsBeforeWriting() throws Exception {
    for (String field : List.of("longPollTimeoutMillis", "instanceId")) {
      ObjectNode values = objectMapper.createObjectNode();
      if (field.equals("instanceId")) {
        values.put(field, "example");
      } else {
        values.put(field, 130000);
      }
      String yaml = pluginYaml("opencli", values);
      for (String operation : List.of("check-import", "import")) {
        perform(
            post("/api/me/config-sync/" + operation)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))),
            400);
      }
    }
    assertTrue(
        snapshotReader.read(testAdminUserId()).plugins().stream()
            .noneMatch(row -> row.pluginId().equals("opencli")));
  }

  /** Enabled plugin destinations are checked by the outbound policy and saved only when allowed. */
  @Test
  void enabledOpenCliDestinationMustBeAllowedBeforeImportAndSave() throws Exception {
    String pluginId = "opencli";
    String defaults =
        getData("/api/me/plugins/" + pluginId).at("/configuration/valuesJson").asText();
    ObjectNode values = (ObjectNode) objectMapper.readTree(defaults);
    values.put("baseUrl", "http://127.0.0.1:8899");
    values.put("enabled", true);
    String yaml = pluginYaml(pluginId, values);

    var denied =
        perform(
            put("/api/me/plugins/" + pluginId + "/configuration")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    objectMapper.writeValueAsString(
                        Map.of("expectedVersion", "1", "valuesJson", values.toString()))),
            400);
    assertTrue(
        data(denied).path("detail").asText().contains("destination rejected by outbound policy"));
    for (String operation : List.of("check-import", "import")) {
      var rejected =
          perform(
              post("/api/me/config-sync/" + operation)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))),
              400);
      assertTrue(
          data(rejected).path("detail").asText().contains("Outbound destination is not allowed"));
    }
    assertTrue(
        snapshotReader.read(testAdminUserId()).plugins().stream()
            .noneMatch(row -> row.pluginId().equals(pluginId)));

    SystemSettings settings = systemSettingsSnapshot.get();
    SystemSettings.BackendNetwork backendNetwork = settings.backendNetwork();
    SystemSettingsTestFixture.replace(
        systemSettingsSnapshot,
        new SystemSettings(
            settings.tool(),
            settings.aiRuntime(),
            settings.environment(),
            new SystemSettings.BackendNetwork(
                backendNetwork.proxyUrl(), backendNetwork.noProxyHosts(), "127.0.0.1"),
            settings.storageMedia(),
            settings.mux(),
            settings.advanced()));
    try {
      perform(
          post("/api/me/config-sync/check-import")
              .contentType(MediaType.APPLICATION_JSON)
              .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))),
          200);
      assertTrue(
          references(postData("/api/me/config-sync/import", Map.of("yaml", yaml)).path("imported"))
              .contains("plugins/" + pluginId));

      ConfigSyncSnapshot after = snapshotReader.read(testAdminUserId());
      PluginConfigurationRow saved = pluginRow(after, pluginId);
      assertEquals(2L, saved.version());
      assertEquals(values, JsonValues.readTree(saved.valuesJson()));
      JsonNode exported =
          postData(
              "/api/me/config-sync/export",
              Map.of("items", List.of(Map.of("kind", "plugins", "name", pluginId))));
      JsonNode entry =
          objectMapper.valueToTree(parseYaml(exported.path("yaml").asText())).at("/plugins/0");
      assertEquals(Set.of("pluginId", "valuesJson"), entry.propertyNames());
      assertEquals(values, JsonValues.readTree(entry.path("valuesJson").asText()));
    } finally {
      SystemSettingsTestFixture.replace(systemSettingsSnapshot, settings);
    }
  }

  /** 检查目标要解析域名，只在导入事务开始前做一次；事务内不能占着导入锁和数据库连接等待解析。 */
  @Test
  void importChecksDestinationsOnlyBeforeTheWriteTransaction() throws Exception {
    String pluginId = "opencli";
    ObjectNode values =
        (ObjectNode)
            objectMapper.readTree(
                getData("/api/me/plugins/" + pluginId).at("/configuration/valuesJson").asText());
    values.put("baseUrl", "https://hub.example.com");
    values.put("enabled", true);
    List<Boolean> checkedInsideTransaction = new ArrayList<>();
    doAnswer(
            call -> {
              checkedInsideTransaction.add(
                  TransactionSynchronizationManager.isActualTransactionActive());
              return null;
            })
        .when(pluginHttpClient)
        .validate(URI.create("https://hub.example.com"));

    JsonNode result =
        postData("/api/me/config-sync/import", Map.of("yaml", pluginYaml(pluginId, values)));

    assertEquals(List.of("plugins/" + pluginId), references(result.path("imported")));
    assertEquals(List.of(false), checkedInsideTransaction);
  }

  /** An enabled OpenCLI configuration still requires baseUrl before outbound validation. */
  @Test
  void enabledOpenCliWithoutBaseUrlIsRejectedByExistingSettingsSemantics() throws Exception {
    String pluginId = "opencli";
    ObjectNode values =
        (ObjectNode)
            objectMapper.readTree(
                getData("/api/me/plugins/" + pluginId).at("/configuration/valuesJson").asText());
    values.put("enabled", true);
    values.remove("baseUrl");

    String yaml = pluginYaml(pluginId, values);
    perform(
        post("/api/me/config-sync/import")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of("yaml", yaml))),
        400);
  }

  private String pluginYaml(String pluginId, ObjectNode values) {
    return new ConfigSyncYaml()
        .dump(
            Map.of(
                "format",
                "kk-studio-user-config-v1",
                "plugins",
                List.of(Map.of("pluginId", pluginId, "valuesJson", values.toString()))));
  }

  /** 同一次导入里第二个插件的版本冲突必须让第一个插件与 providers 的写入一起完整回滚。 */
  @Test
  void secondPluginConflictRollsBackEveryKind() throws Exception {
    List<String> pluginIds = new ArrayList<>(installedPluginValues().keySet());
    assertTrue(pluginIds.size() >= 2, "this acceptance requires two installed plugins");
    String first = pluginIds.get(0);
    String second = pluginIds.get(1);

    ConfigSyncPlan tampered =
        withStalePlugin(planFor(ROLLBACK_PROVIDER, List.of(first, second)), second);
    ConfigSyncSnapshot before = snapshotReader.read(testAdminUserId());

    assertThrows(DomainException.class, () -> applier.apply(testAdminUserId(), tampered));

    ConfigSyncSnapshot after = snapshotReader.read(testAdminUserId());
    assertEquals(
        pluginRow(before, first),
        pluginRow(after, first),
        "the first plugin already written in this transaction must be rolled back with the failing one");
    assertFalse(
        providerNames(after).contains(ROLLBACK_PROVIDER),
        "an earlier provider write must be rolled back with the failing plugin");
  }

  /** 导入事务外并发保存插件配置时，插件的版本 CAS 失败必须回滚本次导入已写入的 providers。 */
  @Test
  void concurrentPluginSaveRollsBackEveryKind() throws Exception {
    String pluginId = installedPluginValues().keySet().iterator().next();
    ConfigSyncPlan plan = planFor(CAS_PROVIDER, List.of(pluginId));
    ConfigSyncSnapshot before = snapshotReader.read(testAdminUserId());
    PluginConfigurationRow row = pluginRow(before, pluginId);

    // 并发写入：按计划期的版本保存一次普通配置。
    pluginManagementService.updateConfiguration(
        testAdminUserId(), pluginId, row.version(), row.valuesJson(), Map.of(), false);

    assertThrows(DomainException.class, () -> applier.apply(testAdminUserId(), plan));

    ConfigSyncSnapshot after = snapshotReader.read(testAdminUserId());
    assertEquals(row.version() + 1, pluginRow(after, pluginId).version());
    assertFalse(
        providerNames(after).contains(CAS_PROVIDER),
        "the earlier provider write must be rolled back when the plugin version CAS fails");
  }

  /** 读取当前用户的插件配置投影，并显式为测试写入缺少的默认配置行。 */
  private Map<String, String> installedPluginValues() throws Exception {
    Map<String, String> valuesByPlugin = new LinkedHashMap<>();
    for (JsonNode node : getData("/api/me/plugins")) {
      JsonNode valuesJson = node.path("configuration").path("valuesJson");
      if (valuesJson.isTextual()) {
        String pluginId = node.path("pluginId").asText();
        String pluginValues = valuesJson.asText();
        pluginConfigurationRepository.insertIfMissing(testAdminUserId(), pluginId, pluginValues);
        valuesByPlugin.put(pluginId, pluginValues);
      }
    }
    return valuesByPlugin;
  }

  /** Build a real parser/planner plan containing one provider and the selected plugins. */
  private ConfigSyncPlan planFor(String providerName, List<String> pluginIds) throws Exception {
    Map<String, String> plugins = installedPluginValues();
    StringBuilder yaml =
        new StringBuilder("format: kk-studio-user-config-v1\nproviders:\n")
            .append("  - name: ")
            .append(providerName)
            .append("\n    providerType: openai\n");
    if (!pluginIds.isEmpty()) {
      yaml.append("plugins:\n");
      for (String id : pluginIds) {
        yaml.append("  - pluginId: ")
            .append(id)
            .append("\n    valuesJson: '")
            .append(plugins.get(id).replace("'", "''"))
            .append("'\n");
      }
    }
    return planner.plan(
        testAdminUserId(), parser.parse(yaml.toString()), snapshotReader.read(testAdminUserId()));
  }

  /** 把指定插件的计划期版本改为陈旧值，模拟计划与提交之间的并发推进。 */
  private static ConfigSyncPlan withStalePlugin(ConfigSyncPlan plan, String pluginId) {
    List<ConfigSyncPlan.PluginImport> plugins =
        plan.plugins().stream()
            .map(
                plugin ->
                    plugin.pluginId().equals(pluginId)
                        ? new ConfigSyncPlan.PluginImport(
                            plugin.pluginId(), plugin.expectedVersion() + 1, plugin.valuesJson())
                        : plugin)
            .toList();
    return new ConfigSyncPlan(
        plan.providers(),
        plan.models(),
        plan.environments(),
        plan.agents(),
        plugins,
        plan.mcpServers(),
        plan.skillPackages(),
        plan.imported(),
        plan.skipped());
  }

  private static PluginConfigurationRow pluginRow(ConfigSyncSnapshot snapshot, String pluginId) {
    return snapshot.plugins().stream()
        .filter(row -> row.pluginId().equals(pluginId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("plugin is not in the snapshot: " + pluginId));
  }

  private static List<String> providerNames(ConfigSyncSnapshot snapshot) {
    List<String> names = new ArrayList<>();
    for (Provider provider : snapshot.providers()) {
      names.add(provider.name());
    }
    return names;
  }

  private static List<String> references(JsonNode refs) {
    List<String> values = new ArrayList<>();
    refs.forEach(ref -> values.add(ref.path("kind").asText() + "/" + ref.path("name").asText()));
    return values;
  }

  private static JsonNode findItem(JsonNode items, String kind, String name) {
    for (JsonNode item : items) {
      if (kind.equals(item.path("kind").asText()) && name.equals(item.path("name").asText())) {
        return item;
      }
    }
    return null;
  }
}
