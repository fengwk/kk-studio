package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;

import java.util.List;
import java.util.UUID;

class AgentConfigCodecTest {

  private final AgentConfigCodec codec = new AgentConfigCodec(JsonMapper.builder().build());

  /** 测试意图：验证配置中的环境与工具能够往返编解码并保持元素顺序。 */
  @Test
  void roundTripsCompleteConfigAndPreservesOrder() {
    UUID environmentId = UUID.randomUUID();
    AgentConfigDTO config = config();
    config.setEnvironmentId(environmentId);
    config.setTools(List.of("read"));
    config.setSubagents(List.of("reviewer"));

    String encoded = codec.encode(config);
    AgentConfigDTO decoded = decodeEncoded(encoded);

    assertEquals(environmentId, decoded.getEnvironmentId());
    assertEquals(List.of("read"), decoded.getTools());
    assertEquals(List.of("reviewer"), decoded.getSubagents());
  }

  /** 测试意图：验证编解码时严格要求必填字段，拒绝 null 字段与非规范配置。 */
  @Test
  void rejectsIncompleteAndNonCanonicalTypedConfigs() {
    assertThrows(IllegalArgumentException.class, () -> codec.encode(null));

    AgentConfigDTO missingTools = config();
    missingTools.setTools(null);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(missingTools));

    AgentConfigDTO missingSubagents = config();
    missingSubagents.setSubagents(null);
    assertThrows(IllegalArgumentException.class, () -> codec.encode(missingSubagents));

    AgentConfigDTO whitespace = config();
    whitespace.setTools(List.of(" read "));
    assertThrows(IllegalArgumentException.class, () -> codec.encode(whitespace));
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
    config.setSubagents(List.of());
    return config;
  }
}
