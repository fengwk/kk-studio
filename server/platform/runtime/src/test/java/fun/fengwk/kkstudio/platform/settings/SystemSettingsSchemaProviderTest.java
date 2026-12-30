package fun.fengwk.kkstudio.platform.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO;

import java.lang.reflect.RecordComponent;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Schema 与 SystemSettings record 的可编辑 leaf 契约测试。 */
class SystemSettingsSchemaProviderTest {

  private static final Set<String> CUSTOM_ATOMIC_LEAVES = Set.of("tool.permission");

  @Test
  void schemaPathsExactlyCoverEditableRecordLeavesAndMetadataKeysAreUnique() {
    SystemSettingsSchemaDTO schema = new SystemSettingsSchemaProvider().get();
    Set<String> expectedPaths = new HashSet<>();
    collectRecordLeaves(SystemSettings.class, "", expectedPaths);
    Set<String> actualPaths = new HashSet<>();
    Set<String> sectionKeys = new HashSet<>();
    Set<String> groupKeys = new HashSet<>();

    for (SystemSettingsSchemaDTO.SectionDTO section : schema.getSections()) {
      assertTrue(sectionKeys.add(section.getKey()), "duplicate section key: " + section.getKey());
      for (SystemSettingsSchemaDTO.GroupDTO group : section.getGroups()) {
        assertTrue(groupKeys.add(group.getKey()), "duplicate group key: " + group.getKey());
        for (SystemSettingsSchemaDTO.FieldDTO field : group.getFields()) {
          assertTrue(actualPaths.add(field.getPath()), "duplicate field path: " + field.getPath());
          assertTrue(field.getType() != null, "schema field type is required: " + field.getPath());
        }
      }
    }

    // 反射集合与 schema 集合必须逐项相等，防止新增 record leaf 后只更新 UI 数量而漏掉路径。
    assertEquals(expectedPaths, actualPaths);
  }

  @Test
  void sectionOrderMatchesTheBaselineSettingsTabs() {
    // 基线 settings-tabs 顺序（General 在前端本地）：aiRuntime -> tool -> environment
    // -> backendNetwork -> storageMedia -> mux -> advanced；页签按这个顺序展示。
    assertEquals(
        List.of(
            "aiRuntime",
            "tool",
            "environment",
            "backendNetwork",
            "storageMedia",
            "mux",
            "advanced"),
        new SystemSettingsSchemaProvider()
            .get().getSections().stream().map(SystemSettingsSchemaDTO.SectionDTO::getKey).toList());
  }

  @Test
  void backendNetworkDescribesOnlyBackendProxyWithTextBounds() {
    // 精确 schema 契约阻止运行期开关、模块覆盖或 nullable/长度边界漂移。
    SystemSettingsSchemaDTO.SectionDTO section =
        new SystemSettingsSchemaProvider().get().getSections().get(3);
    assertEquals("backendNetwork", section.getKey());
    assertEquals("settings.tabs.backendNetwork", section.getLabelKey());
    assertEquals("settings.section.backendNetwork.description", section.getDescriptionKey());
    assertEquals(2, section.getGroups().size());
    SystemSettingsSchemaDTO.GroupDTO group = section.getGroups().get(0);
    assertEquals("backendNetwork.proxy", group.getKey());
    assertEquals("settings.section.backendNetwork.proxy.title", group.getLabelKey());
    assertEquals("settings.section.backendNetwork.proxy.description", group.getDescriptionKey());
    assertEquals(2, group.getFields().size());
    for (SystemSettingsSchemaDTO.FieldDTO field : group.getFields()) {
      assertEquals(SystemSettingsSchemaDTO.FieldType.TEXT, field.getType());
      assertEquals("settings.field." + field.getPath(), field.getLabelKey());
      assertEquals(field.getLabelKey() + ".hint", field.getHintKey());
    }
    assertEquals("backendNetwork.proxyUrl", group.getFields().get(0).getPath());
    assertEquals(true, group.getFields().get(0).isNullable());
    assertEquals(2048, group.getFields().get(0).getMax());
    assertEquals("backendNetwork.noProxyHosts", group.getFields().get(1).getPath());
    assertEquals(false, group.getFields().get(1).isNullable());
    assertEquals(4096, group.getFields().get(1).getMax());

    SystemSettingsSchemaDTO.GroupDTO destinations = section.getGroups().get(1);
    assertEquals("backendNetwork.destinations", destinations.getKey());
    assertEquals(1, destinations.getFields().size());
    SystemSettingsSchemaDTO.FieldDTO allowlist = destinations.getFields().get(0);
    assertEquals("backendNetwork.allowedPrivateDestinations", allowlist.getPath());
    assertEquals(SystemSettingsSchemaDTO.FieldType.TEXT, allowlist.getType());
    assertEquals(false, allowlist.isNullable());
    assertEquals(4096, allowlist.getMax());
  }

