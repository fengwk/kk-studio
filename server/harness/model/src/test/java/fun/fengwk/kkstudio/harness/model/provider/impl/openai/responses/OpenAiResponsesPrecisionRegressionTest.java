package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import static fun.fengwk.kkstudio.harness.model.provider.impl.JsonNumberAssertions.assertExactNumber;
import static fun.fengwk.kkstudio.harness.model.provider.impl.JsonNumberAssertions.assertPreservedScale;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderStreamBridge;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderTestFixtures;
import fun.fengwk.kkstudio.harness.model.provider.impl.RecordingStreamHandler;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * 测试意图：OpenAI Responses 自由 JSON 数值语义的边界行为——工具 schema 与原生 opaque item 的数值以 {@link
 * java.math.BigDecimal} 穿过 encoder/stream/replay 边界（{@code 1e309}/{@code 1e-324} 不得退化为 {@code
 * Infinity}/{@code 0}，尾零原样保留）；JSON null 的 id/service_tier 回落协议默认（缺省），不产生 {@code "null"} 文本。
 */
class OpenAiResponsesPrecisionRegressionTest {

  private static final ObjectMapper MAPPER =
      JsonMapper.builder().enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  private static final String FREE_FORM_SCHEMA =
      ProviderTestFixtures.read(
          OpenAiResponsesPrecisionRegressionTest.class,
          "/fun/fengwk/kkstudio/harness/model/provider/impl/fixtures/precision/free-form-schema.json");

