package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRedactedThinkingBlock;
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

/** AnthropicStreamAccumulator 的纯状态机与终态解析测试。 */
class AnthropicStreamAccumulatorTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private final List<ProviderStreamEvent> emittedEvents = new ArrayList<>();
  private final ProviderStreamHandler recordingHandler =
      new ProviderStreamHandler() {
        @Override
        public void onEvent(ProviderStreamEvent event) {
          emittedEvents.add(event);
        }

        @Override
        public void onComplete(ProviderCompletion completion) {}

        @Override
        public void onError(ProviderException error) {}
      };

  private ProviderStreamBridge bridge;
  private ProviderDescriptor descriptor;
  private ProviderRequest request;

  @BeforeEach
  void setUp() {
    emittedEvents.clear();
    bridge = new ProviderStreamBridge(recordingHandler);
    descriptor =
        new ProviderDescriptor(
            "test-anthropic",
            ProviderType.ANTHROPIC,
            "https://api.anthropic.com/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741002L,
            "claude-3-5-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false);
    ModelVariant variant = new ModelVariant("default", null, PromptCacheRetention.NONE, null);
    request =
        new ProviderRequest(
            model,
            variant,
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("hi")))),
            List.of(),
            ProviderCacheControl.none());
  }

  @Test
  void ignoresEventsAfterBridgeTerminalAndRejectsNonStringStopReason() {
    AnthropicStreamAccumulator closedAccumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    bridge.emitError(new ProviderException(ProviderErrorKind.TRANSIENT, "closed"));
    closedAccumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}");
    assertTrue(emittedEvents.isEmpty());

    AnthropicStreamAccumulator malformedAccumulator =
        new AnthropicStreamAccumulator(
            request, descriptor, new ProviderStreamBridge(recordingHandler));
    malformedAccumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}");
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                malformedAccumulator.handleEvent(
                    "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":1}}"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    assertTrue(error.getMessage().contains("stop_reason must be string"));
  }

  @Test
  void missingUsageIsNotAZeroTokenRequest() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"missing\"}}");
    accumulator.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderException error = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    assertTrue(error.getMessage().contains("Anthropic Messages model"));
  }

  @Test
  void logsInputTransformationsWithResponseIdAndWarnsOnPrefixBindingMismatch() {
    Logger logger = (Logger) LoggerFactory.getLogger(AnthropicStreamAccumulator.class);
    Level previousLevel = logger.getLevel();
    List<ILoggingEvent> events = new ArrayList<>();
    AppenderBase<ILoggingEvent> appender =
        new AppenderBase<>() {
          @Override
          protected void append(ILoggingEvent event) {
            events.add(event);
          }
        };
    appender.setContext(logger.getLoggerContext());
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.INFO);
    try {
      AnthropicStreamAccumulator accumulator =
          new AnthropicStreamAccumulator(request, descriptor, bridge);
      accumulator.handleEvent(
          "message_start",
          "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_transform\","
              + "\"input_transformations\":["
              + "{\"type\":\"drop_block\",\"path\":[\"messages\",0],\"reason\":\"prefix_binding_mismatch\"},"
              + "{\"type\":\"rewrite\",\"path\":[\"system\"],\"reason\":\"other\"}]}}");

      assertEquals(2, events.size());
      assertEquals(Level.WARN, events.get(0).getLevel());
      assertTrue(events.get(0).getFormattedMessage().contains("responseId=msg_transform"));
      assertTrue(events.get(0).getFormattedMessage().contains("type=drop_block"));
      assertTrue(events.get(0).getFormattedMessage().contains("reason=prefix_binding_mismatch"));
      assertEquals(Level.INFO, events.get(1).getLevel());
      assertTrue(events.get(1).getFormattedMessage().contains("path=[\"system\"]"));
    } finally {
      logger.detachAppender(appender);
      logger.setLevel(previousLevel);
      appender.stop();
    }
  }

  @Test
  void zeroUsageAndLastThinkingSnapshotRemainDistinctFromUnknown() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"zero\",\"usage\":{\"input_tokens\":0,\"output_tokens\":0}}}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{},\"usage\":{\"output_tokens\":3,\"output_tokens_details\":{\"thinking_tokens\":2}}}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":0,"
            + "\"output_tokens_details\":{\"thinking_tokens\":0}}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderResponse response = accumulator.finish().response();
    assertEquals(0L, response.usage().inputTokens());
    assertEquals(0L, response.usage().outputTokens());
    assertEquals(0L, response.usage().reasoningTokens());
    assertNull(response.usage().providerTotalTokens());
  }

  @Test
  void handlesCompleteTurnWithThinkingTextToolAndUsage() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    // message_start
    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"usage\":{\"input_tokens\":10,\"cache_read_input_tokens\":5,\"cache_creation_input_tokens\":20,\"cache_creation\":{\"ephemeral_5m\":12,\"ephemeral_1h\":8}}}}");

    // Block 0: thinking
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"Let me \"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"think.\"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig_xyz\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    // Block 1: text
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"Answer \"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"content\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}");

    // Block 2: tool_use
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_abc\",\"name\":\"calc\"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"x\\\": \"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"42}\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":2}");

    // message_delta
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":25,\"output_tokens_details\":{\"thinking_tokens\":7}}}");

    // message_stop
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertNotNull(completion);

    ProviderResponse response = completion.response();
    assertEquals("Answer content", response.text());
    assertEquals("Let me think.", response.thinking());
    assertEquals(GenerationStopReason.COMPLETE, response.stopReason());
    assertEquals("msg_1", response.requestId());

    // usage
    assertEquals(10, response.usage().inputTokens());
    assertEquals(25, response.usage().outputTokens());
    assertEquals(7L, response.usage().reasoningTokens());
    assertNull(response.usage().providerTotalTokens());
    assertEquals(5, response.usage().cacheReadTokens());
    assertEquals(20, response.usage().cacheWriteTokens());
    assertEquals(12, response.usage().cacheWriteByTtl().get(300L));
    assertEquals(8, response.usage().cacheWriteByTtl().get(3600L));

    // tool calls
    assertEquals(1, response.toolCalls().size());
    assertEquals("call_abc", response.toolCalls().get(0).id());
    assertEquals("calc", response.toolCalls().get(0).name());
    assertEquals("{\"x\": 42}", response.toolCalls().get(0).argumentsJson());
    assertTrue(response.toolCallDiagnostics().isEmpty());

    // 回放元数据按原始 block 顺序随各自的语义字段保存。
    List<ProviderContentBlock> responseBlocks = response.blocks();
    assertEquals(3, responseBlocks.size());
    ProviderThinkingBlock thinkingBlock = (ProviderThinkingBlock) responseBlocks.get(0);
    ProviderTextBlock textBlock = (ProviderTextBlock) responseBlocks.get(1);
    ProviderToolCallBlock toolCallBlock = (ProviderToolCallBlock) responseBlocks.get(2);
    assertNotNull(thinkingBlock.providerBlockData());
    assertNotNull(textBlock.providerBlockData());
    assertNotNull(toolCallBlock.providerBlockData());
    assertEquals("Let me think.", thinkingBlock.thinking());
    assertEquals("sig_xyz", thinkingBlock.providerBlockData().signature());
    assertEquals("Answer content", textBlock.text());
    assertEquals("call_abc", toolCallBlock.toolCall().id());
    assertEquals("calc", toolCallBlock.toolCall().name());
    assertEquals(
        42,
        new ObjectMapper().readTree(toolCallBlock.toolCall().argumentsJson()).path("x").asInt());

    // 校验 emitted events 顺序与内容
    assertEquals(7, emittedEvents.size());
    assertTrue(
        emittedEvents.get(0) instanceof ProviderStreamEvent.ThinkingDelta td
            && td.text().equals("Let me "));
    assertTrue(
        emittedEvents.get(1) instanceof ProviderStreamEvent.ThinkingDelta td
            && td.text().equals("think."));
    assertTrue(
        emittedEvents.get(2) instanceof ProviderStreamEvent.TextDelta td
            && td.text().equals("Answer "));
    assertTrue(
        emittedEvents.get(3) instanceof ProviderStreamEvent.TextDelta td
            && td.text().equals("content"));
    assertTrue(
        emittedEvents.get(4) instanceof ProviderStreamEvent.ToolCallDelta tc
            && tc.id().equals("call_abc"));
    assertTrue(
        emittedEvents.get(5) instanceof ProviderStreamEvent.ToolCallDelta tc
            && tc.argumentsJson().equals("{\"x\": "));
    assertTrue(
        emittedEvents.get(6) instanceof ProviderStreamEvent.ToolCallDelta tc
            && tc.argumentsJson().equals("42}"));
  }

  @Test
  void handlesLengthTruncationWithToolCallDiagnostic() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"usage\":{\"input_tokens\":5}}}");

    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_trunc\",\"name\":\"weather\"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"city\\\": \\\"New\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":10}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    ProviderResponse response = completion.response();

    assertEquals(GenerationStopReason.LENGTH, response.stopReason());
    assertTrue(response.toolCalls().isEmpty());
    assertEquals(1, response.toolCallDiagnostics().size());
    assertEquals(0, response.toolCallDiagnostics().get(0).callIndex());
    assertEquals("call_trunc", response.toolCallDiagnostics().get(0).id());
    assertEquals("{\"city\": \"New", response.toolCallDiagnostics().get(0).partialArguments());

    assertTrue(completion.response().blocks().isEmpty());
  }

  @Test
  void throwsInvalidResponseOnIncompleteToolArgumentsUnderCompleteStopReason() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_3\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"n1\"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{invalid\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
    accumulator.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertTrue(
        ex.getMessage()
            .matches(
                "n1: invalid JSON at 1:[1-9][0-9]*; expected a quoted object key; not executed\\."));
  }

  @Test
  void throwsInvalidResponseOnCacheBreakdownMismatch() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    // 总数 20，但 5m + 1h = 10 + 5 = 15 != 20
    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0,\"cache_creation_input_tokens\":20,\"cache_creation\":{\"ephemeral_5m\":10,\"ephemeral_1h\":5}}}}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("cache_creation tokens breakdown mismatch", ex.getMessage());
  }

  /** 测试意图：usage 提供的 service_tier 归一化到 ProviderResponse.serviceTier，后续快照覆盖先前档位。 */
  @Test
  void parsesServiceTierAcrossSnapshots() throws Exception {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_usage\",\"usage\":{\"input_tokens\":10,\"service_tier\":\"standard\",\"server_tool_use\":{\"web_search_requests\":3},\"future_counter\":7}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"ok\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
    // 增量快照按顶层字段合并：service_tier 被覆盖，未知字段继续保留
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5,\"service_tier\":\"priority\"}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderResponse response = accumulator.finish().response();
    assertEquals("priority", response.serviceTier());
    assertEquals(10, response.usage().inputTokens());
    assertEquals(5, response.usage().outputTokens());
  }

  /** 测试意图：usage.service_tier 类型非法时显式失败，而不是静默忽略未知形态。 */
  @Test
  void rejectsNonTextualServiceTier() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    ProviderException ex =
        assertThrows(
            ProviderException.class,
            () ->
                accumulator.handleEvent(
                    "message_start",
                    "{\"type\":\"message_start\",\"message\":{\"usage\":{\"service_tier\":1}}}"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("usage service_tier must be a non-blank string", ex.getMessage());
  }

  @Test
  void ignoresPingAndDoneAndFutureUnknownEvents() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent("ping", "{}");
    accumulator.handleEvent("future_unknown_event", "{\"data\":123}");
    accumulator.handleEvent(null, "[DONE]");

    // 仍然保持未启动状态，正常接收 message_start
    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(GenerationStopReason.COMPLETE, completion.response().stopReason());
  }

  @Test
  void handlesSseErrorEventByMappingAndThrowing() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    ProviderException ex =
        assertThrows(
            ProviderException.class,
            () ->
                accumulator.handleEvent(
                    "error",
                    "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"code\":\"fake-provider-code\",\"request_id\":\"fake-request-id\",\"cf_ray\":\"fake-cf-ray\",\"message\":\"fake_key_err\"}}"));

    assertEquals(ProviderErrorKind.AUTHENTICATION, ex.kind());
    assertEquals(AnthropicErrorMapper.MSG_AUTH, ex.getMessage());
    assertFalse(ex.getMessage().contains("authentication_error"));
    assertFalse(ex.getMessage().contains("fake_key_err"));
    assertFalse(ex.getMessage().contains("fake-provider-code"));
    assertFalse(ex.getMessage().contains("fake-request-id"));
    assertFalse(ex.getMessage().contains("fake-cf-ray"));
  }

  @Test
  void throwsInvalidResponseOnUnexpectedEofBeforeMessageStop() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");
    // 未收到 message_stop 提前调用 finish
    ProviderException ex = assertThrows(ProviderException.class, accumulator::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());

    AnthropicStreamAccumulator missingStop =
        new AnthropicStreamAccumulator(
            request, descriptor, new ProviderStreamBridge(recordingHandler));
    missingStop.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}");
    missingStop.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    ProviderException incomplete = assertThrows(ProviderException.class, missingStop::finish);
    assertTrue(incomplete.getMessage().contains("ended unexpectedly"));
  }

  @Test
  void handlesRedactedThinkingAndSignatureDeltaInOrderedBlocks() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");

    // block 0: redacted_thinking
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"redacted_thinking\",\"data\":\"redacted-data\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    // block 1: thinking with signature delta
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"some thought\"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-part-1\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}");

    // message_delta with end_turn
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(GenerationStopReason.COMPLETE, completion.response().stopReason());

    List<ProviderContentBlock> blocks = completion.response().blocks();
    assertEquals(2, blocks.size());
    ProviderRedactedThinkingBlock redacted =
        assertInstanceOf(ProviderRedactedThinkingBlock.class, blocks.get(0));
    assertEquals("redacted-data", redacted.data());
    ProviderThinkingBlock thinking = assertInstanceOf(ProviderThinkingBlock.class, blocks.get(1));
    assertEquals("some thought", thinking.thinking());
    assertEquals("sig-part-1", thinking.providerBlockData().signature());
  }

  @Test
  void refusalYieldsFilteredStopReasonAndEmptyBlocks() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"refused\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(GenerationStopReason.FILTERED, completion.response().stopReason());
    assertEquals(1, completion.response().blocks().size());
    ProviderTextBlock refused =
        assertInstanceOf(ProviderTextBlock.class, completion.response().blocks().getFirst());
    assertEquals("refused", refused.text());
  }

  @Test
  void acceptsMonotonicNonConsecutiveIndicesAndRejectsDuplicatesOrOutOfOrder() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");

    // 允许单调非连续：0 -> 2 -> 5
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"a\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"text\",\"text\":\"b\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":2}");

    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":5,\"content_block\":{\"type\":\"text\",\"text\":\"c\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":5}");

    // 重复 index 5 拒绝
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_start",
                "{\"type\":\"content_block_start\",\"index\":5,\"content_block\":{\"type\":\"text\",\"text\":\"d\"}}"));

    // 倒退 index 3 拒绝
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_start",
                "{\"type\":\"content_block_start\",\"index\":3,\"content_block\":{\"type\":\"text\",\"text\":\"d\"}}"));
  }

  @Test
  void handlesToolInitialInputPlaceholderAndTerminalGapCompletion() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");

    // 初始提供占位符 {}
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_placeholder\",\"name\":\"no_args\",\"input\":{}}}");
    // 未收到任何 delta，直接 stop
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(1, completion.response().toolCalls().size());
    assertEquals("{}", completion.response().toolCalls().get(0).argumentsJson());
    assertInstanceOf(ProviderToolCallBlock.class, completion.response().blocks().get(0));
  }

  @Test
  void handlesLengthTruncationWithoutAnyToolArgumentsDoesNotFabricateEmptyObject() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");

    // 无 input 且无任何 delta 到达
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_no_args\",\"name\":\"fetch\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertTrue(completion.response().toolCalls().isEmpty());
    assertEquals(1, completion.response().toolCallDiagnostics().size());
    assertEquals("", completion.response().toolCallDiagnostics().get(0).partialArguments());
    assertTrue(completion.response().blocks().isEmpty());
  }

  @Test
  void rejectsDeltaWhenToolArgumentsAlreadyFinalized() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");

    // 初始提供完整 input（非空对象）
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_full\",\"name\":\"fetch\",\"input\":{\"key\":\"val\"}}}");

    // 尝试追加 delta -> 必须拒绝
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"extra\"}}"));
  }

  @Test
  void rejectsActiveBlocksAndAppliesMultipleCumulativeMessageDeltas() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":25,\"output_tokens\":1}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"hello\"}}");

    // active block 存在时发送 message_delta -> 拒绝
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}"));

    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{},\"usage\":{\"input_tokens\":30,\"output_tokens\":10}}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":15}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(30, completion.response().usage().inputTokens());
    assertEquals(15, completion.response().usage().outputTokens());
  }

  @Test
  void filteredStopReasonClearsToolsAndDiagnosticsWithoutThrowing() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_refused\",\"name\":\"dangerous_op\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(GenerationStopReason.FILTERED, completion.response().stopReason());
    assertTrue(completion.response().toolCalls().isEmpty());
    assertTrue(completion.response().toolCallDiagnostics().isEmpty());
    assertTrue(completion.response().blocks().isEmpty());
  }

  @Test
  void rejectsPayloadWithDuplicateKeysUnderStrictJsonFeatures() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    // 重复 key
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "message_start",
                "{\"type\":\"message_start\",\"type\":\"message_start\",\"message\":{\"usage\":{}}}"));
  }

  @Test
  void rejectsNullOrNonObjectUsageValues() {
    assertInvalidResponse(
        "usage must be an object",
        () ->
            newAccumulator()
                .handleEvent(
                    "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":null}}"));
    assertInvalidResponse(
        "usage input_tokens must be an integer",
        () ->
            newAccumulator()
                .handleEvent(
                    "message_start",
                    "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":null}}}"));

    AnthropicStreamAccumulator accumulator = startedAccumulator();
    assertInvalidResponse(
        "usage must be an object",
        () ->
            accumulator.handleEvent(
                "message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":[]}"));
  }

  @Test
  void rejectsMessageDeltaWithoutObjectDelta() {
    AnthropicStreamAccumulator accumulator = startedAccumulator();
    assertInvalidResponse(
        "message_delta missing delta object",
        () ->
            accumulator.handleEvent(
                "message_delta", "{\"type\":\"message_delta\",\"delta\":null}"));
  }

  @Test
  void rejectsDeltaWithoutMessageStart() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hi\"}}"));
  }

  @Test
  void handlesThinkingWithoutSignature() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":5}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"some thought\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals("some thought", completion.response().thinking());
    assertInstanceOf(ProviderThinkingBlock.class, completion.response().blocks().get(0));
    assertEquals(1, completion.response().blocks().size());
  }

  @Test
  void rejectsBlankTypeAndMissingNullOrBlankRedactedData() {
    for (String block :
        List.of(
            "{\"type\":\" \"}",
            "{\"type\":\"redacted_thinking\"}",
            "{\"type\":\"redacted_thinking\",\"data\":null}",
            "{\"type\":\"redacted_thinking\",\"data\":\" \"}")) {
      var accumulator = new AnthropicStreamAccumulator(request, descriptor, bridge);
      accumulator.handleEvent(
          "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");
      var error =
          assertThrows(
              ProviderException.class,
              () ->
                  accumulator.handleEvent(
                      "content_block_start",
                      "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":"
                          + block
                          + "}"));
      assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    }
  }

  @Test
  void rejectsDeltaWithMissingDeltaObjectOrMismatchedType() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");

    // missing delta object
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0}"));

    // mismatched delta type for text block
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"t\"}}"));

    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    // delta on stopped block
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"t\"}}"));

    // duplicate stop on stopped block
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"));

    // delta on non-existent block
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":99,\"delta\":{\"type\":\"text_delta\",\"text\":\"t\"}}"));
  }

  @Test
  void rejectsMismatchedDeltaTypesForThinkingAndToolUse() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}");

    // mismatched delta for thinking
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"unknown_delta\"}}"));

    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_1\",\"name\":\"fn\"}}");

    // mismatched delta for tool_use
    assertThrows(
        ProviderException.class,
        () ->
            accumulator.handleEvent(
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"bad\"}}"));
  }

  @Test
  void rejectsMessageStopWithoutStopReason() {
    AnthropicStreamAccumulator accumulator = startedAccumulator();
    assertInvalidResponse(
        "message_stop received without stop reason",
        () -> accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}"));
  }

  @Test
  void rejectsMessageStopWithActiveBlock() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");
    accumulator.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"unclosed\"}}");

    assertInvalidResponse(
        "message_stop received while content block still active",
        () -> accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}"));
  }

  @Test
  void handlesFlatCacheCreationBreakdownFields() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        """
        {
          "type": "message_start",
          "message": {
            "usage": {
              "input_tokens": 100,
              "cache_creation_input_tokens": 30,
              "cache_creation_ephemeral_5m_input_tokens": 20,
              "cache_creation_ephemeral_1h_input_tokens": 10
            }
          }
        }
        """);
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":10}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(30, completion.response().usage().cacheWriteTokens());
    assertEquals(20, completion.response().usage().cacheWriteByTtl().get(300L));
    assertEquals(10, completion.response().usage().cacheWriteByTtl().get(3600L));
    assertNull(completion.response().usage().providerTotalTokens());
  }

  @Test
  void rejectsInvalidLifecycleStatesAndMalformedPayloads() {
    // 每个断言使用独立状态机并检查精确错误，避免前一条畸形 block 污染 index 后误命中其他分支。
    assertInvalidResponse(
        "failed to parse SSE event JSON payload",
        () -> newAccumulator().handleEvent("message_start", "not a json"));
    assertInvalidResponse(
        "SSE event data is not a JSON object",
        () -> newAccumulator().handleEvent("message_start", "[]"));
    assertInvalidResponse(
        "mismatched SSE event type",
        () ->
            newAccumulator()
                .handleEvent("message_start", "{\"type\":\"message_delta\",\"message\":{}}"));
    assertInvalidResponse(
        "message_start missing message object",
        () -> newAccumulator().handleEvent("message_start", "{\"type\":\"message_start\"}"));
    assertInvalidResponse(
        "invalid message id",
        () ->
            newAccumulator()
                .handleEvent(
                    "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":1}}"));

    AnthropicStreamAccumulator started = startedAccumulator();
    assertInvalidResponse(
        "unexpected message_start event state",
        () -> started.handleEvent("message_start", "{\"type\":\"message_start\",\"message\":{}}"));

    assertInvalidResponse(
        "invalid content_block_start index",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":\"0\",\"content_block\":{\"type\":\"text\"}}"));
    assertInvalidResponse(
        "content_block_start missing content_block object",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start", "{\"type\":\"content_block_start\",\"index\":0}"));
    assertInvalidResponse(
        "content_block missing type",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{}}"));
    assertInvalidResponse(
        "text content_block text must be string",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":1}}"));
    assertInvalidResponse(
        "thinking content_block thinking must be string",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":1}}"));
    assertInvalidResponse(
        "redacted_thinking data must be a non-blank string",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"redacted_thinking\",\"data\":1}}"));
    assertInvalidResponse(
        "tool_use content_block missing valid id or name",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"name\":\"calc\"}}"));
    assertInvalidResponse(
        "tool_use content_block missing valid id or name",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\" \",\"name\":\"calc\"}}"));
    assertInvalidResponse(
        "tool_use input must be a JSON object",
        () ->
            startedAccumulator()
                .handleEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"id1\",\"name\":\"calc\",\"input\":[]}}"));
  }

  @Test
  void handlesToolInitialInputPlaceholderFollowedByJsonDeltas() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}");

    // 初始提供占位符 {}
    accumulator.handleEvent(
        "content_block_start",
        "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"calc\",\"input\":{}}}");

    // 随后收到两个 json delta
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"a\\\": \"}}");
    accumulator.handleEvent(
        "content_block_delta",
        "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"1}\"}}");
    accumulator.handleEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");

    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(1, completion.response().toolCalls().size());
    assertEquals("{\"a\": 1}", completion.response().toolCalls().get(0).argumentsJson());

    // 断言 delta 序列：第 1 个 ToolCallDelta 不含 "{}"
    assertEquals(3, emittedEvents.size());
    ProviderStreamEvent.ToolCallDelta d0 = (ProviderStreamEvent.ToolCallDelta) emittedEvents.get(0);
    assertEquals(0, d0.index());
    assertEquals("c1", d0.id());
    assertEquals("calc", d0.name());
    assertNull(d0.argumentsJson());

    ProviderStreamEvent.ToolCallDelta d1 = (ProviderStreamEvent.ToolCallDelta) emittedEvents.get(1);
    assertEquals(0, d1.index());
    assertEquals("{\"a\": ", d1.argumentsJson());

    ProviderStreamEvent.ToolCallDelta d2 = (ProviderStreamEvent.ToolCallDelta) emittedEvents.get(2);
    assertEquals(0, d2.index());
    assertEquals("1}", d2.argumentsJson());
  }

  @Test
  void rejectsConflictingCacheBreakdownAliases() {
    // 1. nested 内部别名冲突 (10 vs 12)
    AnthropicStreamAccumulator acc1 = new AnthropicStreamAccumulator(request, descriptor, bridge);
    assertThrows(
        ProviderException.class,
        () ->
            acc1.handleEvent(
                "message_start",
                """
                {
                  "type": "message_start",
                  "message": {
                    "usage": {
                      "cache_creation_input_tokens": 10,
                      "cache_creation": {
                        "ephemeral_5m_input_tokens": 10,
                        "ephemeral_5m": 12
                      }
                    }
                  }
                }
                """));

    // 2. nested 与 flat 别名冲突 (10 vs 15)
    AnthropicStreamAccumulator acc2 = new AnthropicStreamAccumulator(request, descriptor, bridge);
    assertThrows(
        ProviderException.class,
        () ->
            acc2.handleEvent(
                "message_start",
                """
                {
                  "type": "message_start",
                  "message": {
                    "usage": {
                      "cache_creation_input_tokens": 10,
                      "cache_creation_ephemeral_5m_input_tokens": 15,
                      "cache_creation": {
                        "ephemeral_5m": 10
                      }
                    }
                  }
                }
                """));
  }

  @Test
  void acceptsConsistentSameValueCacheBreakdownAliases() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    // 多个别名同时出现但值完全一致（均为 10）
    accumulator.handleEvent(
        "message_start",
        """
        {
          "type": "message_start",
          "message": {
            "usage": {
              "input_tokens": 100,
              "cache_creation_input_tokens": 15,
              "cache_creation_ephemeral_5m_input_tokens": 10,
              "cache_creation": {
                "ephemeral_5m_input_tokens": 10,
                "ephemeral_5m": 10,
                "ephemeral_1h": 5
              }
            }
          }
        }
        """);
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":20}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(15, completion.response().usage().cacheWriteTokens());
    assertEquals(10, completion.response().usage().cacheWriteByTtl().get(300L));
    assertEquals(5, completion.response().usage().cacheWriteByTtl().get(3600L));
  }

  @Test
  void mergesCacheBreakdownAcrossDifferentDimensionsAndEvents() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);

    // message_start 提供 nested 5m
    accumulator.handleEvent(
        "message_start",
        """
        {
          "type": "message_start",
          "message": {
            "usage": {
              "input_tokens": 100,
              "cache_creation_input_tokens": 10,
              "cache_creation": {
                "ephemeral_5m": 10
              }
            }
          }
        }
        """);

    // message_delta 提供累计 cache total 与 flat 1h
    accumulator.handleEvent(
        "message_delta",
        """
        {
          "type": "message_delta",
          "delta": {"stop_reason": "end_turn"},
          "usage": {
            "cache_creation_input_tokens": 15,
            "cache_creation_ephemeral_1h_input_tokens": 5,
            "output_tokens": 2
          }
        }
        """);
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(15, completion.response().usage().cacheWriteTokens());
    assertEquals(10, completion.response().usage().cacheWriteByTtl().get(300L));
    assertEquals(5, completion.response().usage().cacheWriteByTtl().get(3600L));
  }

  @Test
  void missingMandatoryUsageFieldsThrowsInvalidResponseOnFinish() {
    // 缺少 input_tokens
    AnthropicStreamAccumulator accMissingInput =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accMissingInput.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"output_tokens\":5}}}");
    accMissingInput.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accMissingInput.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderException ex1 = assertThrows(ProviderException.class, accMissingInput::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex1.kind());
    assertTrue(ex1.getMessage().contains("missing complete usage"));

    // 缺少 output_tokens
    AnthropicStreamAccumulator accMissingOutput =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accMissingOutput.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}");
    accMissingOutput.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accMissingOutput.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderException ex2 = assertThrows(ProviderException.class, accMissingOutput::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex2.kind());
    assertTrue(ex2.getMessage().contains("missing complete usage"));
  }

  @Test
  void realZeroTokensCompletesSuccessfully() {
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":0,\"output_tokens\":0}}}");
    accumulator.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderCompletion completion = accumulator.finish();
    assertEquals(0L, completion.response().usage().inputTokens());
    assertEquals(0L, completion.response().usage().outputTokens());
    assertNull(completion.response().usage().providerTotalTokens());
  }

  /** diagnostics 只是厂商附带的诊断信息：无论内容是否符合预期，都不影响响应与用量。 */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"cache_miss_reason\":{\"type\":\"system_changed\",\"cache_missed_input_tokens\":120}}",
        "{\"cache_miss_reason\":{\"type\":7}}",
        "{\"cache_miss_reason\":\"system_changed\"}",
        "{}",
        "\"not_an_object\"",
        "[1]"
      })
  void diagnosticsNeverAffectResponseOrUsage(String diagnostics) {
    AnthropicStreamAccumulator accumulator = newAccumulator();
    accumulator.handleEvent(
        "message_start",
        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg-1\",\"diagnostics\":"
            + diagnostics
            + ",\"usage\":{\"input_tokens\":11,\"output_tokens\":1}}}");
    accumulator.handleEvent(
        "message_delta",
        "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
            + "\"usage\":{\"output_tokens\":5}}");
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");

    ProviderResponse response = accumulator.finish().response();
    assertEquals("msg-1", response.requestId());
    assertEquals(GenerationStopReason.COMPLETE, response.stopReason());
    assertEquals(11L, response.usage().inputTokens());
    assertEquals(5L, response.usage().outputTokens());
  }

  @Test
  void thinkingTokensLastSnapshotAndValidation() {
    // 1. 最后快照生效与可选 thinking_tokens
    AnthropicStreamAccumulator accSnapshot =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accSnapshot.handleEvent(
        "message_start",
        """
        {
          "type": "message_start",
          "message": {
            "usage": {
              "input_tokens": 10,
              "output_tokens": 2,
              "output_tokens_details": {"thinking_tokens": 1}
            }
          }
        }
        """);
    accSnapshot.handleEvent(
        "message_delta",
        """
        {
          "type": "message_delta",
          "delta": {"stop_reason": "end_turn"},
          "usage": {
            "output_tokens": 20,
            "output_tokens_details": {"thinking_tokens": 15}
          }
        }
        """);
    accSnapshot.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderCompletion completion = accSnapshot.finish();
    assertEquals(15L, completion.response().usage().reasoningTokens());

    // 2. thinking_tokens 超过 output_tokens 报错
    AnthropicStreamAccumulator accExceed =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accExceed.handleEvent(
        "message_start",
        """
        {
          "type": "message_start",
          "message": {
            "usage": {
              "input_tokens": 10,
              "output_tokens": 5,
              "output_tokens_details": {"thinking_tokens": 10}
            }
          }
        }
        """);
    accExceed.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accExceed.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderException ex = assertThrows(ProviderException.class, accExceed::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ex.kind());
    assertEquals("thinking tokens exceed output tokens", ex.getMessage());

    // 3. output_tokens_details 非 object 报错
    AnthropicStreamAccumulator accNonObj =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    accNonObj.handleEvent(
        "message_start",
        """
        {
          "type": "message_start",
          "message": {
            "usage": {
              "input_tokens": 10,
              "output_tokens": 5,
              "output_tokens_details": 123
            }
          }
        }
        """);
    accNonObj.handleEvent(
        "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
    accNonObj.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ProviderException exNonObj = assertThrows(ProviderException.class, accNonObj::finish);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exNonObj.kind());
    assertEquals("output_tokens_details must be an object", exNonObj.getMessage());
  }

  /** 2026-10-24 MiniMax 代表的真实 usage 数字；事件外壳是合成的，不是完整原始响应。 */
  @Test
  void minimaxObservedSnapshotsLeaveReasoningAndTotalUnknown() throws Exception {
    JsonNode fixture =
        MAPPER.readTree(
            AnthropicStreamAccumulatorTest.class.getResourceAsStream(
                "minimax-messages-usage-2026-10-24.json"));
    AnthropicStreamAccumulator accumulator =
        new AnthropicStreamAccumulator(request, descriptor, bridge);
    ObjectNode start = MAPPER.createObjectNode();
    start.put("type", "message_start");
    start.putObject("message").put("id", "synthetic-terminal").set("usage", fixture.path("start"));
    ObjectNode delta = MAPPER.createObjectNode();
    delta.put("type", "message_delta");
    delta.putObject("delta").put("stop_reason", "end_turn");
    delta.set("usage", fixture.path("delta"));
    accumulator.handleEvent("message_start", start.toString());
    accumulator.handleEvent("message_delta", delta.toString());
    accumulator.handleEvent("message_stop", "{\"type\":\"message_stop\"}");
    ModelUsage usage = accumulator.finish().response().usage();
    assertEquals(214L, usage.inputTokens());
    assertEquals(3L, usage.outputTokens());
    assertNull(usage.reasoningTokens());
    assertNull(usage.providerTotalTokens());
  }

  private AnthropicStreamAccumulator newAccumulator() {
    return new AnthropicStreamAccumulator(request, descriptor, bridge);
  }

  private AnthropicStreamAccumulator startedAccumulator() {
    AnthropicStreamAccumulator accumulator = newAccumulator();
    accumulator.handleEvent(
        "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}");
    return accumulator;
  }

  private static void assertInvalidResponse(String message, Runnable action) {
    ProviderException error = assertThrows(ProviderException.class, action::run);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    assertEquals(message, error.getMessage());
  }
}
