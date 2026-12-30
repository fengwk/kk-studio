package fun.fengwk.kkstudio.harness.builtin.model;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static fun.fengwk.kkstudio.harness.builtin.invocation.codec.InvocationCodecTestFixtures.environmentModelRequest;
import static fun.fengwk.kkstudio.harness.builtin.invocation.codec.InvocationCodecTestFixtures.hostModelRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpecJsonCodec;
import fun.fengwk.kkstudio.harness.codec.ToolBindingJsonCodec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.ProviderProtocolOptions;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.codec.ModelDescriptorJsonCodec;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 紧凑 ModelRequestSpec 的严格 wire 与 round-trip 契约。 */
class ModelRequestSpecJsonCodecTest {

  private final ModelRequestSpecJsonCodec codec = new ModelRequestSpecJsonCodec();
  private final ModelDescriptorJsonCodec modelCodec = new ModelDescriptorJsonCodec();
  private final ToolBindingJsonCodec bindingCodec = new ToolBindingJsonCodec();

  @Test
  void roundTripsEnvironmentRequestWithCanonicalJson() {
    ModelRequestSpec requestSpec = environmentModelRequest();
    String expected =
        "{\"providerType\":\"OPENAI\",\"model\":"
            + modelCodec.encodeDescriptorNode(requestSpec.model())
            + ",\"variant\":"
            + modelCodec.encodeVariantNode(requestSpec.variant())
            + ",\"outputTokens\":"
            + requestSpec.outputTokens()
            + ",\"systemSections\":{\"system\":\""
            + requestSpec.systemInstruction()
            + "\"},\"toolBindings\":["
            + bindingCodec.encode(requestSpec.toolBindings().getFirst())
            + "],\"subagentBindings\":[],\"imageInputTier\":\"1080P\"}";

    assertEquals(expected, codec.encode(requestSpec));
    assertEquals(requestSpec, codec.decode(expected));
    assertEquals(requestSpec, codec.decodeNode(codec.encodeNode(requestSpec)));
    assertThrows(
        UnsupportedOperationException.class,
        () -> codec.decode(expected).toolBindings().add(requestSpec.toolBindings().getFirst()));
  }

