package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.codec.AgentToolDefinitionJsonCodec;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** 严格的 ToolBinding wire JSON 编解码测试。 */
class ToolBindingJsonCodecTest {

  private static final EnvironmentId ENVIRONMENT_ID = EnvironmentId.parse("901");

  private final ToolBindingJsonCodec codec = new ToolBindingJsonCodec();
  private final AgentToolDefinitionJsonCodec definitionCodec = new AgentToolDefinitionJsonCodec();

  @Test
  void freezesExternalSourceWithoutChangingFixedToolEncoding() {
    var fixed = binding(EnvironmentSupport.NONE);
    var external =
        new ToolBinding(
            fixed.definition(),
            EnvironmentSupport.NONE,
            null,
            null,
            null,
            "[\"actor\",\"origin\",\"version\"]");
    assertEquals(external, codec.decode(codec.encode(external)));
    var invalid = codec.encodeNode(external);
    invalid.putNull("externalSource");
    assertThrows(IllegalArgumentException.class, () -> codec.decodeNode(invalid));
    invalid.put("externalSource", " ");
    assertThrows(IllegalArgumentException.class, () -> codec.decodeNode(invalid));
  }

  /** 精确 JSON 证明字段顺序 deterministic，并在 round-trip 时保证 NONE/ROUTED/REQUIRED 状态无损。 */
  @Test
  void roundTripsEveryBindingShapeWithCanonicalJson() {
    ToolBinding environment = binding(EnvironmentSupport.REQUIRED);
    String environmentJson =
        "{\"definition\":"
            + definitionCodec.encodeNode(environment.definition()).toString()
            + ",\"environmentSupport\":\"REQUIRED\""
            + ",\"environmentId\":"
            + environmentJson(ENVIRONMENT_ID)
            + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
            + "}";
    assertEquals(environmentJson, codec.encode(environment));
    assertEquals(environment, codec.decode(environmentJson));
    assertEquals(environment, codec.decodeNode(codec.encodeNode(environment)));

    ToolBinding host = binding(EnvironmentSupport.NONE);
    String hostJson =
        "{\"definition\":"
            + definitionCodec.encodeNode(host.definition()).toString()
            + ",\"environmentSupport\":\"NONE\""
            + ",\"environmentId\":null"
            + ",\"environmentName\":null,\"workdir\":null"
            + "}";
    assertEquals(hostJson, codec.encode(host));
    assertEquals(host, codec.decode(hostJson));
    assertEquals(EnvironmentSupport.NONE, codec.decode(hostJson).environmentSupport());
    assertNull(codec.decode(hostJson).environmentId());
    assertNull(codec.decode(hostJson).environmentName());

    ToolBinding optionalWithoutEnv = binding(EnvironmentSupport.ROUTED);
    String optionalWithoutEnvJson =
        "{\"definition\":"
            + definitionCodec.encodeNode(optionalWithoutEnv.definition()).toString()
            + ",\"environmentSupport\":\"ROUTED\""
            + ",\"environmentId\":null"
            + ",\"environmentName\":null,\"workdir\":null"
            + "}";
    assertEquals(optionalWithoutEnvJson, codec.encode(optionalWithoutEnv));
    assertEquals(optionalWithoutEnv, codec.decode(optionalWithoutEnvJson));
    assertEquals(
        EnvironmentSupport.ROUTED, codec.decode(optionalWithoutEnvJson).environmentSupport());
    assertNull(codec.decode(optionalWithoutEnvJson).environmentId());
    assertNull(codec.decode(optionalWithoutEnvJson).environmentName());

    ToolBinding optionalWithEnv =
        new ToolBinding(
            environment.definition(),
            EnvironmentSupport.ROUTED,
            ENVIRONMENT_ID,
            "dev",
            (ENVIRONMENT_ID) == null ? null : "/workspace");
    String optionalWithEnvJson =
        "{\"definition\":"
            + definitionCodec.encodeNode(optionalWithEnv.definition()).toString()
            + ",\"environmentSupport\":\"ROUTED\""
            + ",\"environmentId\":"
            + environmentJson(ENVIRONMENT_ID)
            + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
            + "}";
    assertEquals(optionalWithEnvJson, codec.encode(optionalWithEnv));
    assertEquals(optionalWithEnv, codec.decode(optionalWithEnvJson));
    assertEquals(EnvironmentSupport.ROUTED, codec.decode(optionalWithEnvJson).environmentSupport());
    assertEquals(ENVIRONMENT_ID, codec.decode(optionalWithEnvJson).environmentId());
    assertEquals("dev", codec.decode(optionalWithEnvJson).environmentName());

    ToolBinding required =
        new ToolBinding(
            definition("fs"),
            EnvironmentSupport.REQUIRED,
            ENVIRONMENT_ID,
            "dev",
            (ENVIRONMENT_ID) == null ? null : "/workspace");
    String requiredJson =
        "{\"definition\":"
            + definitionCodec.encodeNode(required.definition()).toString()
            + ",\"environmentSupport\":\"REQUIRED\""
            + ",\"environmentId\":"
            + environmentJson(ENVIRONMENT_ID)
            + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
            + "}";
    assertEquals(requiredJson, codec.encode(required));
    assertEquals(required, codec.decode(requiredJson));
    assertEquals(EnvironmentSupport.REQUIRED, codec.decode(requiredJson).environmentSupport());
    assertEquals(ENVIRONMENT_ID, codec.decode(requiredJson).environmentId());
  }