  private final ProviderDescriptor descriptor =
      new ProviderDescriptor(
          "openai_test",
          ProviderType.OPENAI_RESPONSES,
          "https://api.openai.com/v1",
          new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));
  private final ModelDescriptor model =
      new ModelDescriptor(
          9007199254741021L,
          9007199254741012L,
          "gpt-5.4-mini",
          Set.of(ModelInputModality.TEXT),
          true,
          true,
          false,
          false);

  /** strict 归一化后的工具 schema 仍是自由 JSON：数值原样进入 wire，尾零不被改写。 */
  @Test
  void encoderPreservesFreeFormToolSchemaNumberPrecision() throws Exception {
    ProviderRequest request =
        request(
            List.of(), List.of(new ProviderToolDefinition("calc", "compute", FREE_FORM_SCHEMA)));

    JsonNode consts = wire(request).path("tools").get(0).path("parameters").path("properties");

    assertExactNumber(consts.path("big").path("const"), "1e309");
    assertExactNumber(consts.path("tiny").path("const"), "1e-324");
    assertExactNumber(consts.path("exact").path("const"), "0.1234567890123456789012345678");
    assertExactNumber(consts.path("ratio").path("const"), "1.10");
    assertPreservedScale(consts.path("ratio").path("const"), "1.10");
  }

  /** 原生 message item 的未知字段穿过 SSE 解析 -> stream -> replay -> encoder 后数值类型与值仍精确。 */
  @Test
  void streamAndReplayPreserveOpaqueItemNumberPrecision() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            request(List.of(), List.of()),
            descriptor,
            new ProviderStreamBridge(new RecordingStreamHandler()));
    feedSseFrames(accumulator, "fixtures/precision/opaque-item-precision-frames.json");

    ProviderCompletion completion = accumulator.finish();
    ProviderTextBlock textBlock = (ProviderTextBlock) completion.response().blocks().getFirst();
    JsonNode opaque =
        textBlock.providerBlockData().nativeFields().path("itemFields").path("vendor_opaque");
    assertExactNumber(opaque.path("big"), "1e309");
    assertExactNumber(opaque.path("tiny"), "1e-324");
    assertExactNumber(opaque.path("exact"), "0.1234567890123456789012345678");
    assertExactNumber(opaque.path("ratio"), "1.10");
    assertPreservedScale(opaque.path("ratio"), "1.10");

    ProviderMessage assistant =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, completion.response().blocks());
    JsonNode replayed =
        firstWithField(wire(request(List.of(assistant), List.of())).path("input"), "vendor_opaque")
            .path("vendor_opaque");
    assertExactNumber(replayed.path("big"), "1e309");
    assertExactNumber(replayed.path("exact"), "0.1234567890123456789012345678");
    assertPreservedScale(replayed.path("ratio"), "1.10");
  }

  /**
   * 未知 item 的 {@code output_index} 是大整数槽位坐标：不同宽整数（含 64 位）的 item 各自独立保留， 不因 int 截断而落到同一槽位被后到的 item
   * 覆盖。
   */
  @Test
  void wideOutputIndexItemsDoNotOverwriteEachOther() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            request(List.of(), List.of()),
            descriptor,
            new ProviderStreamBridge(new RecordingStreamHandler()));
    feedSseFrames(accumulator, "fixtures/precision/wide-output-index-items.json");

    ProviderCompletion completion = accumulator.finish();
    List<ProviderOpaqueBlock> output =
        completion.response().blocks().stream()
            .filter(ProviderOpaqueBlock.class::isInstance)
            .map(ProviderOpaqueBlock.class::cast)
            .toList();
    assertEquals(2, output.size());
    assertEquals("wide_a", output.get(0).providerBlockData().itemId());
    assertExactNumber(
        output.get(0).providerBlockData().nativeFields().path("item").path("payload").path("n"),
        "2147483648");
    assertEquals("wide_b", output.get(1).providerBlockData().itemId());
    assertExactNumber(
        output.get(1).providerBlockData().nativeFields().path("item").path("payload").path("n"),
        "4294967296");

    ProviderMessage assistant =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, completion.response().blocks());
    JsonNode input = wire(request(List.of(assistant), List.of())).path("input");
    assertEquals(2, input.size());
    assertEquals("wide_a", input.get(0).path("id").asString(""));
    assertExactNumber(input.get(0).path("payload").path("n"), "2147483648");
    assertEquals("wide_b", input.get(1).path("id").asString(""));
    assertExactNumber(input.get(1).path("payload").path("n"), "4294967296");
  }

  /** JSON null 的 id/service_tier 回落协议默认（缺省），不被写成 {@code "null"} 文本。 */
  @Test
  void nullIdAndServiceTierFallBackToProtocolDefaults() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            request(List.of(), List.of()),
            descriptor,
            new ProviderStreamBridge(new RecordingStreamHandler()));
    feedSseFrames(accumulator, "fixtures/precision/null-id-frames.json");

    ProviderCompletion completion = accumulator.finish();
    assertNull(completion.response().requestId());
    assertNull(completion.response().serviceTier());
    assertEquals(GenerationStopReason.COMPLETE, completion.response().stopReason());
  }

  /** 逐帧走生产 SSE 入口 {@code handleEvent}：事件名按帧身份读取，payload 文本原样交给生产解析，数值不预先经过测试 mapper。 */
  private static void feedSseFrames(OpenAiResponsesStreamAccumulator accumulator, String fixture)
      throws Exception {
    for (JsonNode frame : frames(fixture)) {
      String text = frame.stringValue();
      accumulator.handleEvent(eventName(text), text);
    }
  }

  private static JsonNode[] frames(String fixture) throws Exception {
    JsonNode array =
        MAPPER.readTree(
            ProviderTestFixtures.read(OpenAiResponsesPrecisionRegressionTest.class, fixture));
    JsonNode[] frames = new JsonNode[array.size()];
    for (int i = 0; i < frames.length; i++) {
      frames[i] = array.get(i);
    }
    return frames;
  }

  /** 只按 token 读取帧的原生事件名（等价于 transport 提供的 SSE {@code event} 名），不读取任何数值。 */
  private static String eventName(String frame) throws Exception {
    try (JsonParser parser = MAPPER.createParser(frame)) {
      if (parser.nextToken() != JsonToken.START_OBJECT) {
        throw new AssertionError("SSE frame is not a JSON object: " + frame);
      }
      while (parser.nextToken() != JsonToken.END_OBJECT) {
        String field = parser.currentName();
        JsonToken value = parser.nextToken();
        if ("type".equals(field) && value == JsonToken.VALUE_STRING) {
          return parser.getString();
        }
        parser.skipChildren();
      }
    }
    throw new AssertionError("SSE frame has no event type: " + frame);
  }

  private static JsonNode firstWithField(JsonNode array, String field) {
    for (JsonNode element : array) {
      if (element.has(field)) {
        return element;
      }
    }
    throw new AssertionError("no element carrying field " + field + " in " + array);
  }

  private ProviderRequest request(
      List<ProviderMessage> messages, List<ProviderToolDefinition> tools) {
    return new ProviderRequest(
        model,
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        messages,
        tools,
        ProviderCacheControl.none());
  }

  private JsonNode wire(ProviderRequest request) throws Exception {
    return MAPPER.readTree(
        new OpenAiResponsesRequestEncoder().encode(request, descriptor).bodyUtf8Bytes());
  }
}
