package fun.fengwk.kkstudio.platform.catalog.definition.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

class AgentConfigCodecTest {

  private final AgentConfigCodec codec = new AgentConfigCodec(JsonMapper.builder().build());

  /** 测试意图：验证配置中的环境与技能名称能够往返编解码并保持元素顺序。 */
  @Test
  void roundTripsCompleteConfigAndPreservesOrder() {
    UUID environmentId = UUID.randomUUID();
    AgentConfigDTO config = config();
    config.setEnvironmentId(environmentId);
    config.setTools(List.of("read"));
    config.setSkills(List.of("dev", "Git Helper", "制图"));
    config.setSubagents(List.of("reviewer"));

    String encoded = codec.encode(config);
    AgentConfigDTO decoded = decodeEncoded(encoded);

    assertEquals(environmentId, decoded.getEnvironmentId());
    assertEquals(List.of("read"), decoded.getTools());
    assertEquals(List.of("dev", "Git Helper", "制图"), decoded.getSkills());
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

  /** 测试意图：验证 Skill 名称只拒绝非规范形状，允许内部空白、大小写、标点与 Unicode。 */
  @Test
  void acceptsSkillNamesWithExactUnicodeAndRejectsNonCanonicalShapes() {
    for (String name :
        List.of(
            "Git Helper", "Review_Skill", "my/skill", "my:skill", "my@skill", "my\\skill", "制图")) {
      AgentConfigDTO valid = config();
      valid.setSkills(List.of(name));
      assertEquals(List.of(name), decodeEncoded(codec.encode(valid)).getSkills());
    }

    AgentConfigDTO blankName = config();
    blankName.setSkills(List.of(" "));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(blankName));

    AgentConfigDTO padded = config();
    padded.setSkills(List.of(" dev "));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(padded));

    AgentConfigDTO control = config();
    control.setSkills(List.of("my\nskill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(control));

    AgentConfigDTO lineSeparator = config();
    lineSeparator.setSkills(List.of("my\u2028skill"));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(lineSeparator));

    AgentConfigDTO tooLong = config();
    tooLong.setSkills(List.of("a".repeat(129)));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(tooLong));

    AgentConfigDTO unicodeBoundary = config();
    String unicode128 = "\uD83D\uDE00".repeat(128);
    unicodeBoundary.setSkills(List.of(unicode128));
    assertEquals(List.of(unicode128), decodeEncoded(codec.encode(unicodeBoundary)).getSkills());
  }

  @Test
  void rejectsMoreThan128SkillNames() {
    AgentConfigDTO config = config();
    List<String> skills = new ArrayList<>();
    for (int index = 0; index < 129; index++) {
      skills.add("skill-" + index);
    }
    config.setSkills(skills);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(config));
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
    assertEquals(List.of("a".repeat(64)), decodeEncoded(codec.encode(boundary)).getSubagents());

    for (String reserved : List.of("my:agent", "my/agent", "my@agent", "my\\agent")) {
      AgentConfigDTO separated = config();
      separated.setSubagents(List.of(reserved));
      assertThrows(IllegalArgumentException.class, () -> codec.encode(separated));
    }
  }

  private static AgentConfigDTO decodeEncoded(String encoded) {
    return JsonMapper.builder().build().readValue(encoded, AgentConfigDTO.class);
  }

  private static AgentConfigDTO config() {
    AgentConfigDTO config = new AgentConfigDTO();
    config.setTools(List.of());
    config.setSkills(List.of());
    config.setSubagents(List.of());
    return config;
  }
}