  /** 字符串边界在任何领域值构造之前拒绝畸形文档。 */
  @Test
  void rejectsNullDuplicateTrailingAndNonObjectDocuments() {
    String json = codec.encode(binding(EnvironmentSupport.NONE));
    String duplicate =
        json.replace("\"environmentId\":null", "\"environmentId\":null,\"environmentId\":\"902\"");

    assertThrows(NullPointerException.class, () -> codec.encode(null));
    assertThrows(NullPointerException.class, () -> codec.decode(null));
    assertThrows(NullPointerException.class, () -> codec.decodeNode(null));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("null"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("[]"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("{"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(json + " {}"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(duplicate));
  }

  /** 顶层字段必须恰好是 definition/environmentSupport/environmentId/environmentName/workdir。 */
  @Test
  void rejectsUnknownMissingAndWrongTypeTopLevelFields() {
    ToolBinding environment = binding(EnvironmentSupport.REQUIRED);
    String definition = definitionCodec.encodeNode(environment.definition()).toString();
    String valid =
        "{\"definition\":"
            + definition
            + ",\"environmentSupport\":\"REQUIRED\""
            + ",\"environmentId\":"
            + environmentJson(ENVIRONMENT_ID)
            + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
            + "}";

    // 未知字段
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.substring(0, valid.length() - 1) + ",\"extra\":true}"));

    // 缺少必要字段
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace("\"definition\":" + definition + ",", "")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace(",\"environmentSupport\":\"REQUIRED\"", "")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                valid.replace(",\"environmentId\":" + environmentJson(ENVIRONMENT_ID), "")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace(",\"environmentName\":\"dev\"", "")));