  @Test
  void uploadTtlUsesFullPositiveMetadataRange() {
    var field =
        new SystemSettingsSchemaProvider()
            .get()
            .getSections()
            .get(4)
            .getGroups()
            .get(0)
            .getFields()
            .get(0);
    assertEquals("storageMedia.uploadExpiresSeconds", field.getPath());
    assertEquals(SystemSettingsSchemaDTO.FieldType.LONG, field.getType());
    assertEquals(1, field.getMin());
    assertEquals(Integer.MAX_VALUE, field.getMax());
  }

  /** STUN 使用可留空但不可为 null 的有界文本列表。 */
  @Test
  void muxDescribesBoundedStunUrlList() {
    SystemSettingsSchemaDTO.SectionDTO section =
        new SystemSettingsSchemaProvider().get().getSections().get(5);
    assertEquals("mux", section.getKey());
    assertEquals(1, section.getGroups().size());
    SystemSettingsSchemaDTO.GroupDTO group = section.getGroups().get(0);
    assertEquals("stun", group.getKey());
    assertEquals(2, group.getFields().size());
    SystemSettingsSchemaDTO.FieldDTO field = group.getFields().get(0);
    assertEquals("mux.stunUrls", field.getPath());
    assertEquals(SystemSettingsSchemaDTO.FieldType.TEXT_LIST, field.getType());
    assertEquals(false, field.isNullable());
    assertEquals(16, field.getMax());

    SystemSettingsSchemaDTO.FieldDTO udpPort = group.getFields().get(1);
    assertEquals("mux.daemonUdpPort", udpPort.getPath());
    assertEquals(SystemSettingsSchemaDTO.FieldType.INTEGER, udpPort.getType());
    assertEquals(false, udpPort.isNullable());
    assertEquals(0, udpPort.getMin());
    assertEquals(65_535, udpPort.getMax());
  }

  /** 上下文压缩组只暴露保留最近 token 预算。 */
  @Test
  void compactionGroupDescribesKeepRecentTokenBudget() {
    SystemSettingsSchemaDTO.SectionDTO section =
        new SystemSettingsSchemaProvider().get().getSections().get(0);
    assertEquals("aiRuntime", section.getKey());
    SystemSettingsSchemaDTO.GroupDTO group = section.getGroups().get(2);
    assertEquals("aiRuntime.compaction", group.getKey());
    assertEquals("settings.section.aiRuntime.compaction.title", group.getLabelKey());
    assertEquals("settings.section.aiRuntime.compaction.description", group.getDescriptionKey());
    assertEquals(1, group.getFields().size());
    for (SystemSettingsSchemaDTO.FieldDTO field : group.getFields()) {
      assertEquals("settings.field." + field.getPath(), field.getLabelKey());
      assertEquals(field.getLabelKey() + ".hint", field.getHintKey());
    }

    SystemSettingsSchemaDTO.FieldDTO keepRecent = group.getFields().get(0);
    assertEquals("aiRuntime.compactionKeepRecentTokens", keepRecent.getPath());
    assertEquals(SystemSettingsSchemaDTO.FieldType.INTEGER, keepRecent.getType());
    assertEquals(false, keepRecent.isNullable());
    assertEquals(1, keepRecent.getMin());
  }

  private static void collectRecordLeaves(Class<?> type, String prefix, Set<String> paths) {
    for (RecordComponent component : type.getRecordComponents()) {
      String path = prefix.isEmpty() ? component.getName() : prefix + "." + component.getName();
      if (CUSTOM_ATOMIC_LEAVES.contains(path) || !component.getType().isRecord()) {
        paths.add(path);
      } else {
        collectRecordLeaves(component.getType(), path, paths);
      }
    }
  }
}
