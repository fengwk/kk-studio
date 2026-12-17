package fun.fengwk.kkstudio.platform.catalog.definition.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;

import java.util.ArrayList;
import java.util.List;

class AgentConfigCodecTest {

  private final AgentConfigCodec codec = new AgentConfigCodec(JsonMapper.builder().build());

  /** 测试意图：验证配置中的技能名称能够往返编解码并保持元素顺序。 */
  @Test
  void roundTripsCompleteConfigAndPreservesOrder() {
    AgentConfigDTO config = config();
    config.setTools(List.of("read"));
    config.setSkills(List.of("dev", "ops"));
    config.setSubagents(List.of("reviewer"));

    String encoded = codec.encode(config);
    AgentConfigDTO decoded = codec.decode(encoded);

    assertEquals(List.of("read"), decoded.getTools());
    assertEquals(List.of("dev", "ops"), decoded.getSkills());
    assertEquals(List.of("reviewer"), decoded.getSubagents());
  }

  /** 测试意图：验证编解码时严格要求必填字段，拒绝 null 字段与非规范配置。 */
  @Test
  void rejectsIncompleteAndNonCanonicalTypedConfigs() {
    assertThrows(IllegalArgumentException.class, () -> codec.encode(null));

    AgentConfigDTO missingTools = config();
    missingTools.setTools(null);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(missingTools));

    AgentConfigDTO missingSkills = config();
    missingSkills.setSkills(null);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(missingSkills));

    AgentConfigDTO missingSubagents = config();
    missingSubagents.setSubagents(null);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(missingSubagents));

    AgentConfigDTO whitespace = config();
    whitespace.setTools(List.of(" read "));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(whitespace));
  }

  /** 测试意图：验证 skills 引用列表拒绝包含 null 元素。 */
  @Test
  void rejectsNullElementsInSkills() {
    AgentConfigDTO config = config();
    List<String> skillsWithNull = new ArrayList<>();
    skillsWithNull.add("dev");
    skillsWithNull.add(null);
    config.setSkills(skillsWithNull);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(config));
  }

  /** 测试意图：验证 Skill 名称必须是规范短名，拒绝空白、超长以及包含非法分隔符的名称。 */
  @Test
  void rejectsInvalidCanonicalShortNames() {
    AgentConfigDTO blankName = config();
    blankName.setSkills(List.of(" "));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(blankName));

    AgentConfigDTO padded = config();
    padded.setSkills(List.of(" dev "));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(padded));

    AgentConfigDTO slash = config();
    slash.setSkills(List.of("my/skill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(slash));

    AgentConfigDTO colon = config();
    colon.setSkills(List.of("my:skill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(colon));

    AgentConfigDTO at = config();
    at.setSkills(List.of("my@skill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(at));

    AgentConfigDTO backslash = config();
    backslash.setSkills(List.of("my\\skill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(backslash));

    AgentConfigDTO control = config();
    control.setSkills(List.of("my\nskill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(control));

    AgentConfigDTO tooLong = config();
    tooLong.setSkills(List.of("a".repeat(65)));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(tooLong));
  }

  /** 测试意图：验证 Skill 名称严格拒绝重复。 */
  @Test
  void rejectsDuplicateSkillIdentities() {
    AgentConfigDTO duplicate = config();
    duplicate.setSkills(List.of("dev", "dev"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(duplicate));
  }

  /**
   * 测试意图：subagent 名（即 Agent 名）的 64 长度上限与保留字符集只在共享规则里定义一次；codec 是写路径的第一道 校验，必须与 Agent
   * 名规则给出同一结论，而不能放行到 128。
   */
  @Test
  void rejectsSubagentNamesOutsideTheSharedRule() {
    AgentConfigDTO tooLong = config();
    tooLong.setSubagents(List.of("a".repeat(65)));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(tooLong));

    AgentConfigDTO boundary = config();
    boundary.setSubagents(List.of("a".repeat(64)));
    assertEquals(List.of("a".repeat(64)), codec.decode(codec.encode(boundary)).getSubagents());

    for (String reserved : List.of("my:agent", "my/agent", "my@agent", "my\\agent")) {
      AgentConfigDTO separated = config();
      separated.setSubagents(List.of(reserved));
      assertThrows(IllegalArgumentException.class, () -> codec.encode(separated));
    }
  }

  /** Skill entries are string names, not catalog references. */
  @Test
  void rejectsObjectSkillEntries() {
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[],\"skills\":[{\"name\":\"dev\"}],\"subagents\":[]}"));
  }

  /** 持久化 JSON 的已知顶层字段必须禁止重复，避免重复键的解析结果依赖 Jackson 行为。 */
  @Test
  void rejectsDuplicateKnownTopLevelFields() {
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[],\"tools\":[],\"skills\":[],\"subagents\":[]}"));
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[],\"skills\":[],\"skills\":[],\"subagents\":[]}"));
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[],\"skills\":[],\"subagents\":[],\"subagents\":[]}"));
  }

  @Test
  void rejectsMalformedUnknownCoercedAndTrailingJson() {
    assertThrows(IllegalStateException.class, () -> codec.decode(null));
    assertThrows(IllegalStateException.class, () -> codec.decode(" "));
    assertThrows(IllegalStateException.class, () -> codec.decode("null"));
    assertThrows(IllegalStateException.class, () -> codec.decode("{}"));
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[],\"skills\":[],\"subagents\":[],\"unknown\":true}"));
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[\"read\"],\"skills\":[],\"subagents\":[42]}"));
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[42],\"skills\":[],\"subagents\":[]}"));
    assertThrows(
        IllegalStateException.class,
        () -> codec.decode("{\"tools\":[],\"skills\":[],\"subagents\":[]} {}"));
  }

  private static AgentConfigDTO config() {
    AgentConfigDTO config = new AgentConfigDTO();
    config.setTools(List.of());
    config.setSkills(List.of());
    config.setSubagents(List.of());
    return config;
  }
}