    // 字段类型与范围错误

    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace("\"definition\":" + definition, "\"definition\":1")));
    // environmentSupport 为布尔值或未知枚举值必须被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                valid.replace(
                    "\"environmentSupport\":\"REQUIRED\"", "\"environmentSupport\":true")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                valid.replace(
                    "\"environmentSupport\":\"REQUIRED\"", "\"environmentSupport\":\"UNKNOWN\"")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace(environmentJson(ENVIRONMENT_ID), "1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace("\"environmentName\":\"dev\"", "\"environmentName\":1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(valid.replace("\"definition\":" + definition, "\"definition\":null")));
  }

  /** 解码边界必须重新校验 environmentSupport 与 environmentId/environmentName 的合法组合。 */
  @Test
  void rejectsMismatchedEnvironmentRequiredAndEnvironmentCombinations() {
    ToolBinding host = binding(EnvironmentSupport.NONE);
    String definition = definitionCodec.encodeNode(host.definition()).toString();
    String prefix = "{\"definition\":" + definition;
    String suffix = "}";

    // branch 未选择 Environment 时 REQUIRED 允许冻结无环境身份；只缺一侧仍被拒绝。
    ToolBinding unbound =
        codec.decode(
            prefix
                + ",\"environmentSupport\":\"REQUIRED\""
                + ",\"environmentId\":null"
                + ",\"environmentName\":null,\"workdir\":null"
                + suffix);
    assertNull(unbound.environmentId());
    assertNull(unbound.environmentName());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"REQUIRED\""
                    + ",\"environmentId\":"
                    + environmentJson(ENVIRONMENT_ID)
                    + ",\"environmentName\":null,\"workdir\":null"
                    + suffix));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"REQUIRED\""
                    + ",\"environmentId\":null"
                    + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
                    + suffix));

    // NONE 携带 environmentId 被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"NONE\""
                    + ",\"environmentId\":"
                    + environmentJson(ENVIRONMENT_ID)
                    + ",\"environmentName\":null,\"workdir\":null"
                    + suffix));

    // NONE 携带 environmentName 被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"NONE\""
                    + ",\"environmentId\":null"
                    + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
                    + suffix));

    // ROUTED 只提供 id 不提供 name 被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"ROUTED\""
                    + ",\"environmentId\":"
                    + environmentJson(ENVIRONMENT_ID)
                    + ",\"environmentName\":null,\"workdir\":null"
                    + suffix));

    // ROUTED 只提供 name 不提供 id 被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"ROUTED\""
                    + ",\"environmentId\":null"
                    + ",\"environmentName\":\"dev\",\"workdir\":\"/workspace\""
                    + suffix));

    // environmentName 为空白字符串被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                prefix
                    + ",\"environmentSupport\":\"REQUIRED\""
                    + ",\"environmentId\":"
                    + environmentJson(ENVIRONMENT_ID)
                    + ",\"environmentName\":\"   \",\"workdir\":\"/workspace\""
                    + suffix));
  }

  @Test
  void freezesWorkdirAndRejectsMissingOrMismatchedDirectory() {
    ToolBinding original = binding(EnvironmentSupport.REQUIRED);
    assertEquals("/workspace", codec.decode(codec.encode(original)).workdir());
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(codec.encode(original).replace(",\"workdir\":\"/workspace\"", "")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolBinding(
                original.definition(),
                original.environmentSupport(),
                original.environmentId(),
                original.environmentName(),
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolBinding(
                original.definition(), original.environmentSupport(), null, null, "/workspace"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolBinding(
                original.definition(),
                original.environmentSupport(),
                original.environmentId(),
                original.environmentName(),
                "relative"));
  }

  private static ToolBinding binding(EnvironmentSupport environmentSupport) {
    boolean hasEnv = environmentSupport == EnvironmentSupport.REQUIRED;
    return new ToolBinding(
        definition(hasEnv ? "fs" : "bash"),
        environmentSupport,
        hasEnv ? ENVIRONMENT_ID : null,
        hasEnv ? "dev" : null,
        (hasEnv ? ENVIRONMENT_ID : null) == null ? null : "/workspace");
  }

  private static AgentToolDefinition definition(String name) {
    return new AgentToolDefinition(
        new ToolDescriptor(
            name,
            "Run " + name,
            name,
            new InputSchema("arguments", Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(30)),
        ToolVisibility.SELECTABLE);
  }

  private static String environmentJson(EnvironmentId environmentId) {
    return "\"" + environmentId + "\"";
  }
}
