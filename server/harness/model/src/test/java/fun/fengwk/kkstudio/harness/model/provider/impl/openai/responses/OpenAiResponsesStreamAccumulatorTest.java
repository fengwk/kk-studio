package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderProtocolEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderStreamBridge;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 验证 OpenAI Responses SSE 流式状态机的事件聚合、截断诊断、用量归一化与原生 block 生成。 */
class OpenAiResponsesStreamAccumulatorTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private ProviderDescriptor createDescriptor() {
    return new ProviderDescriptor(
        "openai_test",
        ProviderType.OPENAI_RESPONSES,
        "https://api.openai.com/v1",
        new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));
  }

  private ProviderRequest createRequest() {
    ModelDescriptor model =
        new ModelDescriptor(
            "openai_test",
            "gpt-5.4-mini",
            "gpt-5.4-mini",
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false);
    return new ProviderRequest(
        model,
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of(),
        ProviderCacheControl.none());
  }

  /** 意图：验证正常文本流式生成完整生命周期。 */
  @Test
  void test_normalTextStreamAccumulation() throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_123\",\"service_tier\":\"default\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"message\",\"role\":\"assistant\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.content_part.added\",\"output_index\":0,\"content_index\":0,\"part\":{\"type\":\"output_text\",\"text\":\"\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"Hello\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\" World\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.done\",\"output_index\":0,\"content_index\":0,\"text\":\"Hello World\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello World\"}]}}"));

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_123\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":100,\"output_tokens\":50,\"total_tokens\":150,"
            + "\"input_tokens_details\":{\"cached_tokens\":30,\"cache_write_tokens\":10},"
            + "\"output_tokens_details\":{\"reasoning_tokens\":20}}}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals("Hello World", resp.text());
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("resp_123", resp.requestId());
    assertEquals("default", resp.serviceTier());

    // 验证用量归一化：60 普通输入, 50 输出（含 20 reasoning）, 30 cached, 10 cacheWrite, 150 total
    ModelUsage usage = resp.usage();
    assertEquals(60L, usage.inputTokens());
    assertEquals(50L, usage.outputTokens());
    assertEquals(30L, usage.cacheReadTokens());
    assertEquals(10L, usage.cacheWriteTokens());
    assertEquals(20L, usage.reasoningTokens());
    assertEquals(150L, usage.providerTotalTokens());

    // 验证 rawUsageJson 保真
    JsonNode rawUsage = MAPPER.readTree(resp.rawUsageJson());
    assertEquals(100L, rawUsage.path("input_tokens").asLong(0L));
    assertEquals(50L, rawUsage.path("output_tokens").asLong(0L));
    assertEquals(150L, rawUsage.path("total_tokens").asLong(0L));

    // The completed text block owns the Responses item and content metadata.
    ProviderTextBlock textBlock = (ProviderTextBlock) resp.blocks().get(0);
    assertEquals("Hello World", textBlock.text());
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, textBlock.providerBlockData().protocol());
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
    assertTrue(textBlock.providerBlockData().itemStart());

    // 验证事件分发
    assertEquals(2, emittedEvents.size());
    assertTrue(emittedEvents.get(0) instanceof ProviderStreamEvent.TextDelta);
    assertEquals("Hello", ((ProviderStreamEvent.TextDelta) emittedEvents.get(0)).text());
    assertEquals(" World", ((ProviderStreamEvent.TextDelta) emittedEvents.get(1)).text());
  }

  /** 意图：refusal 是正常完成的可见助手文本，终态不得与流式 delta 重复，且保留 block 元数据。 */
  @Test
  void test_refusalStreamProducesVisibleCompletedTextWithoutDuplication() throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_refusal\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"msg_refusal\",\"type\":\"message\",\"role\":\"assistant\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.refusal.delta\",\"item_id\":\"msg_refusal\","
                + "\"output_index\":0,\"content_index\":0,\"delta\":\"I cannot\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.refusal.delta\",\"item_id\":\"msg_refusal\","
                + "\"output_index\":0,\"content_index\":0,\"delta\":\" help with that.\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.refusal.done\",\"item_id\":\"msg_refusal\","
                + "\"output_index\":0,\"content_index\":0,\"refusal\":\"I cannot help with that.\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"msg_refusal\",\"type\":\"message\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"refusal\",\"refusal\":\"I cannot help with that.\"}]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_refusal\","
                + "\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"id\":\"msg_refusal\","
                + "\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"refusal\","
                + "\"refusal\":\"I cannot help with that.\"}]}]}}"));

    ProviderResponse response = accumulator.response();
    assertEquals("I cannot help with that.", response.text());
    assertEquals(GenerationStopReason.COMPLETE, response.stopReason());
    assertEquals(2, emittedEvents.size());
    assertEquals("I cannot", ((ProviderStreamEvent.TextDelta) emittedEvents.get(0)).text());
    assertEquals(" help with that.", ((ProviderStreamEvent.TextDelta) emittedEvents.get(1)).text());

    ProviderTextBlock refusalBlock = (ProviderTextBlock) response.blocks().get(0);
    assertEquals("I cannot help with that.", refusalBlock.text());
    assertTrue(refusalBlock.providerBlockData().refusal());
    assertEquals("refusal", refusalBlock.providerBlockData().contentType());
  }

  /** 测试意图：终态后的已知语义事件拒绝，空帧和 [DONE] 仍可忽略，且原生事件已经记录。 */
  @Test
  void rejectsKnownSemanticEventAfterTerminal() throws Exception {
    List<ProviderProtocolEvent> protocolEvents = new ArrayList<>();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {}

              @Override
              public void onProtocolEvent(ProviderProtocolEvent event) {
                protocolEvents.add(event);
              }

              @Override
              public void onComplete(ProviderCompletion completion) {}

              @Override
              public void onError(ProviderException error) {}
            });
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), bridge);
    accumulator.handleEvent(
        "response.completed",
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"output\":[],\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}");
    accumulator.handleEvent(null, "");
    accumulator.handleEvent(null, "[DONE]");
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                accumulator.handleEvent(
                    "response.output_text.delta",
                    "{\"type\":\"response.output_text.delta\",\"delta\":\"tail\"}"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    assertTrue(
        protocolEvents.stream().anyMatch(event -> "response.completed".equals(event.eventType())));
    assertTrue(
        protocolEvents.stream()
            .anyMatch(event -> "response.output_text.delta".equals(event.eventType())));
  }

  /** 测试意图：同 identity 的重复 added 保留已累积参数；不同 identity 明确拒绝。 */
  @Test
  void duplicateAddedKeepsArgumentsAndRejectsDifferentIdentity() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            """
            {"type":"response.function_call_arguments.delta","item_id":"item_1","delta":"{\\"x\\":"}
            """));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            """
            {"type":"response.function_call_arguments.delta","item_id":"item_1","delta":"1}"}
            """));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}"));
    assertEquals("{\"x\":1}", accumulator.response().toolCalls().get(0).argumentsJson());

    OpenAiResponsesStreamAccumulator conflicting =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    conflicting.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\"}}"));
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                conflicting.processEvent(
                    MAPPER.readTree(
                        "{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_2\",\"name\":\"lookup\"}}")));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
  }

  /** 测试意图：usage 子计数相加溢出或超过父总量时拒绝，不能用 clamp 掩盖。 */
  @Test
  void usageBreakdownOverflowAndExcessAreInvalid() throws Exception {
    ProviderException overflow =
        assertThrows(
            ProviderException.class,
            () -> completeWithUsage(Long.MAX_VALUE, Long.MAX_VALUE, 1L, 0L, 1L));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, overflow.kind());
    ProviderException excess =
        assertThrows(ProviderException.class, () -> completeWithUsage(1L, 0L, 0L, 3L, 0L));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, excess.kind());
  }

  private ProviderResponse completeWithUsage(
      long input, long cached, long cacheWrite, long reasoning, long output) throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_usage\",\"status\":\"completed\",\"output\":[],\"usage\":{"
                + "\"input_tokens\":"
                + input
                + ",\"output_tokens\":"
                + output
                + ",\"input_tokens_details\":{\"cached_tokens\":"
                + cached
                + ",\"cache_write_tokens\":"
                + cacheWrite
                + "},\"output_tokens_details\":{\"reasoning_tokens\":"
                + reasoning
                + "}}}}"));
    return accumulator.response();
  }

  /** 意图：验证如果未收到终态事件而过早结束流，finish 明确抛出 INVALID_RESPONSE。 */
  @Test
  void test_prematureEofThrowsInvalidResponse() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_123\"}}"));
    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.output_text.delta\",\"delta\":\"Hi\"}"));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertTrue(ex.getMessage().contains("premature EOF"));
  }

  /** 意图：验证 incomplete_details 包含 max_output_tokens 时映射为 LENGTH，未闭合工具生成诊断且不生成工具 block。 */
  @Test
  void test_incompleteLengthWithTruncatedToolCall() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"search\"}}"));
    // 未收到 arguments 结束，直接返回 incomplete (max_output_tokens)
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
                + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"},"
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30}}}"));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.LENGTH, resp.stopReason());
    assertEquals(1, resp.toolCallDiagnostics().size());
    assertEquals("call_abc", resp.toolCallDiagnostics().get(0).id());
    assertTrue(
        resp.toolCalls().isEmpty(), "truncated tool call must not be synthesized into toolCalls");
    assertTrue(resp.blocks().isEmpty());
  }

  /** 意图：验证 incomplete_details 包含 content_filter 时映射为 FILTERED，并清空工具与 response blocks。 */
  @Test
  void test_incompleteContentFilterYieldsFilteredStopReason() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
                + "\"incomplete_details\":{\"reason\":\"content_filter\"},"
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30}}}"));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.FILTERED, resp.stopReason());
    assertTrue(resp.toolCalls().isEmpty());
    assertTrue(resp.toolCallDiagnostics().isEmpty());
    assertTrue(resp.blocks().isEmpty());
  }

  /** 意图：验证三种错误事件均由状态机立即派发为异常，而非等待终态或在 finish 时才失败。 */
  @Test
  void test_streamErrorPayloadThrowsImmediately() throws Exception {
    for (String payload :
        List.of(
            "{\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"server_error\",\"message\":\"fake-sse-token\",\"request_id\":\"sse-request-private\",\"cf_ray\":\"sse-ray-private\"}}}",
            "{\"type\":\"response.error\",\"error\":{\"code\":\"server_error\",\"message\":\"fake-sse-token\"}}",
            "{\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"fake-sse-token\",\"param\":null,\"sequence_number\":1}")) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
      ProviderException ex =
          assertThrows(
              ProviderException.class, () -> accumulator.processEvent(MAPPER.readTree(payload)));
      assertEquals(ProviderErrorKind.TRANSIENT, ex.kind());
      assertEquals(OpenAiResponsesErrorMapper.MSG_TRANSIENT, ex.getMessage());
      assertFalse(ex.getMessage().contains("fake-sse-token"));
      assertNull(ex.providerErrorCode());
      assertNull(ex.metadata().requestId());
      assertNull(ex.metadata().cfRay());
      assertEquals(ModelFailureMetadata.TransportStage.STREAM, ex.metadata().transportStage());
    }
  }

  /** 意图：验证 SSE ping、[DONE]、空数据以及未知事件被忽略，非 JSON 数据抛出 INVALID_RESPONSE。 */
  @Test
  void test_sseEdgeEventsAndInvalidJson() {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // ping / [DONE] / blank / null
    accumulator.handleEvent("ping", "");
    accumulator.handleEvent(null, "");
    accumulator.handleEvent(null, "   ");
    accumulator.handleEvent(null, "[DONE]");
    accumulator.handleEvent(null, "  [DONE]  ");

    // unknown json event
    accumulator.handleEvent(null, "{\"type\":\"custom.unknown.event\"}");

    // invalid json throws INVALID_RESPONSE
    assertThrows(
        ProviderException.class, () -> accumulator.handleEvent(null, "not a valid json object"));
  }

  /** 意图：验证当 native usage 缺失 total_tokens 时，providerTotalTokens 置 0 且 rawUsageJson 省略该字段，无虚假合成。 */
  @Test
  void test_missingTotalTokensPreservesZeroAndOmitsFromRawUsageJson() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_no_tot\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Done\"}]}}"));

    // usage 块仅有 input_tokens 与 output_tokens，无 total_tokens
    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_no_tot\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":40,\"output_tokens\":20,"
            + "\"input_tokens_details\":{\"cached_tokens\":10,\"cache_write_tokens\":5},"
            + "\"output_tokens_details\":{\"reasoning_tokens\":5}}}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals("Done", resp.text());
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());

    ModelUsage usage = resp.usage();
    assertEquals(25L, usage.inputTokens());
    assertEquals(20L, usage.outputTokens());
    assertEquals(10L, usage.cacheReadTokens());
    assertEquals(5L, usage.cacheWriteTokens());
    assertEquals(5L, usage.reasoningTokens());
    // 关键：缺失 total_tokens 时保持 unknown，不合成 60
    assertNull(usage.providerTotalTokens());

    // 验证 rawUsageJson 保真不包含 total_tokens
    JsonNode rawUsage = MAPPER.readTree(resp.rawUsageJson());
    assertEquals(40L, rawUsage.path("input_tokens").asLong(0L));
    assertEquals(20L, rawUsage.path("output_tokens").asLong(0L));
    assertFalse(
        rawUsage.has("total_tokens"),
        "rawUsageJson must omit total_tokens when absent from native usage");
  }

  /** 意图：验证非 JSON Object 的 usage 字段（如数组、字符串、数字）直接抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsNonObjectUsage() throws Exception {
    List<String> invalidUsages = List.of("[1, 2, 3]", "\"not_an_object\"", "12345");
    for (String invalidUsage : invalidUsages) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
      String event =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":"
              + invalidUsage
              + "}}";
      ProviderException ex =
          assertThrows(
              ProviderException.class, () -> accumulator.processEvent(MAPPER.readTree(event)));
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证非 JSON Object 的 usage details 字段直接抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsNonObjectUsageDetails() throws Exception {
    OpenAiResponsesStreamAccumulator acc1 =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    String badInDetails =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":10,\"input_tokens_details\":[1,2]}}}";
    ProviderException ex1 =
        assertThrows(
            ProviderException.class, () -> acc1.processEvent(MAPPER.readTree(badInDetails)));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex1.kind());

    OpenAiResponsesStreamAccumulator acc2 =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    String badOutDetails =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":10,\"output_tokens_details\":\"bad\"}}}";
    ProviderException ex2 =
        assertThrows(
            ProviderException.class, () -> acc2.processEvent(MAPPER.readTree(badOutDetails)));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex2.kind());
  }

  /** 意图：验证缺失 mandatory input_tokens 或 output_tokens 严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsMissingMandatoryUsageTokens() {
    List<String> badUsages = List.of("{\"output_tokens\": 10}", "{\"input_tokens\": 10}");

    for (String badUsage : badUsages) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
      String event =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":"
              + badUsage
              + "}}";
      ProviderException ex =
          assertThrows(
              ProviderException.class,
              () -> {
                accumulator.processEvent(MAPPER.readTree(event));
                accumulator.finish();
              });
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证 usage 中负数 token 计数严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsNegativeUsageTokens() {
    List<String> badUsages =
        List.of(
            "{\"input_tokens\": -1, \"output_tokens\": 10}",
            "{\"input_tokens\": 10, \"output_tokens\": -5}",
            "{\"input_tokens\": 10, \"output_tokens\": 10, \"total_tokens\": -1}",
            "{\"input_tokens\": 10, \"output_tokens\": 10,\"input_tokens_details\": {\"cached_tokens\": -2}}");

    for (String badUsage : badUsages) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
      String event =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":"
              + badUsage
              + "}}";
      ProviderException ex =
          assertThrows(
              ProviderException.class, () -> accumulator.processEvent(MAPPER.readTree(event)));
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证 usage 中浮点数或字符串类型的 token 计数严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsNonIntegralUsageTokens() {
    List<String> nonIntegralUsages =
        List.of(
            "{\"input_tokens\": 10.5, \"output_tokens\": 10}",
            "{\"input_tokens\": \"100\", \"output_tokens\": 10}",
            "{\"input_tokens\": 10, \"output_tokens\": 10, \"total_tokens\": 20.0}",
            "{\"input_tokens\": 10, \"output_tokens\": 10,\"input_tokens_details\": {\"cached_tokens\": \"20\"}}");

    for (String badUsage : nonIntegralUsages) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
      String event =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":"
              + badUsage
              + "}}";
      ProviderException ex =
          assertThrows(
              ProviderException.class, () -> accumulator.processEvent(MAPPER.readTree(event)));
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证 usage 中超出 long 范围的大整数严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsOutOfRangeUsageTokens() {
    List<String> outOfRangeUsages =
        List.of(
            "{\"input_tokens\": 999999999999999999999999999999999999999999, \"output_tokens\": 10}",
            "{\"input_tokens\": 10, \"output_tokens\": 999999999999999999999999999999999999999999}",
            "{\"input_tokens\": 10, \"output_tokens\": 10, \"total_tokens\": 999999999999999999999999999999999999999999}",
            "{\"input_tokens\": 10, \"output_tokens\": 10, \"input_tokens_details\": {\"cached_tokens\": 999999999999999999999999999999999999999999}}");

    for (String badUsage : outOfRangeUsages) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
      String event =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":"
              + badUsage
              + "}}";
      ProviderException ex =
          assertThrows(
              ProviderException.class, () -> accumulator.processEvent(MAPPER.readTree(event)));
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证后续 usage snapshot 完整覆盖前一 snapshot，缺失字段重置为 0 而非继承旧值，rawUsageJson 精确保留最新快照。 */
  @Test
  void test_usageSnapshotOverwritesPreviousSnapshotCompletely() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // 快照 1：包含所有字段
    String snapshot1 =
        "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_snap\",\"service_tier\":\"default\","
            + "\"usage\":{\"input_tokens\":100,\"output_tokens\":50,\"total_tokens\":150,"
            + "\"input_tokens_details\":{\"cached_tokens\":30,\"cache_write_tokens\":10},"
            + "\"output_tokens_details\":{\"reasoning_tokens\":20},\"snapshot_version\":1}}}";
    accumulator.processEvent(MAPPER.readTree(snapshot1));

    // 快照 2：total_tokens、details 全部省略
    String snapshot2 =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_snap\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":80,\"output_tokens\":40,\"snapshot_version\":2}}}";
    accumulator.processEvent(MAPPER.readTree(snapshot2));

    ProviderResponse resp = accumulator.response();
    ModelUsage usage = resp.usage();
    assertEquals(80L, usage.inputTokens());
    assertEquals(40L, usage.outputTokens());
    assertNull(usage.providerTotalTokens(), "total_tokens must be reset to unknown");
    assertEquals(0L, usage.cacheReadTokens(), "cached_tokens must be reset to 0L");
    assertEquals(0L, usage.cacheWriteTokens(), "cache_write_tokens must be reset to 0L");
    assertNull(usage.reasoningTokens(), "reasoning_tokens must be reset to unknown");

    // rawUsageJson 保留快照 2
    JsonNode rawUsage = MAPPER.readTree(resp.rawUsageJson());
    assertEquals(2, rawUsage.path("snapshot_version").asInt(0));
    assertFalse(rawUsage.has("total_tokens"));
    assertFalse(rawUsage.has("input_tokens_details"));
    assertFalse(rawUsage.has("output_tokens_details"));
  }

  /** 意图：验证 native usage 中的厂商自定义扩展元数据在 rawUsageJson 中完整保真。 */
  @Test
  void test_preservesCustomVendorMetadataInRawUsageJson() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hi\"}]}}"));

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_vendor\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5,\"total_tokens\":15,"
            + "\"vendor_extra_id\":\"ext-999\",\"upstream_latency_ms\":123,"
            + "\"extra_details\":{\"region\":\"us-east-1\"}}}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    JsonNode rawUsage = MAPPER.readTree(resp.rawUsageJson());
    assertEquals("ext-999", rawUsage.path("vendor_extra_id").asString(""));
    assertEquals(123, rawUsage.path("upstream_latency_ms").asInt(0));
    assertEquals("us-east-1", rawUsage.path("extra_details").path("region").asString(""));
  }

  /** 整份用量缺失不能伪装成真实零用量。 */
  @Test
  void missingUsageIsRejectedInsteadOfEmptyRawUsage() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hi\"}]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_no_usage\",\"status\":\"completed\"}}"));

    ProviderException error = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
  }

  /** 意图：验证 COMPLETE 终态下工具调用如果参数为空或未闭合，严禁合成 {}，严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeRejectsIncompleteToolCallMissingArguments() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"search\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"search\"}}"));

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30}}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
  }

  /** 意图：验证 COMPLETE 终态下工具调用参数如果格式畸形或非 JSON Object，严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeRejectsMalformedToolCallArguments() throws Exception {
    List<String> badArgs =
        List.of("not_json", "[1, 2, 3]", "12345", "\"scalar_str\"", "{\"unclosed\":");
    for (String badArg : badArgs) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

      accumulator.processEvent(
          MAPPER.readTree(
              "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                  + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"search\"}}"));
      accumulator.processEvent(
          MAPPER.readTree(
              "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":"
                  + MAPPER.writeValueAsString(badArg)
                  + "}"));
      accumulator.processEvent(
          MAPPER.readTree(
              "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\","
                  + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30}}}"));

      ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证 LENGTH 终态下参数畸形的工具调用生成诊断，不进入 toolCalls 或 response blocks。 */
  @Test
  void test_lengthDiagnosesMalformedToolCallArgumentsWithoutToolBlock() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"search\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"item_1\",\"delta\":\"{\\\"query\\\": \\\"par\"}"));

    // 发生截断
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
                + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"},"
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30}}}"));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.LENGTH, resp.stopReason());
    assertTrue(
        resp.toolCalls().isEmpty(), "malformed tool call must not be synthesized into toolCalls");
    assertEquals(1, resp.toolCallDiagnostics().size());
    assertEquals("call_abc", resp.toolCallDiagnostics().get(0).id());
    assertEquals("{\"query\": \"par", resp.toolCallDiagnostics().get(0).partialArguments());
    assertTrue(resp.blocks().isEmpty(), "truncated tool call must not produce a response block");
  }

  /** 意图：验证当模型显式产出合法的空对象 arguments "{}" 时，正常保留在 toolCalls 与原生工具 block 中。 */
  @Test
  void test_retainsValidExplicitEmptyObjectToolCallArguments() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"get_current_time\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":\"{}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_abc\",\"name\":\"get_current_time\",\"arguments\":\"{}\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30}}}"));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals(1, resp.toolCalls().size());
    assertEquals("{}", resp.toolCalls().get(0).argumentsJson());
    ProviderToolCallBlock toolBlock = (ProviderToolCallBlock) resp.blocks().get(0);
    assertEquals("item_1", toolBlock.providerBlockData().itemId());
    assertEquals("function_call", toolBlock.providerBlockData().itemType());
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, toolBlock.providerBlockData().protocol());
  }

  /** 意图：验证 COMPLETE 终态下仅在 terminal output 出现的合法空对象 "{}" 产出 tool call block。 */
  @Test
  void test_completeTerminalOnlyValidEmptyObjectArguments() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_valid\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_term_1\",\"name\":\"get_time\",\"arguments\":\"{}\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals(1, resp.toolCalls().size());
    assertEquals("call_term_1", resp.toolCalls().get(0).id());
    assertEquals("get_time", resp.toolCalls().get(0).name());
    assertEquals("{}", resp.toolCalls().get(0).argumentsJson());

    ProviderToolCallBlock toolBlock = (ProviderToolCallBlock) resp.blocks().get(0);
    assertEquals("function_call", toolBlock.providerBlockData().itemType());
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, toolBlock.providerBlockData().protocol());
  }

  /** 意图：验证 COMPLETE 终态下仅在 terminal output 出现的 tool call 若缺失 arguments 则抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeTerminalOnlyRejectsMissingArguments() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_no_arg\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_term_1\",\"name\":\"get_time\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("incomplete tool call missing arguments", ex.getMessage());
  }

  /** 意图：验证 COMPLETE 终态下仅在 terminal output 出现的 tool call 若 arguments 为非字符串类型则抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeTerminalOnlyRejectsNonTextArguments() throws Exception {
    List<String> nonTextArgs = List.of("{}", "[1, 2]", "123");
    for (String arg : nonTextArgs) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

      String completedEvent =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_non_text\",\"status\":\"completed\","
              + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
              + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_term_1\",\"name\":\"get_time\",\"arguments\":"
              + arg
              + "}]}}";
      accumulator.processEvent(MAPPER.readTree(completedEvent));

      ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
      // 非字符串 arguments 不会写入 buffer，finish 先于 JSON string 检查命中 missing arguments。
      assertEquals("incomplete tool call missing arguments", ex.getMessage());
    }
  }

  /**
   * 意图：验证 COMPLETE 终态下仅在 terminal output 出现的 tool call 若 arguments 为非 Object JSON 抛出
   * INVALID_RESPONSE。
   */
  @Test
  void test_completeTerminalOnlyRejectsNonObjectArguments() throws Exception {
    List<String> nonObjectArgs = List.of("[1, 2, 3]", "12345", "\"scalar_string\"");
    for (String arg : nonObjectArgs) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

      String completedEvent =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_non_obj\",\"status\":\"completed\","
              + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
              + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_term_1\",\"name\":\"get_time\",\"arguments\":"
              + MAPPER.writeValueAsString(arg)
              + "}]}}";
      accumulator.processEvent(MAPPER.readTree(completedEvent));

      ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
      assertEquals("get_time: expected a JSON object at 1:1; not executed.", ex.getMessage());
    }
  }

  /** 意图：验证 COMPLETE 终态下仅在 terminal output 出现的 tool call 若 arguments 格式畸形抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeTerminalOnlyRejectsMalformedArguments() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_bad_json\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_term_1\",\"name\":\"get_time\",\"arguments\":\"{\\\"unclosed\\\":\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertTrue(
        ex.getMessage()
            .matches(
                "get_time: invalid JSON at 1:[1-9][0-9]*; unexpected end of input; not executed\\."));
  }

  /** 没有 terminal output 时也要严格解析 delta 聚合的参数。 */
  @Test
  void diagnosesMalformedArgumentsAccumulatedFromDeltas() {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            """
        {"type":"response.output_item.added","output_index":0,
          "item":{"type":"function_call","id":"item_1","call_id":"call_1","name":"edit"}}
        """));
    for (String delta : List.of("{\"a\":\"<svg width=", "\"240\">\"}")) {
      accumulator.processEvent(
          MAPPER.readTree(
              """
          {"type":"response.function_call_arguments.delta","item_id":"item_1","delta":%s}
          """
                  .formatted(MAPPER.writeValueAsString(delta))));
    }
    accumulator.processEvent(
        MAPPER.readTree(
            """
        {"type":"response.completed","response":{"id":"resp","status":"completed",
          "usage":{"input_tokens":2,"output_tokens":1}}}
        """));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertTrue(
        ex.getMessage()
            .matches("edit: invalid JSON at 1:[1-9][0-9]*; expected ',' or '}'; not executed\\."));
  }

  /** 意图：验证 COMPLETE 终态下仅在 terminal output 出现的 tool call 若缺失 id 抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeTerminalOnlyRejectsMissingId() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_no_id\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"name\":\"get_time\",\"arguments\":\"{}\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("tool call missing id", ex.getMessage());
  }

  /** 意图：验证 COMPLETE 终态下仅在 terminal output 出现的 tool call 若缺失 name 抛出 INVALID_RESPONSE。 */
  @Test
  void test_completeTerminalOnlyRejectsMissingName() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_term_no_name\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_1\",\"arguments\":\"{}\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("tool call missing name", ex.getMessage());
  }

  /** 意图：验证 LENGTH 终态下仅在 terminal output 出现的不完整 tool call 生成诊断且不生成工具 block。 */
  @Test
  void test_lengthTerminalOnlyIncompleteToolCallProducesDiagnosticWithoutToolBlock()
      throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // terminal output 中参数截断
    String incompleteEvent =
        "{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp_term_trunc\",\"status\":\"incomplete\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"},"
            + "\"output\":[{\"type\":\"function_call\",\"call_id\":\"call_term_trunc\",\"name\":\"search\",\"arguments\":\"{\\\"query\\\": \\\"part\"}]}}";
    accumulator.processEvent(MAPPER.readTree(incompleteEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.LENGTH, resp.stopReason());
    assertTrue(
        resp.toolCalls().isEmpty(), "truncated tool call must not be synthesized into toolCalls");
    assertEquals(1, resp.toolCallDiagnostics().size());
    assertEquals("call_term_trunc", resp.toolCallDiagnostics().get(0).id());
    assertEquals("search", resp.toolCallDiagnostics().get(0).name());
    assertEquals("{\"query\": \"part", resp.toolCallDiagnostics().get(0).partialArguments());
    assertTrue(resp.blocks().isEmpty(), "truncated tool call must not produce a response block");
  }

  /** 意图：验证显式 usage: null 作为最新快照清空前一 usage 状态，随后 finish/response 抛出 INVALID_RESPONSE。 */
  @Test
  void test_usageNullSnapshotOverwritesPreviousSnapshotAndClearsUsage() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // 快照 1：包含用量对象
    String snapshot1 =
        "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_snap_null\",\"service_tier\":\"default\","
            + "\"usage\":{\"input_tokens\":100,\"output_tokens\":50,\"total_tokens\":150,"
            + "\"input_tokens_details\":{\"cached_tokens\":30,\"cache_write_tokens\":10},"
            + "\"output_tokens_details\":{\"reasoning_tokens\":20}}}}";
    accumulator.processEvent(MAPPER.readTree(snapshot1));

    // 快照 2：显式 usage: null
    String snapshot2 =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_snap_null\",\"status\":\"completed\","
            + "\"usage\":null}}";
    accumulator.processEvent(MAPPER.readTree(snapshot2));

    ProviderException ex = assertThrows(ProviderException.class, accumulator::response);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertTrue(ex.getMessage().contains("missing complete usage"));
  }

  /** 意图：验证当 terminal response 提供 output 且为空/仅消息时，前序流式有效 tool 被完全清空，终态权威。 */
  @Test
  void test_terminalOutputAuthoritativeOverPreviousStreamToolsEmpty() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // 前序流式事件包含有效工具调用
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_auth_empty\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_old\",\"type\":\"function_call\",\"call_id\":\"call_old\",\"name\":\"old_tool\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_old\",\"arguments\":\"{}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_old\",\"type\":\"function_call\",\"call_id\":\"call_old\",\"name\":\"old_tool\",\"arguments\":\"{}\"}}"));

    // 终态 completed 显式提供 output 数组，但为空（或仅包含 assistant 消息）
    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_auth_empty\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Final text without tools\"}]}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("Final text without tools", resp.text());
    assertTrue(
        resp.toolCalls().isEmpty(),
        "tool call from stream must be purged when terminal output has no tools");
    ProviderTextBlock textBlock = (ProviderTextBlock) resp.blocks().get(0);
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
  }

  /** 意图：验证当 terminal response 提供 output 时，前序流式 tool 被 terminal output 中的 tool 权威替换。 */
  @Test
  void test_terminalOutputAuthoritativeOverPreviousStreamToolsReplaced() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // 前序流式事件包含工具 call_1
    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_auth_rep\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"old_tool\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":\"{}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"old_tool\",\"arguments\":\"{}\"}}"));

    // 终态 completed 显式提供 output 数组，替换为 call_2
    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_auth_rep\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"id\":\"item_2\",\"call_id\":\"call_2\",\"name\":\"new_tool\",\"arguments\":\"{}\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals(1, resp.toolCalls().size());
    assertEquals("call_2", resp.toolCalls().get(0).id());
    assertEquals("new_tool", resp.toolCalls().get(0).name());
    assertEquals("{}", resp.toolCalls().get(0).argumentsJson());

    ProviderToolCallBlock toolBlock = (ProviderToolCallBlock) resp.blocks().get(0);
    assertEquals("item_2", toolBlock.providerBlockData().itemId());
    assertEquals("function_call", toolBlock.providerBlockData().itemType());
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, toolBlock.providerBlockData().protocol());
    assertEquals(
        ProviderType.OPENAI_RESPONSES, toolBlock.providerBlockData().affinity().providerType());
  }

  /** 意图：验证 response 中显式提供非 Array 的 output 字段（如对象、标量或 null）时严格抛出 INVALID_RESPONSE。 */
  @Test
  void test_rejectsNonArrayOutputInResponse() {
    List<String> invalidOutputs =
        List.of("{\"not\":\"an_array\"}", "\"scalar_string\"", "123", "null");
    for (String invalidOutput : invalidOutputs) {
      OpenAiResponsesStreamAccumulator accumulator =
          new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

      String completedEvent =
          "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_bad_output\",\"status\":\"completed\",\"output\":"
              + invalidOutput
              + "}}";
      ProviderException ex =
          assertThrows(
              ProviderException.class,
              () -> accumulator.processEvent(MAPPER.readTree(completedEvent)));
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    }
  }

  /** 意图：验证即使前序流式 buffer 中存在参数值，若 terminal output 中 raw item 缺失 arguments，在 COMPLETE 终态下必须拒绝。 */
  @Test
  void test_completeRejectsTerminalOutputItemMissingArgumentsEvenIfStreamBufferHadValue()
      throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // 前序流式事件包含有效参数增量
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_buf_missing_term\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"calc\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"item_1\",\"delta\":\"{\\\"x\\\": 1}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":\"{\\\"x\\\": 1}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"calc\",\"arguments\":\"{\\\"x\\\": 1}\"}}"));

    // 终态 completed 显式提供 output，但其中的 function_call 缺失 arguments 字段
    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_buf_missing_term\",\"status\":\"completed\","
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
            + "\"output\":[{\"type\":\"function_call\",\"id\":\"item_1\",\"call_id\":\"call_1\",\"name\":\"calc\"}]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    // 根据 terminal output 权威重建原则，该 tool 在 terminal 中缺失 arguments，COMPLETE 必须拒绝
    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("incomplete tool call missing arguments", ex.getMessage());
  }

  /** 意图：验证 terminal response 显式提供 output 数组时，权威替换前序流式草稿文本与思考内容，且不触发重复流式事件。 */
  @Test
  void test_terminalOutputReplacesStreamedTextAndThinkingWithoutDuplicateEvents() throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    // 1. 流式输出草稿文本与思考内容
    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_rep_1\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"Draft stream text\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_text.delta\",\"output_index\":0,\"delta\":\"Draft stream thinking\"}"));

    assertEquals(
        2, emittedEvents.size(), "stream must have emitted 2 deltas during streaming phase");

    // 2. 终态 completed 显式提供权威 output，替换文本与思考内容
    String completedEvent =
        """
        {
          "type": "response.completed",
          "response": {
            "id": "resp_rep_1",
            "status": "completed",
            "output": [
              {
                "type": "reasoning",
                "summary": [
                  {
                    "type": "summary_text",
                    "text": "Authoritative final thinking"
                  }
                ]
              },
              {
                "type": "message",
                "role": "assistant",
                "content": [
                  {
                    "type": "output_text",
                    "text": "Authoritative final answer"
                  }
                ]
              }
            ],
            "usage": {
              "input_tokens": 10,
              "output_tokens": 5
            }
          }
        }
        """;
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    // 验证未发射重复流式事件
    assertEquals(
        2,
        emittedEvents.size(),
        "processing terminal output must not emit duplicate stream events");

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("Authoritative final answer", resp.text());
    assertEquals("Authoritative final thinking", resp.thinking());
    assertFalse(resp.text().contains("Draft"), "draft text must not survive terminal replacement");
    assertFalse(
        resp.thinking().contains("Draft"), "draft thinking must not survive terminal replacement");

    assertEquals(2, resp.blocks().size());
    ProviderThinkingBlock thinkingBlock = (ProviderThinkingBlock) resp.blocks().get(0);
    assertEquals("reasoning", thinkingBlock.providerBlockData().itemType());
    assertEquals("summary_text", thinkingBlock.providerBlockData().contentType());
    ProviderTextBlock textBlock = (ProviderTextBlock) resp.blocks().get(1);
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
  }

  /** 意图：验证 terminal response 显式提供空的 output 数组时，前序流式草稿文本、思考内容、工具调用与 blocks 被完全清空。 */
  @Test
  void test_terminalEmptyOutputClearsStreamedContentAndBlocks() throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    // 1. 流式输出草稿文本、思考内容与工具调用
    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_clear_1\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"Draft text to clear\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_text.delta\",\"output_index\":0,\"delta\":\"Draft thinking to clear\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"search\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":\"{}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"search\",\"arguments\":\"{}\"}}"));

    // 2. 终态 completed 显式提供空 output 数组
    String completedEvent =
        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_clear_1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5},\"output\":[]}}";
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("", resp.text(), "streamed draft text must be cleared by terminal empty output");
    assertEquals(
        "", resp.thinking(), "streamed draft thinking must be cleared by terminal empty output");
    assertTrue(
        resp.toolCalls().isEmpty(), "streamed tool calls must be cleared by terminal empty output");
    assertTrue(
        resp.blocks().isEmpty(), "response blocks must be empty when terminal output is empty");
  }

  /** 意图：验证 terminal response 显式提供仅包含 message 的 output 时，前序流式思考内容被完全清除，终态权威。 */
  @Test
  void test_terminalOutputReplacesStreamedContentAndOmitsThinking() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_omit_th\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"Old draft text\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_text.delta\",\"output_index\":0,\"delta\":\"Old draft thinking\"}"));

    String completedEvent =
        """
        {
          "type": "response.completed",
          "response": {
            "id": "resp_omit_th",
            "status": "completed",
            "usage": {
              "input_tokens": 10,
              "output_tokens": 5
            },
            "output": [
              {
                "type": "message",
                "role": "assistant",
                "content": [
                  {
                    "type": "output_text",
                    "text": "Replacement message only"
                  }
                ]
              }
            ]
          }
        }
        """;
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("Replacement message only", resp.text());
    assertEquals(
        "", resp.thinking(), "streamed thinking must not survive when omitted by terminal output");
    ProviderTextBlock textBlock = (ProviderTextBlock) resp.blocks().get(0);
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
  }

  /**
   * 意图：验证 response.created 携带 output:[] 时，随后通过 output_item 流式接收文本，且 terminal response 省略 output
   * 字段时，最终文本与消息 block 正确保留，不被初始 snapshot 误清。
   */
  @Test
  void test_createdWithEmptyOutputAndStreamedItemDonePreservesBlockWhenTerminalOmitsOutput()
      throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    // 1. response.created 携带初始空 output 数组
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_stream_raw\",\"output\":[]}}"));

    // 2. 流式接收 message item 与 text delta
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"Hello streamed world\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello streamed world\"}]}}"));

    // 3. terminal completed response 省略 output 字段
    String completedEvent =
        """
        {
          "type": "response.completed",
          "response": {
            "id": "resp_stream_raw",
            "status": "completed",
            "usage": {
              "input_tokens": 10,
              "output_tokens": 5,
              "total_tokens": 15
            }
          }
        }
        """;
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("Hello streamed world", resp.text());

    assertEquals(1, resp.blocks().size());
    ProviderTextBlock textBlock = (ProviderTextBlock) resp.blocks().get(0);
    assertEquals("Hello streamed world", textBlock.text());
    assertEquals("msg_1", textBlock.providerBlockData().itemId());
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
  }

  /**
   * 意图：验证 response.created 携带 output:[] 时，随后仅收到纯文本 delta（无 output_item.done），且 terminal completed
   * response 省略 output 字段时，最终文本仍正确保留。
   */
  @Test
  void test_createdWithEmptyOutputAndPureTextDeltasPreservesTextWhenTerminalOmitsOutput()
      throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    // 1. response.created 携带初始空 output 数组
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_pure_delta\",\"output\":[]}}"));

    // 2. 仅接收文本 delta
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"Pure streamed delta\"}"));

    // 3. terminal completed response 省略 output 字段
    String completedEvent =
        """
        {
          "type": "response.completed",
          "response": {
            "id": "resp_pure_delta",
            "status": "completed",
            "usage": {
              "input_tokens": 10,
              "output_tokens": 5,
              "total_tokens": 15
            }
          }
        }
        """;
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals("Pure streamed delta", resp.text());

    assertEquals(1, resp.blocks().size());
    ProviderTextBlock textBlock = (ProviderTextBlock) resp.blocks().get(0);
    assertEquals("Pure streamed delta", textBlock.text());
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
  }

  /** 意图：验证 terminal output 的兼容文本简写在终态结果与原生 blocks 中均被无损保留。 */
  @Test
  void test_terminalTextualMessageAndReasoningContentPreservedInBlocks() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            """
            {
              "type": "response.completed",
              "response": {
                "id": "resp_textual_terminal",
                "usage": {
                  "input_tokens": 10,
                  "output_tokens": 5
                },
                "output": [
                  {"type": "reasoning", "summary": "Condensed reasoning"},
                  {"type": "message", "role": "assistant", "content": "Final answer"}
                ]
              }
            }
            """));

    ProviderResponse response = accumulator.response();
    assertEquals("Final answer", response.text());
    assertEquals("Condensed reasoning", response.thinking());

    assertEquals(2, response.blocks().size());
    ProviderThinkingBlock thinkingBlock = (ProviderThinkingBlock) response.blocks().get(0);
    assertEquals("Condensed reasoning", thinkingBlock.thinking());
    assertEquals("reasoning", thinkingBlock.providerBlockData().itemType());
    assertEquals("summary_text", thinkingBlock.providerBlockData().contentType());
    ProviderTextBlock textBlock = (ProviderTextBlock) response.blocks().get(1);
    assertEquals("Final answer", textBlock.text());
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
  }

  /**
   * 意图：前序 reasoning item 占据 output_index=0 时，其后的 function_call（output_index=1）仍必须以连续工具序号 0 发布
   * ToolCallDelta；若直接透出 output_index，Runtime 会因稀疏序号误判 "final response omits a streamed tool
   * call"，因此这里同时断言最终响应确实产出该工具调用。
   */
  @Test
  void test_nonToolOutputPrecedingFunctionCallKeepsContiguousToolOrdinal() throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_ordinal\"}}"));
    // reasoning item 占用 output_index=0，本身不产生任何工具调用
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"summary_index\":0,\"delta\":\"Need a tool\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"Need a tool\"}]}}"));
    // function_call 位于 output_index=1，但工具序号必须是 0
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":1,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"search\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"item_1\",\"delta\":\"{\\\"query\\\": \\\"paris\\\"}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":\"{\\\"query\\\": \\\"paris\\\"}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":1,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"search\","
                + "\"arguments\":\"{\\\"query\\\": \\\"paris\\\"}\"}}"));

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_ordinal\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30},"
                + "\"output\":["
                + "{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Need a tool\"}]},"
                + "{\"type\":\"function_call\",\"id\":\"item_1\",\"call_id\":\"call_1\",\"name\":\"search\","
                + "\"arguments\":\"{\\\"query\\\": \\\"paris\\\"}\"}"
                + "]}}"));

    // 首条 added 增量与后续 arguments 增量必须共用连续序号 0，绝不透出 output_index=1
    List<ProviderStreamEvent.ToolCallDelta> toolDeltas = toolDeltas(emittedEvents);
    assertEquals(
        List.of(0, 0),
        toolDeltas.stream().map(ProviderStreamEvent.ToolCallDelta::index).toList(),
        "tool call deltas must use the contiguous tool ordinal rather than the Responses output_index");
    assertEquals("call_1", toolDeltas.get(0).id());
    assertEquals("search", toolDeltas.get(0).name());
    assertEquals("{\"query\": \"paris\"}", toolDeltas.get(1).argumentsJson());

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals(1, resp.toolCalls().size(), "final response must contain the streamed tool call");
    assertEquals("call_1", resp.toolCalls().get(0).id());
    assertEquals("search", resp.toolCalls().get(0).name());
    assertEquals("{\"query\": \"paris\"}", resp.toolCalls().get(0).argumentsJson());
  }

  /**
   * 意图：前序 reasoning / message item 抬高 output_index 后，多个 function_call 的工具序号仍必须是连续的 0..N-1，
   * 且顺序与最终响应一致，避免任何空洞导致 Runtime reconcile 失败。
   */
  @Test
  void test_multipleFunctionCallsKeepContiguousOrdinalsAfterNonToolOutputs() throws Exception {
    List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            createRequest(), createDescriptor(), emittedEvents::add);

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_multi_ordinal\"}}"));
    // reasoning 与 message 分别占据 output_index=0 / 1
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"summary_index\":0,\"delta\":\"Plan\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":1,\"content_index\":0,\"delta\":\"Calling tools\"}"));
    // 两个 function_call 位于 output_index=2 / 3，工具序号必须是 0 / 1
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":2,"
                + "\"item\":{\"id\":\"item_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"search\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_1\",\"arguments\":\"{\\\"q\\\":\\\"abc\\\"}\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":3,"
                + "\"item\":{\"id\":\"item_2\",\"type\":\"function_call\",\"call_id\":\"call_2\",\"name\":\"calc\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"item_2\",\"arguments\":\"{\\\"expr\\\":\\\"1+1\\\"}\"}"));

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_multi_ordinal\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"total_tokens\":30},"
                + "\"output\":["
                + "{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Plan\"}]},"
                + "{\"type\":\"message\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"output_text\",\"text\":\"Calling tools\"}]},"
                + "{\"type\":\"function_call\",\"id\":\"item_1\",\"call_id\":\"call_1\",\"name\":\"search\","
                + "\"arguments\":\"{\\\"q\\\":\\\"abc\\\"}\"},"
                + "{\"type\":\"function_call\",\"id\":\"item_2\",\"call_id\":\"call_2\",\"name\":\"calc\","
                + "\"arguments\":\"{\\\"expr\\\":\\\"1+1\\\"}\"}"
                + "]}}"));

    List<ProviderStreamEvent.ToolCallDelta> toolDeltas = toolDeltas(emittedEvents);
    assertEquals(
        List.of(0, 1),
        toolDeltas.stream().map(ProviderStreamEvent.ToolCallDelta::index).toList(),
        "tool call deltas must stay contiguous even when non-tool outputs occupy output_index slots");
    assertEquals("call_1", toolDeltas.get(0).id());
    assertEquals("call_2", toolDeltas.get(1).id());

    ProviderResponse resp = accumulator.response();
    assertEquals(GenerationStopReason.COMPLETE, resp.stopReason());
    assertEquals(2, resp.toolCalls().size());
    assertEquals("call_1", resp.toolCalls().get(0).id());
    assertEquals("call_2", resp.toolCalls().get(1).id());
  }

  /** 提取流式阶段发布的工具调用增量，用于断言工具序号连续性。 */
  private static List<ProviderStreamEvent.ToolCallDelta> toolDeltas(
      List<ProviderStreamEvent> events) {
    List<ProviderStreamEvent.ToolCallDelta> deltas = new ArrayList<>();
    for (ProviderStreamEvent event : events) {
      if (event instanceof ProviderStreamEvent.ToolCallDelta delta) {
        deltas.add(delta);
      }
    }
    return deltas;
  }

  /** 意图：验证当 terminal output 显式包含 encrypted_content 时，终端值优先级高于流式接收的值（Terminal Precedence）。 */
  @Test
  void test_terminalReasoningEncryptedContentTakesPrecedenceOverStreamed() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_prec_1\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_stream\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"s1\"}]}}"));

    // terminal 显式提供不同的 encrypted_content
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_prec_1\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"type\":\"reasoning\",\"id\":\"rs_1\",\"encrypted_content\":\"enc_terminal\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"s1\"}]}]}}"));

    ProviderThinkingBlock thinkingBlock =
        (ProviderThinkingBlock) accumulator.response().blocks().get(0);
    assertEquals("enc_terminal", thinkingBlock.providerBlockData().encryptedContent());
    assertEquals("rs_1", thinkingBlock.providerBlockData().itemId());
    assertEquals("reasoning", thinkingBlock.providerBlockData().itemType());
  }

  /** 意图：验证 terminal output 的 reasoning summary 权威覆盖流式累积的 summary 内容。 */
  @Test
  void test_terminalReasoningSummaryTakesPrecedenceOverStreamed() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_prec_2\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_s\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"stream summary\"}]}}"));

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_prec_2\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"type\":\"reasoning\",\"id\":\"rs_1\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"terminal summary\"}]}]}}"));

    ProviderResponse resp = accumulator.response();
    assertEquals("terminal summary", resp.thinking());
    ProviderThinkingBlock thinkingBlock = (ProviderThinkingBlock) resp.blocks().get(0);
    assertEquals("terminal summary", thinkingBlock.thinking());
    assertEquals("enc_s", thinkingBlock.providerBlockData().encryptedContent());
    assertEquals("rs_1", thinkingBlock.providerBlockData().itemId());
    assertEquals("summary_text", thinkingBlock.providerBlockData().contentType());
  }

  /** 意图：验证当 terminal output 的 reasoning id 与流式不同时判定为冲突，流式项被替换且不继承其 encrypted_content。 */
  @Test
  void test_terminalReasoningIdConflictPurgesStreamedAndDoesNotInherit() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_prec_3\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_stream\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_stream\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"stream summary\"}]}}"));

    // terminal 拥有不同的 ID：rs_terminal
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_prec_3\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"type\":\"reasoning\",\"id\":\"rs_terminal\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"term summary\"}]}]}}"));

    ProviderThinkingBlock thinkingBlock =
        (ProviderThinkingBlock) accumulator.response().blocks().get(0);
    assertEquals("term summary", thinkingBlock.thinking());
    assertEquals("rs_terminal", thinkingBlock.providerBlockData().itemId());
    assertEquals("reasoning", thinkingBlock.providerBlockData().itemType());
    assertNull(thinkingBlock.providerBlockData().encryptedContent());
  }

  /** 意图：验证 terminal output 的 message content 权威覆盖流式 text delta。 */
  @Test
  void test_terminalMessageContentTakesPrecedenceOverStreamedTextDelta() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_prec_5\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"delta\":\"draft delta text\"}"));

    // terminal output 给出权威 final content
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_prec_5\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"authoritative final text\"}]}]}}"));

    ProviderResponse resp = accumulator.response();
    assertEquals("authoritative final text", resp.text());
  }

  /** 意图：验证 terminal output 中的 function_call 缺失 call_id 或 name 时严格拒绝，绝不从流式草稿中继承工具标识字段。 */
  @Test
  void test_terminalToolMissingCallIdOrNameRemainsRejectedEvenIfStreamHadValue() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator1 =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    // 流中给出完整的 tool 增量
    accumulator1.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_fc_missing_1\"}}"));
    accumulator1.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"fc_item_1\",\"type\":\"function_call\",\"call_id\":\"call_orig\",\"name\":\"do_search\"}}"));
    accumulator1.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"fc_item_1\",\"type\":\"function_call\",\"call_id\":\"call_orig\",\"name\":\"do_search\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}}"));

    // 终端 output 缺失 call_id
    accumulator1.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_fc_missing_1\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"type\":\"function_call\",\"name\":\"do_search\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}]}}"));

    ProviderException ex1 = assertThrows(ProviderException.class, accumulator1::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex1.kind());
    assertEquals("tool call missing id", ex1.getMessage());

    OpenAiResponsesStreamAccumulator accumulator2 =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator2.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_fc_missing_2\"}}"));
    accumulator2.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"fc_item_2\",\"type\":\"function_call\",\"call_id\":\"call_orig_2\",\"name\":\"do_search\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}}"));

    // 终端 output 缺失 name
    accumulator2.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_fc_missing_2\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":[{\"type\":\"function_call\",\"id\":\"fc_item_2\",\"call_id\":\"call_orig_2\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}]}}"));

    ProviderException ex2 = assertThrows(ProviderException.class, accumulator2::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex2.kind());
    assertEquals("tool call missing name", ex2.getMessage());
  }

  /**
   * 意图：验证 terminal output 中的未知官方 item（web/file search、code interpreter、image generation、custom tool
   * call 等）作为不透明事实保留在各自的原生 block 中，而不是被静默丢弃；已知类型仍按既有归一化处理。
   */
  @Test
  void test_unknownTerminalOutputItemsArePreservedInBlocks() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_opaque\"}}"));
    String completedEvent =
        """
        {
          "type": "response.completed",
          "response": {
            "id": "resp_opaque",
            "status": "completed",
            "usage": {"input_tokens": 10, "output_tokens": 5, "total_tokens": 15},
            "output": [
              {"type": "web_search_call", "id": "ws_1", "status": "completed",
               "action": {"type": "search", "query": "weather"}},
              {"type": "message", "role": "assistant",
               "content": [{"type": "output_text", "text": "sunny"}]},
              {"type": "image_generation_call", "id": "img_1", "status": "completed",
               "result": "aGVsbG8="},
              {"type": "file_search_call", "id": "fs_1", "queries": ["a"]},
              {"type": "custom_tool_call", "call_id": "ct_1", "name": "my_tool",
               "input": "{\\"k\\":1}"}
            ]
          }
        }
        """;
    accumulator.processEvent(MAPPER.readTree(completedEvent));

    assertEquals("sunny", accumulator.response().text());
    List<?> blocks = accumulator.response().blocks();
    // Ordered native item details stay on their owning assistant blocks.
    assertEquals(5, blocks.size());
    ProviderOpaqueBlock webSearch = (ProviderOpaqueBlock) blocks.get(0);
    assertEquals("web_search_call", webSearch.providerBlockData().itemType());
    assertEquals("ws_1", webSearch.providerBlockData().itemId());
    assertEquals(
        "weather",
        webSearch
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("action")
            .path("query")
            .asString(""));
    ProviderTextBlock text = (ProviderTextBlock) blocks.get(1);
    assertEquals("sunny", text.text());
    assertEquals("message", text.providerBlockData().itemType());
    ProviderOpaqueBlock imageGeneration = (ProviderOpaqueBlock) blocks.get(2);
    assertEquals("image_generation_call", imageGeneration.providerBlockData().itemType());
    assertEquals(
        "aGVsbG8=",
        imageGeneration
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("result")
            .asString(""));
    ProviderOpaqueBlock fileSearch = (ProviderOpaqueBlock) blocks.get(3);
    assertEquals("file_search_call", fileSearch.providerBlockData().itemType());
    assertEquals(
        "a",
        fileSearch
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("queries")
            .get(0)
            .asString(""));
    ProviderOpaqueBlock customTool = (ProviderOpaqueBlock) blocks.get(4);
    assertEquals("custom_tool_call", customTool.providerBlockData().itemType());
    assertEquals(
        "ct_1",
        customTool.providerBlockData().nativeFields().path("item").path("call_id").asString(""));
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, webSearch.providerBlockData().protocol());
  }

  /** 意图：验证仅通过流式 output_item.done 到达的未知 item 同样保留为原生 block；缺少非空白 string type 的碎片 不进入 blocks。 */
  @Test
  void test_streamedUnknownItemsBecomeBlocksButTypeLessFragmentsDoNot() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_stream_opaque\",\"output\":[]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"type\":\"code_interpreter_call\",\"id\":\"ci_1\",\"status\":\"completed\",\"code\":\"1+1\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"id\":\"fragment_1\"}}"));
    // terminal 省略 output：流式已冻结的 item 仍然有效
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_stream_opaque\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2}}}"));

    ProviderResponse response = accumulator.response();
    assertEquals(1, response.blocks().size());
    ProviderOpaqueBlock codeInterpreter = (ProviderOpaqueBlock) response.blocks().get(0);
    assertEquals("code_interpreter_call", codeInterpreter.providerBlockData().itemType());
    assertEquals("ci_1", codeInterpreter.providerBlockData().itemId());
    assertEquals(
        "completed",
        codeInterpreter
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("status")
            .asString(""));
    assertEquals(
        "1+1",
        codeInterpreter.providerBlockData().nativeFields().path("item").path("code").asString(""));
    assertEquals(
        ProviderReplayFormat.OPENAI_RESPONSES, codeInterpreter.providerBlockData().protocol());
  }

  /**
   * 意图：验证未知 item 的 added/done 槽位语义 —— added 先建立事实，done 覆盖同一 output_index 的槽位（不重复、不丢失）， 未收到 done 的
   * added item 仍然保留。
   */
  @Test
  void test_unknownItemAddedSlotsAreOverriddenByDoneWithoutDuplication() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_slots\",\"output\":[]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"in_progress\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":1,"
                + "\"item\":{\"type\":\"image_generation_call\",\"id\":\"img_1\",\"status\":\"in_progress\"}}"));
    // done 提供该 item 的完整事实，必须覆盖 added 占用的槽位而不是追加第二条
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"completed\","
                + "\"action\":{\"type\":\"search\",\"query\":\"weather\"}}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_slots\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2}}}"));

    ProviderResponse response = accumulator.response();
    assertEquals(2, response.blocks().size());
    ProviderOpaqueBlock completedSearch = (ProviderOpaqueBlock) response.blocks().get(0);
    assertEquals("web_search_call", completedSearch.providerBlockData().itemType());
    assertEquals("ws_1", completedSearch.providerBlockData().itemId());
    assertEquals(
        "completed",
        completedSearch
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("status")
            .asString(""));
    assertEquals(
        "weather",
        completedSearch
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("action")
            .path("query")
            .asString(""));
    ProviderOpaqueBlock addedImage = (ProviderOpaqueBlock) response.blocks().get(1);
    assertEquals("image_generation_call", addedImage.providerBlockData().itemType());
    assertEquals("img_1", addedImage.providerBlockData().itemId());
    assertEquals(
        "in_progress",
        addedImage.providerBlockData().nativeFields().path("item").path("status").asString(""));
  }

  /** 意图：验证已知 message 的空 added 事件不覆盖流式 delta，terminal 省略 output 时最终 response 保留文本 block。 */
  @Test
  void test_knownMessageAddedWithoutDoneKeepsStreamedTextBlock() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});

    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_msg_added\",\"output\":[]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"type\":\"message\",\"id\":\"msg_1\",\"role\":\"assistant\",\"content\":[]}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"streamed\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_msg_added\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2}}}"));

    ProviderResponse response = accumulator.response();
    assertEquals("streamed", response.text());
    assertEquals(1, response.blocks().size());
    ProviderTextBlock textBlock = (ProviderTextBlock) response.blocks().get(0);
    assertEquals("streamed", textBlock.text());
    assertEquals("message", textBlock.providerBlockData().itemType());
    assertEquals("output_text", textBlock.providerBlockData().contentType());
    assertNull(textBlock.providerBlockData().itemId());
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, textBlock.providerBlockData().protocol());
    assertEquals(
        ProviderType.OPENAI_RESPONSES, textBlock.providerBlockData().affinity().providerType());
  }

  @Test
  void missingCompleteUsageThrowsInvalidResponseOnFinish() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_no_usage\",\"status\":\"completed\"}}"));
    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertTrue(ex.getMessage().contains("missing complete usage"));
  }

  @Test
  void realZeroTokensCompletesSuccessfully() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_zero\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":0,\"output_tokens\":0,\"total_tokens\":0}}}"));
    ProviderCompletion completion = accumulator.finish();
    assertEquals(0L, completion.response().usage().inputTokens());
    assertEquals(0L, completion.response().usage().outputTokens());
    assertEquals(0L, completion.response().usage().providerTotalTokens());
  }

  /** 2026-10-24 xAI 代表的真实 usage 数字；终止帧是合成外壳，不是完整原始响应。 */
  @Test
  void xaiObservedUsageUsesResponseOutputAndSeparatesCache() throws Exception {
    JsonNode usage =
        MAPPER
            .readTree(
                OpenAiResponsesStreamAccumulatorTest.class.getResourceAsStream(
                    "xai-responses-usage-2026-10-24.json"))
            .path("usage");
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), event -> {});
    ObjectNode event = MAPPER.createObjectNode();
    event.put("type", "response.completed");
    ObjectNode response = event.putObject("response");
    response.put("id", "synthetic-terminal");
    response.put("status", "completed");
    response.set("usage", usage);
    accumulator.processEvent(event);
    ModelUsage parsed = accumulator.finish().response().usage();
    assertEquals(111L, parsed.inputTokens());
    assertEquals(1152L, parsed.cacheReadTokens());
    assertEquals(74L, parsed.outputTokens());
    assertEquals(73L, parsed.reasoningTokens());
    assertEquals(1337L, parsed.providerTotalTokens());
    JsonNode raw = MAPPER.readTree(accumulator.finish().response().rawUsageJson());
    assertEquals(74L, raw.path("output_tokens").asLong(0L));
    assertEquals(81L, raw.path("context_details").path("output_tokens").asLong(0L));
  }

  @Test
  void nullableTotalAndReasoningTokens() throws Exception {
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(createRequest(), createDescriptor(), e -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_null_total\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":40,\"output_tokens\":30,"
                + "\"output_tokens_details\":{\"reasoning_tokens\":12}}}}"));
    ProviderCompletion completion = accumulator.finish();
    assertEquals(40L, completion.response().usage().inputTokens());
    assertEquals(30L, completion.response().usage().outputTokens());
    assertNull(completion.response().usage().providerTotalTokens());
    assertEquals(12L, completion.response().usage().reasoningTokens());
  }
}