  @Test
  void rejectsEmptyGroupAndNullMember() {
    List<ModelGroupMemberExecution> members = Collections.singletonList(null);
    assertThrows(
        NullPointerException.class,
        () -> new ModelGroupExecution(id(201), 9L, members, Set.of(429), 45));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ModelGroupExecution(id(201), 9L, List.of(), Set.of(429), 45));
  }

  // 测试意图: 组版本与每个成员的 Provider/descriptor/variant 必须完整冻结并严格 round-trip，
  // 成员切换只派生顶层执行身份，组快照本身不变。
  @Test
  void roundTripsFrozenGroupExecutionAndSelectsMemberWithoutMutatingGroup() {
    ModelRequestSpec single = hostModelRequest();
    ModelGroupMemberExecution first =
        new ModelGroupMemberExecution(single.providerType(), single.model(), single.variant());
    ModelVariant secondVariant = new ModelVariant("v2", null, PromptCacheRetention.SHORT, null);
    ModelGroupMemberExecution second =
        new ModelGroupMemberExecution(
            single.providerType(),
            new ModelDescriptor(
                single.model().providerRef(),
                id(202),
                "second-model-id",
                single.model().inputModalities(),
                single.model().tools(),
                single.model().reasoning(),
                false,
                false),
            secondVariant);
    ModelGroupExecution group =
        new ModelGroupExecution(id(201), 9L, List.of(first, second), Set.of(429, 503), 45);
    ModelRequestSpec spec =
        new ModelRequestSpec(
            first.providerType(),
            first.model(),
            first.variant(),
            single.outputTokens(),
            single.toolBindings(),
            single.subagentBindings(),
            group,
            single.systemSections(),
            ImageInputTier.ORIGINAL);

    String encoded = codec.encode(spec);
    ObjectNode groupNode = (ObjectNode) codec.encodeNode(spec).get("groupExecution");
    Set<String> groupFields = new HashSet<>();
    groupNode.propertyNames().forEach(groupFields::add);
    assertEquals(
        Set.of("groupRef", "groupVersion", "fallbackStatusCodes", "cooldownSeconds", "members"),
        groupFields);
    ModelRequestSpec decoded = codec.decode(encoded);
    assertEquals(spec, decoded);
    assertEquals(id(202), decoded.forMember(1).model().modelRef());
    assertEquals(secondVariant, decoded.forMember(1).variant());
    assertEquals(ImageInputTier.ORIGINAL, decoded.forMember(1).imageInputTier());
    assertEquals(group.groupRef(), decoded.groupExecution().groupRef());
    assertEquals(group.groupVersion(), decoded.groupExecution().groupVersion());
    assertEquals(group.members(), decoded.groupExecution().members());
    assertEquals(
        group.fallbackStatusCodes().stream().sorted().toList(),
        decoded.groupExecution().fallbackStatusCodes().stream().sorted().toList());
    assertEquals(group.cooldownSeconds(), decoded.groupExecution().cooldownSeconds());
    assertSame(decoded.groupExecution(), decoded.forMember(1).groupExecution());
  }

  @Test
  void roundTripsFrozenSubagentBindings() {
    ModelRequestSpec base = hostModelRequest();
    ModelRequestSpec requestSpec =
        spec(
            base.providerType(),
            base.model(),
            base.variant(),
            base.outputTokens(),
            "Test system instruction.",
            base.toolBindings(),
            List.of(new SubagentBinding("reviewer", "Review changes")));

    String encoded = codec.encode(requestSpec);
    assertTrue(
        encoded.contains(
            "\"subagentBindings\":[{\"name\":\"reviewer\","
                + "\"description\":\"Review changes\"}]"));
    assertEquals(requestSpec, codec.decode(encoded));
  }

  // 测试意图: agent.description 放开为 text 后，subagent 描述不能再被 512 字符上限拒绝，
  // 且长描述必须无损地穿过冻结 spec 的编解码边界。
  @Test
  void roundTripsLongSubagentDescription() {
    ModelRequestSpec base = hostModelRequest();
    String longDescription = "d".repeat(4096);
    ModelRequestSpec requestSpec =
        spec(
            base.providerType(),
            base.model(),
            base.variant(),
            base.outputTokens(),
            "Test system instruction.",
            base.toolBindings(),
            List.of(new SubagentBinding("reviewer", longDescription)));

    ModelRequestSpec decoded = codec.decode(codec.encode(requestSpec));
    assertEquals(longDescription, decoded.subagentBindings().getFirst().description());
  }

  @Test
  void encodedSpecContainsExactlyTheFrozenInvocationFields() {
    ObjectNode encoded = codec.encodeNode(environmentModelRequest());
    Set<String> fieldNames = new HashSet<>();
    encoded.propertyNames().forEach(fieldNames::add);
    assertEquals(
        Set.of(
            "providerType",
            "model",
            "variant",
            "outputTokens",
            "systemSections",
            "toolBindings",
            "subagentBindings",
            "imageInputTier"),
        fieldNames);
  }

  /** 请求重放必须读取原档位，缺失时不能替换为默认值。 */
  @Test
  void rejectsMissingFrozenImageInputTier() {
    ObjectNode encoded = codec.encodeNode(environmentModelRequest());
    encoded.remove("imageInputTier");
    var error = assertThrows(IllegalArgumentException.class, () -> codec.decodeNode(encoded));
    assertTrue(error.getMessage().contains("imageInputTier"));
  }

  /** 测试意图：system 指令由 systemSections 按自然键顺序计算，解码后与 JSON 对象键的到达顺序无关；jsonb 重排键不能改变模型可见文本。 */
  @Test
  void derivesSameSystemInstructionFromOutOfOrderSystemSections() {
    ModelRequestSpec base = hostModelRequest();
    Map<String, String> reversed = new LinkedHashMap<>();
    reversed.put("6-host-rules", "<rules>\n- be terse\n</rules>");
    reversed.put("1-role", "You are a careful reviewer.");
    ModelRequestSpec requestSpec =
        spec(
            base.providerType(),
            base.model(),
            base.variant(),
            base.outputTokens(),
            base.toolBindings(),
            base.subagentBindings(),
            null,
            reversed);
    String expected = "You are a careful reviewer.\n\n<rules>\n- be terse\n</rules>";

    String encoded = codec.encode(requestSpec);
    assertTrue(
        encoded.contains("\"systemSections\":{\"1-role\":\"You are a careful reviewer."), encoded);
    assertFalse(encoded.contains("systemInstruction"), encoded);
    assertEquals(expected, requestSpec.systemInstruction());

    ObjectNode reversedJson = codec.encodeNode(requestSpec);
    ObjectNode sections = (ObjectNode) reversedJson.get("systemSections");
    ObjectNode unordered = JsonNodeFactory.instance.objectNode();
    unordered.set("6-host-rules", sections.get("6-host-rules"));
    unordered.set("1-role", sections.get("1-role"));
    reversedJson.set("systemSections", unordered);
    ModelRequestSpec decoded = codec.decodeNode(reversedJson);
    assertEquals(expected, decoded.systemInstruction());
    assertEquals(Set.of("1-role", "6-host-rules"), decoded.systemSections().keySet());
    assertEquals(requestSpec, decoded);
    assertEquals(requestSpec, codec.decode(encoded));
  }

  /** 解码器必须拒绝缺失、为空或含空白值的 systemSections，而不是回退到任何默认文本。 */
  @Test
  void rejectsMissingOrBlankSystemSections() {
    ObjectNode missing = encodedNode();
    missing.remove("systemSections");
    assertInvalid(missing);

    ObjectNode empty = encodedNode();
    empty.putObject("systemSections");
    assertInvalid(empty);

    ObjectNode blank = encodedNode();
    blank.putObject("systemSections").put("system", " ");
    assertInvalid(blank);
  }

  @Test
  void rejectsUnknownMissingAndWrongTypeFacts() {
    ObjectNode extra = encodedNode();
    extra.put("extra", true);
    assertInvalid(extra);

    ObjectNode missing = encodedNode();
    missing.remove("toolBindings");
    assertInvalid(missing);

    ObjectNode providerType = encodedNode();
    providerType.put("providerType", "UNKNOWN");
    assertInvalid(providerType);

    ObjectNode toolsType = encodedNode();
    toolsType.putObject("toolBindings");
    assertInvalid(toolsType);

    ObjectNode toolExtra = encodedNode();
    ((ObjectNode) toolExtra.path("toolBindings").get(0)).put("extra", true);
    assertInvalid(toolExtra);

    // toolBindings 内部缺失 environmentSupport 或使用未知枚举值必须被拒绝
    ObjectNode missingSupport = encodedNode();
    ((ObjectNode) missingSupport.path("toolBindings").get(0)).remove("environmentSupport");
    assertInvalid(missingSupport);

    ObjectNode invalidSupport = encodedNode();
    ((ObjectNode) invalidSupport.path("toolBindings").get(0))
        .put("environmentSupport", "UNKNOWN_SUPPORT");
    assertInvalid(invalidSupport);

    // Subagent binding 的 name 与 description 全部必填，缺失时必须严格拒绝。
    ModelRequestSpec base = hostModelRequest();
    ModelRequestSpec specWithSubagent =
        spec(
            base.providerType(),
            base.model(),
            base.variant(),
            base.outputTokens(),
            base.systemInstruction(),
            base.toolBindings(),
            List.of(new SubagentBinding("reviewer", "review")));
    for (String field : List.of("name", "description")) {
      ObjectNode missingSubagentField = codec.encodeNode(specWithSubagent);
      ObjectNode subagent = (ObjectNode) missingSubagentField.path("subagentBindings").get(0);
      subagent.remove(field);
      assertInvalid(missingSubagentField);
    }
  }

  @Test
  void rejectsNullEncodeAndMalformedDocuments() {
    ModelRequestSpec spec = environmentModelRequest();
    String json = codec.encode(spec);
    assertEquals(spec, codec.decode(json));
    String model = "\"model\":{";
    String duplicate =
        json.replace(model, model + "\"modelRef\":\"" + spec.model().modelRef() + "\",");
    assertThrows(IllegalArgumentException.class, () -> codec.decode(duplicate));
    assertThrows(NullPointerException.class, () -> codec.encode(null));
    assertThrows(NullPointerException.class, () -> codec.decode(null));
    assertThrows(IllegalArgumentException.class, () -> codec.decode("[]"));
    assertThrows(IllegalArgumentException.class, () -> codec.decode(json + " {}"));
  }

  private ObjectNode encodedNode() {
    return codec.encodeNode(environmentModelRequest());
  }

  private void assertInvalid(ObjectNode node) {
    assertThrows(IllegalArgumentException.class, () -> codec.decodeNode(node));
  }

  /**
   * 测试意图：variant.protocolOptions 是厂商原生自由 JSON，必须按 BigDecimal 穿过冻结 spec 的编解码边界；1e309/1e-324
   * 与高精度小数不得在 double 中退化为 Infinity / 0，也不得被改写成字符串。
   */
  @Test
  void roundTripsVariantProtocolOptionsWithoutFloatLoss() {
    ModelRequestSpec base = hostModelRequest();
    String rawOptions = "{\"big\":1e309,\"tiny\":1e-324,\"exact\":0.1234567890123456789012345678}";
    ModelRequestSpec requestSpec =
        spec(
            base.providerType(),
            base.model(),
            new ModelVariant(
                "v1", "high", PromptCacheRetention.LONG, new ProviderProtocolOptions(rawOptions)),
            base.outputTokens(),
            base.systemInstruction(),
            base.toolBindings(),
            base.subagentBindings());

    String encoded = codec.encode(requestSpec);

    assertTrue(encoded.contains("\"big\":1E+309"), encoded);
    assertTrue(encoded.contains("\"tiny\":1E-324"), encoded);
    assertFalse(encoded.contains("Infinity"), encoded);

    ModelRequestSpec decoded = codec.decode(encoded);
    assertEquals(requestSpec, decoded);
    assertEquals(
        "{\"big\":1E+309,\"tiny\":1E-324,\"exact\":0.1234567890123456789012345678}",
        decoded.variant().protocolOptions().canonicalJson());
  }
}
