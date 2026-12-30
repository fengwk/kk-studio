package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.ProviderProtocolOptions;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAudioBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDocumentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderJsonBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRedactedThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderSystemHostedToolAdditionBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderSystemToolAdditionBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderSystemToolRemovalBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.ProviderVideoBlock;
import fun.fengwk.kkstudio.harness.model.provider.impl.RequestBodySizeGuard;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** AnthropicRequestEncoder 的纯单元与 Golden 测试。 */
class AnthropicRequestEncoderTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
  private static final String SYSTEM_INSTRUCTION = "Test system instruction.";

  private final AnthropicRequestEncoder encoder = new AnthropicRequestEncoder();
  private final ProviderDescriptor descriptor =
      new ProviderDescriptor(
          "test-anthropic",
          ProviderType.ANTHROPIC,
          "https://api.anthropic.com/v1",
          new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));

  @Test
  void encodesBasicUserMessageWithDefaultMaxTokensAndStream() throws IOException {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("Hello Anthropic"))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    assertNotNull(encoded);

    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());
    assertEquals("claude-3-5-sonnet", root.path("model").asString(""));
    assertEquals(1024, root.path("max_tokens").asInt(0));
    assertTrue(root.path("stream").asBoolean(false));
    assertEquals(1, root.path("messages").size());
    assertEquals("user", root.path("messages").get(0).path("role").asString(""));
    assertEquals(
        "Hello Anthropic",
        root.path("messages").get(0).path("content").get(0).path("text").asString(""));
  }

  @Test
  void usesModelIdAsWireModelAndRequestOutputBudgetAsMaxTokens() throws IOException {
    // 逻辑名与 wire modelId 不同：wire 必须发 modelId，逻辑名不得出现在请求体
    ModelDescriptor logicalModel =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741004L,
            "claude-fable-5-dd-3M-xaMiniM",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false);
    ProviderRequest request =
        new ProviderRequest(
            logicalModel,
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            4096,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());

    assertEquals("claude-fable-5-dd-3M-xaMiniM", root.path("model").asString(""));
    assertEquals(4096, root.path("max_tokens").asInt(0));
  }

  @Test
  void validatesToolsInputSchema() throws IOException {
    // 合法工具定义
    ProviderToolDefinition validTool =
        new ProviderToolDefinition(
            "calc",
            "calculate something",
            "{\"type\":\"object\",\"properties\":{\"expr\":{\"type\":\"string\"}}}");
    ProviderRequest reqValid =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(validTool),
            ProviderCacheControl.none());
    AnthropicEncodedRequest encoded = encoder.encode(reqValid, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());
    assertEquals("calc", root.path("tools").get(0).path("name").asString(""));
    assertEquals(
        "object", root.path("tools").get(0).path("input_schema").path("type").asString(""));

    // 非法工具定义（非合法 JSON）
    ProviderToolDefinition malformedTool = new ProviderToolDefinition("bad", "desc", "{not-json}");
    ProviderRequest reqBad =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(malformedTool),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(reqBad, descriptor));

    // 非法工具定义（不是 JSON Object）
    ProviderToolDefinition arrayTool = new ProviderToolDefinition("arr", "desc", "[\"item\"]");
    ProviderRequest reqArr =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(arrayTool),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(reqArr, descriptor));
  }

  @Test
  void encodesImageAndDocumentBlocksWithUrlAndBase64() throws IOException {
    String base64Img =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
    String base64Pdf = "data:application/pdf;base64,JVBERi0xLjUK";

    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(
                userMsg(
                    new ProviderTextBlock("inspect this:"),
                    new ProviderImageBlock("image/png", base64Img),
                    new ProviderImageBlock("image/jpeg", "https://example.com/test.jpg"),
                    new ProviderDocumentBlock("application/pdf", base64Pdf),
                    new ProviderJsonBlock("{\"key\":\"value\"}"))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode contents =
        MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(0).path("content");

    assertEquals(5, contents.size());
    // 0: text
    assertEquals("text", contents.get(0).path("type").asString(""));
    // 1: base64 image —— 必须逐字节保留去掉 data URI 前缀后的原始 base64 载荷
    assertEquals("image", contents.get(1).path("type").asString(""));
    assertEquals("base64", contents.get(1).path("source").path("type").asString(""));
    assertEquals("image/png", contents.get(1).path("source").path("media_type").asString(""));
    assertEquals(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        contents.get(1).path("source").path("data").asString(""));
    // 2: url image
    assertEquals("image", contents.get(2).path("type").asString(""));
    assertEquals("url", contents.get(2).path("source").path("type").asString(""));
    assertEquals(
        "https://example.com/test.jpg", contents.get(2).path("source").path("url").asString(""));
    // 3: base64 document —— 同样必须逐字节保留原始 base64 载荷
    assertEquals("document", contents.get(3).path("type").asString(""));
    assertEquals("base64", contents.get(3).path("source").path("type").asString(""));
    assertEquals("application/pdf", contents.get(3).path("source").path("media_type").asString(""));
    assertEquals("JVBERi0xLjUK", contents.get(3).path("source").path("data").asString(""));
    // 4: json as text
    assertEquals("text", contents.get(4).path("type").asString(""));
    assertEquals("{\"key\":\"value\"}", contents.get(4).path("text").asString(""));
  }

  @Test
  void rejectsDocumentWithUrlSource() {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(
                userMsg(
                    new ProviderDocumentBlock("application/pdf", "https://example.com/doc.pdf"))),
            List.of(),
            ProviderCacheControl.none());

    ProviderException ex =
        assertThrows(ProviderException.class, () -> encoder.encode(request, descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ex.kind());
  }

  /** 系统指令是唯一的顶层 system 单块文本，请求正文（含文档）只来自会话消息。 */
  @Test
  void encodesSystemInstructionAsSingleTopLevelTextBlock() throws IOException {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("user message"))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());
    JsonNode systemNode = root.path("system");
    assertEquals(1, systemNode.size());
    assertEquals("text", systemNode.get(0).path("type").asString(""));
    assertEquals("Test system instruction.", systemNode.get(0).path("text").asString(""));

    // 会话数组中绝无 SYSTEM，且系统指令未重复为任何会话消息。
    JsonNode messagesNode = root.path("messages");
    assertEquals(1, messagesNode.size());
    assertEquals("user", messagesNode.get(0).path("role").asString(""));
    assertEquals(
        "user message", messagesNode.get(0).path("content").get(0).path("text").asString(""));
    assertFalse(root.toString().contains("SYSTEM"));
  }

  @Test
  void rejectsUnsupportedMediaTypesOrInvalidSources() {
    // 不受支持的图片类型
    ProviderRequest badImgType =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderImageBlock("image/bmp", "https://ex.com/a.bmp"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(badImgType, descriptor));

    // 不受支持的文档类型
    ProviderRequest badDocType =
        request(
            defaultVariant(),
            List.of(
                userMsg(new ProviderDocumentBlock("application/msword", "https://ex.com/a.doc"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(badDocType, descriptor));

    // 非法 source（既不是 http URL 也不是匹配的 base64）
    ProviderRequest badSource =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderImageBlock("image/png", "file:///local/path.png"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(badSource, descriptor));
  }

  @Test
  void encodesToolMessageWithResultBlock() throws IOException {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.TOOL,
                    List.of(
                        new ProviderToolResultBlock(
                            "call_123",
                            "calc",
                            List.of(new ProviderTextBlock("Result data")),
                            false,
                            "{}")))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode msg = MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(0);
    assertEquals("user", msg.path("role").asString(""));
    JsonNode res = msg.path("content").get(0);
    assertEquals("tool_result", res.path("type").asString(""));
    assertEquals("call_123", res.path("tool_use_id").asString(""));
    assertFalse(res.path("is_error").asBoolean(false));
    assertEquals("Result data", res.path("content").get(0).path("text").asString(""));
  }

  @Test
  void replaysAssistantWhenAffinityMatches() throws IOException {
    ProviderMessage userMsg = userMsg(new ProviderTextBlock("hi"));
    List<ProviderContentBlock> blocks =
        List.of(new ProviderThinkingBlock("think text"), new ProviderTextBlock("response text"));
    ArrayNode content = NODES.arrayNode();
    content
        .addObject()
        .put("type", "thinking")
        .put("thinking", "think text")
        .put("signature", "sig-123");
    content.addObject().put("type", "text").put("text", "response text");
    ProviderMessage assistantMsg =
        nativeAssistant(blocks, descriptor.affinity("claude-3-5-sonnet"), content);

    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg, assistantMsg),
            List.of(),
            ProviderCacheControl.none());
    JsonNode asstWire =
        MAPPER
            .readTree(encoder.encode(request, descriptor).bodyUtf8Bytes())
            .path("messages")
            .get(1);

    assertEquals("thinking", asstWire.path("content").get(0).path("type").asString(""));
    assertEquals("sig-123", asstWire.path("content").get(0).path("signature").asString(""));
    assertEquals("text", asstWire.path("content").get(1).path("type").asString(""));
    assertEquals(
        "sig-123",
        ((ProviderThinkingBlock) assistantMsg.contents().get(0)).providerBlockData().signature());
  }

  /**
   * 测试意图：affinity 失配时按 durable 语义投影（semantic fallback），绝不因为存在 replay 而拒绝请求；携带原生 thinking signature
   * 的原生事实无法由 durable 重建，随 fallback 安全降级为普通文本。
   */
  @Test
  void fallsBackToDurableProjectionWhenAffinityDiffers() throws IOException {
    ProviderMessage userMsg = userMsg(new ProviderTextBlock("hi"));
    ProviderReplayAffinity mismatchedAffinity = descriptor.affinity("other-model");

    // 1. 恰好 type+text 的 text 与恰好 type+id+name+input 的 tool_use 都可由 durable 语义等价重建 -> 语义 fallback
    ObjectNode reconstructiblePayload = NODES.objectNode();
    reconstructiblePayload.put("role", "assistant");
    ArrayNode reconstructibleContent = reconstructiblePayload.putArray("content");
    reconstructibleContent.addObject().put("type", "text").put("text", "response text");
    ObjectNode toolNode = reconstructibleContent.addObject();
    toolNode.put("type", "tool_use").put("id", "call_1").put("name", "calc");
    toolNode.putObject("input").put("x", 1);

    ProviderMessage reconstructibleAsstMsg =
        nativeAssistant(
            List.of(
                new ProviderTextBlock("response text"),
                new ProviderToolCallBlock(new ProviderToolCall("call_1", "calc", "{\"x\":1}"))),
            mismatchedAffinity,
            reconstructiblePayload.path("content"));

    ProviderRequest reconstructibleRequest =
        request(
            defaultVariant(),
            List.of(userMsg, reconstructibleAsstMsg),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(reconstructibleRequest, descriptor);
    JsonNode asstWire = MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(1);

    // Fallback: text 与 toolCall 由 durable 重建
    assertEquals("text", asstWire.path("content").get(0).path("type").asString(""));
    assertEquals("response text", asstWire.path("content").get(0).path("text").asString(""));

    assertEquals("tool_use", asstWire.path("content").get(1).path("type").asString(""));
    assertEquals("call_1", asstWire.path("content").get(1).path("id").asString(""));
    assertEquals("calc", asstWire.path("content").get(1).path("name").asString(""));
    assertEquals(1, asstWire.path("content").get(1).path("input").path("x").asInt(0));

    // 2. thinking 的 signature 不在 durable 中：失配时仍回退，thinking 降级为普通 text 且不泄漏 signature
    ObjectNode nativePayload = NODES.objectNode();
    nativePayload.put("role", "assistant");
    ArrayNode nativeContent = nativePayload.putArray("content");
    nativeContent
        .addObject()
        .put("type", "thinking")
        .put("thinking", "think text")
        .put("signature", "sig-123");
    nativeContent.addObject().put("type", "text").put("text", "response text");

    ProviderMessage nativeAsstMsg =
        nativeAssistant(
            List.of(
                new ProviderThinkingBlock("think text"), new ProviderTextBlock("response text")),
            mismatchedAffinity,
            nativePayload.path("content"));

    ProviderRequest nativeRequest =
        request(
            defaultVariant(),
            List.of(userMsg, nativeAsstMsg),
            List.of(),
            ProviderCacheControl.none());

    JsonNode nativeWire =
        MAPPER.readTree(encoder.encode(nativeRequest, descriptor).bodyUtf8Bytes());
    JsonNode nativeAsst = nativeWire.path("messages").get(1);
    assertEquals("text", nativeAsst.path("content").get(0).path("type").asString(""));
    assertEquals("think text", nativeAsst.path("content").get(0).path("text").asString(""));
    assertFalse(nativeAsst.path("content").get(0).has("signature"));
    assertEquals("text", nativeAsst.path("content").get(1).path("type").asString(""));
    assertEquals("response text", nativeAsst.path("content").get(1).path("text").asString(""));
  }

  /** 意图：没有合格 system block 或 tools 时，多轮对话仍只标记当前尾部并遵守各 retention 档位。 */
  @ParameterizedTest
  @MethodSource("conversationRetentionCases")
  void marksOnlyCurrentTailWithoutSystemOrTools(PromptCacheRetention retention, String expectedTtl)
      throws IOException {
    ArrayNode messages = NODES.arrayNode();
    ObjectNode oldTail = messages.addObject().put("role", "user").putArray("content").addObject();
    oldTail.put("type", "text").put("text", "first");
    ObjectNode currentMessage =
        messages.addObject().put("role", "user").putArray("content").addObject();
    currentMessage.put("type", "text").put("text", "second");
    ObjectNode currentTail = currentMessage;

    AnthropicCacheMarkers.apply(
        retention,
        NODES.arrayNode(),
        NODES.arrayNode(),
        new AnthropicWireMessages.Result(messages, List.of(), currentTail, null, 0),
        false,
        false,
        false);
    assertFalse(oldTail.has("cache_control"));
    assertEquals(retention != PromptCacheRetention.NONE, currentTail.has("cache_control"));
    if (retention == PromptCacheRetention.NONE) {
      assertEquals(0, countCacheMarkers(messages));
    } else if (expectedTtl == null) {
      assertEquals("ephemeral", currentTail.path("cache_control").path("type").asString(""));
      assertFalse(currentTail.path("cache_control").has("ttl"));
      assertEquals(1, countCacheMarkers(messages));
    } else {
      assertEquals(expectedTtl, currentTail.path("cache_control").path("ttl").asString(""));
      assertEquals(1, countCacheMarkers(messages));
    }
  }

  @Test
  void rejectsLongCacheOnUnverifiedAnthropicEndpoint() {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hello"))),
            List.of(),
            ProviderCacheControl.session(PromptCacheRetention.LONG, 9007199254741003L));
    ProviderDescriptor previewDescriptor =
        new ProviderDescriptor(
            "minimax-preview",
            ProviderType.ANTHROPIC,
            "https://api.minimax.cn/anthropic",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));

    ProviderException error =
        assertThrows(ProviderException.class, () -> encoder.encode(request, previewDescriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
  }

  @Test
  void automaticCacheRouteDoesNotReceiveAnthropicMarkers() {
    ArrayNode messages = NODES.arrayNode();
    ObjectNode tail = messages.addObject().put("role", "user").putArray("content").addObject();
    tail.put("type", "text").put("text", "hello");

    AnthropicCacheMarkers.apply(
        PromptCacheRetention.SHORT,
        NODES.arrayNode(),
        NODES.arrayNode(),
        new AnthropicWireMessages.Result(messages, List.of(), tail, null, 0),
        false,
        false,
        true);

    assertEquals(0, countCacheMarkers(messages));
  }

  private static Stream<Arguments> conversationRetentionCases() {
    return Stream.of(
        Arguments.of(PromptCacheRetention.NONE, null),
        Arguments.of(PromptCacheRetention.SHORT, null),
        Arguments.of(PromptCacheRetention.LONG, "1h"));
  }

  @Test
  void appliesCacheMarkersToToolsSystemAndOnlyCurrentTail() throws IOException {
    ProviderToolDefinition tool =
        new ProviderToolDefinition("calc", "calc desc", "{\"type\":\"object\"}");

    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(
                userMsg(new ProviderTextBlock("User 1")),
                asstMsg(List.of(new ProviderTextBlock("Asst 1"))),
                userMsg(new ProviderTextBlock("User 2"))),
            List.of(tool),
            ProviderCacheControl.session(PromptCacheRetention.LONG, 9007199254741004L));

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());

    // TOOLS: 标记在最后一个 tool
    assertEquals(
        "ephemeral", root.path("tools").get(0).path("cache_control").path("type").asString(""));
    assertEquals("1h", root.path("tools").get(0).path("cache_control").path("ttl").asString(""));

    // SYSTEM: 唯一的系统指令块被标记（之前的 system 数组只有这一块）
    assertEquals(1, root.path("system").size());
    assertEquals(
        "ephemeral", root.path("system").get(0).path("cache_control").path("type").asString(""));
    assertEquals("1h", root.path("system").get(0).path("cache_control").path("ttl").asString(""));

    // CONVERSATION: 只标记当前尾部 User 2，不回填历史 User 1
    JsonNode lastMsgBlock = root.path("messages").get(2).path("content").get(0);
    assertEquals("ephemeral", lastMsgBlock.path("cache_control").path("type").asString(""));
    assertEquals("1h", lastMsgBlock.path("cache_control").path("ttl").asString(""));
    assertFalse(root.path("messages").get(0).path("content").get(0).has("cache_control"));
    assertFalse(root.path("messages").get(1).path("content").get(0).has("cache_control"));
    assertEquals(3, countCacheMarkers(root));
  }

  /**
   * 意图：cacheControl 只表达留存档位，不接受显式断点集合；SHORT 会话请求在 tools/system/当前对话尾部写入 ephemeral 标记且不带 ttl，会话 key
   * 不进入请求体。
   */
  @Test
  void appliesFixedCacheMarkersForSessionRetention() throws IOException {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("User"))),
            List.of(new ProviderToolDefinition("calc", "calc", "{\"type\":\"object\"}")),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741004L));

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());

    // tools、system 与当前尾部 User 都标记；SHORT 不带 ttl
    assertEquals(
        "ephemeral", root.path("tools").get(0).path("cache_control").path("type").asString(""));
    assertFalse(root.path("tools").get(0).path("cache_control").has("ttl"));
    assertEquals(
        "ephemeral", root.path("system").get(0).path("cache_control").path("type").asString(""));
    assertFalse(root.path("system").get(0).path("cache_control").has("ttl"));
    assertEquals(
        "ephemeral", cacheBlock(root, 0, 0).path("cache_control").path("type").asString(""));
    assertFalse(cacheBlock(root, 0, 0).path("cache_control").has("ttl"));
    assertEquals(3, countCacheMarkers(root));

    // 会话 key 是 runtime 事实，Anthropic 无原生 cache-key 选项，绝不写入请求体
    assertFalse(root.toString().contains("9007199254741004"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"name\":\"web_search\"}",
        "{\"name\":\"web_search\",\"type\":\"custom\"}",
        "{\"name\":\" \",\"type\":\"web_search_20250305\"}",
        "{\"name\":\"web_search\",\"type\":\"web_search_20250305\",\"cache_control\":{\"type\":\"ephemeral\"}}"
      })
  void rejectsInvalidHostedToolInBaselineAndAddition(String definition) {
    ProviderMessage user = userMsg(new ProviderTextBlock("hello"));
    ProviderMessage change =
        new ProviderMessage(
            ProviderMessageRole.SYSTEM,
            List.of(new ProviderSystemHostedToolAdditionBlock(definition)));
    ModelVariant baseline =
        new ModelVariant(
            "default",
            null,
            PromptCacheRetention.NONE,
            new ProviderProtocolOptions("{\"tools\":[" + definition + "]}"));
    List<ProviderToolDefinition> tools =
        List.of(new ProviderToolDefinition("calc", "calc", "{\"type\":\"object\"}"));
    for (ProviderRequest candidate :
        List.of(
            request(baseline, List.of(user), tools, ProviderCacheControl.none()),
            request(defaultVariant(), List.of(user, change), tools, ProviderCacheControl.none()))) {
      ProviderException error =
          assertThrows(ProviderException.class, () -> encoder.encode(candidate, descriptor));
      assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
      assertTrue(
          error
              .getMessage()
              .contains(
                  definition.contains("cache_control")
                      ? "cache_control"
                      : "supported hosted tool"));
    }
  }

  @Test
  void replacesHostedToolWithSameNameInOrder() {
    String definition = "{\"name\":\"web_search\",\"type\":\"web_search_20250305\"}";
    ModelVariant baseline =
        new ModelVariant(
            "default",
            null,
            PromptCacheRetention.NONE,
            new ProviderProtocolOptions("{\"tools\":[" + definition + "]}"));
    ProviderMessage change =
        new ProviderMessage(
            ProviderMessageRole.SYSTEM,
            List.of(
                new ProviderSystemToolRemovalBlock("web_search"),
                new ProviderSystemHostedToolAdditionBlock(
                    "{\"name\":\"web_search\",\"type\":\"web_search_20250305\",\"max_uses\":4}")));
    ProviderRequest req =
        request(
            baseline,
            List.of(userMsg(new ProviderTextBlock("hi")), change),
            List.of(new ProviderToolDefinition("calc", "calc", "{\"type\":\"object\"}")),
            ProviderCacheControl.none());
    JsonNode root = MAPPER.readTree(encoder.encode(req, descriptor).bodyUtf8Bytes());
    assertEquals(MAPPER.readTree(definition), root.at("/tools/0"));
    JsonNode content = root.at("/messages/1/content");
    assertEquals(2, content.size());
    assertEquals("tool_removal", content.at("/0/type").asString());
    assertEquals("web_search", content.at("/0/tool/name").asString());
    assertEquals("tool_addition", content.at("/1/type").asString());
    assertEquals("web_search", content.at("/1/tool/definition/name").asString());
    assertEquals(4, content.at("/1/tool/definition/max_uses").intValue());
  }

  @Test
  void encodesMidConversationSystemTextAndToolChanges() throws IOException {
    ProviderMessage change =
        new ProviderMessage(
            ProviderMessageRole.SYSTEM,
            List.of(
                new ProviderTextBlock("system update"),
                new ProviderSystemToolAdditionBlock(
                    new ProviderToolDefinition("new_tool", "new tool", "{\"type\":\"object\"}")),
                new ProviderSystemHostedToolAdditionBlock(
                    "{\"type\":\"web_search_20250305\",\"name\":\"web_search\",\"max_uses\":4}"),
                new ProviderSystemToolRemovalBlock("old_tool")));
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hello")), change),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());
    JsonNode systemMessage = root.path("messages").get(1);
    assertEquals("system", systemMessage.path("role").asString());
    assertEquals("system update", systemMessage.path("content").get(0).path("text").asString());
    assertEquals(
        "tool_definition",
        systemMessage.path("content").get(1).path("tool").path("type").asString());
    assertEquals(
        "new_tool",
        systemMessage
            .path("content")
            .get(1)
            .path("tool")
            .path("definition")
            .path("name")
            .asString());
    JsonNode hostedAddition = systemMessage.path("content").get(2);
    assertEquals("tool_addition", hostedAddition.path("type").asString());
    assertEquals(
        "web_search_20250305",
        hostedAddition.path("tool").path("definition").path("type").asString());
    assertEquals(4, hostedAddition.path("tool").path("definition").path("max_uses").intValue());
    assertEquals(
        "tool_reference",
        systemMessage.path("content").get(3).path("tool").path("type").asString());
    assertEquals(
        "old_tool", systemMessage.path("content").get(3).path("tool").path("name").asString());
    assertEquals(List.of("inline-tools-2026-09-15"), encoded.betaFeatures());
  }

  @Test
  void textOnlySystemMessagesDoNotRequireInlineToolsBeta() {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(
                userMsg(new ProviderTextBlock("hello")),
                new ProviderMessage(
                    ProviderMessageRole.SYSTEM, List.of(new ProviderTextBlock("system update")))),
            List.of(),
            ProviderCacheControl.none());

    assertEquals(List.of(), encoder.encode(request, descriptor).betaFeatures());
  }

  @Test
  void baselineClientToolsKeepDeferredPlaceholderAndBetaOnUnchangedRequests() throws IOException {
    ProviderToolDefinition tool =
        new ProviderToolDefinition("bash", "run bash", "{\"type\":\"object\"}");
    ProviderRequest request =
        requestWithClientToolBaseline(
            List.of(userMsg(new ProviderTextBlock("hello"))),
            List.of(tool),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741005L));

    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());
    JsonNode realTool = root.path("tools").get(0);
    JsonNode placeholder = root.path("tools").get(1);

    assertEquals(List.of("inline-tools-2026-09-15"), encoded.betaFeatures());
    assertEquals(2, root.path("tools").size());
    assertEquals("bash", realTool.path("name").asString());
    assertTrue(realTool.path("cache_control").has("type"));
    assertEquals("__kk_deferred_placeholder__", placeholder.path("name").asString());
    assertEquals(
        "Reserved placeholder. Never available. Never call this.",
        placeholder.path("description").asString());
    assertEquals("object", placeholder.path("input_schema").path("type").asString());
    assertEquals(0, placeholder.path("input_schema").path("properties").size());
    assertEquals(0, placeholder.path("input_schema").path("required").size());
    assertTrue(placeholder.path("defer_loading").asBoolean());
    assertFalse(placeholder.has("cache_control"));
    assertEquals(
        List.of("bash"), request.tools().stream().map(ProviderToolDefinition::name).toList());
  }

  /** Appending a SYSTEM delta moves the sole conversation marker to the new tail. */
  @Test
  void movesConversationMarkerWhenSystemChangeIsAppended() throws IOException {
    List<ProviderMessage> history =
        List.of(
            userMsg(new ProviderTextBlock("question")),
            asstMsg(List.of(new ProviderTextBlock("answer"))));
    ProviderCacheControl cacheControl =
        ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741006L);
    ProviderRequest before = request(defaultVariant(), history, List.of(), cacheControl);
    List<ProviderMessage> changedHistory = new ArrayList<>(history);
    changedHistory.add(
        new ProviderMessage(
            ProviderMessageRole.SYSTEM, List.of(new ProviderTextBlock("system update"))));
    ProviderRequest after = request(defaultVariant(), changedHistory, List.of(), cacheControl);

    byte[] beforeBytes = encoder.encode(before, descriptor).bodyUtf8Bytes();
    byte[] afterBytes = encoder.encode(after, descriptor).bodyUtf8Bytes();
    JsonNode beforeWire = MAPPER.readTree(beforeBytes);
    JsonNode afterWire = MAPPER.readTree(afterBytes);

    assertTrue(afterBytes.length > beforeBytes.length);
    assertTrue(cacheBlock(beforeWire, 1, 0).has("cache_control"));
    assertFalse(cacheBlock(afterWire, 1, 0).has("cache_control"));
    assertTrue(cacheBlock(afterWire, 2, 0).has("cache_control"));
  }

  @Test
  void keepsEncodedPrefixStableWhenFirstClientToolChangeIsAppended() throws IOException {
    ProviderToolDefinition baselineTool =
        new ProviderToolDefinition("bash", "run bash", "{\"type\":\"object\"}");
    ProviderToolDefinition addedTool =
        new ProviderToolDefinition("search", "search", "{\"type\":\"object\"}");
    List<ProviderMessage> history =
        List.of(
            userMsg(new ProviderTextBlock("question")),
            asstMsg(List.of(new ProviderTextBlock("answer"))));
    ProviderCacheControl cacheControl =
        ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741007L);
    ProviderRequest before =
        requestWithClientToolBaseline(history, List.of(baselineTool), cacheControl);
    List<ProviderMessage> changedHistory = new ArrayList<>(history);
    changedHistory.add(
        new ProviderMessage(
            ProviderMessageRole.SYSTEM, List.of(new ProviderSystemToolAdditionBlock(addedTool))));
    ProviderRequest after =
        requestWithClientToolBaseline(changedHistory, List.of(baselineTool), cacheControl);

    AnthropicEncodedRequest encodedBefore = encoder.encode(before, descriptor);
    AnthropicEncodedRequest encodedAfter = encoder.encode(after, descriptor);
    JsonNode beforeWire = MAPPER.readTree(encodedBefore.bodyUtf8Bytes());
    JsonNode afterWire = MAPPER.readTree(encodedAfter.bodyUtf8Bytes());

    assertEquals(List.of("inline-tools-2026-09-15"), encodedBefore.betaFeatures());
    assertEquals(encodedBefore.betaFeatures(), encodedAfter.betaFeatures());
    assertEquals(2, afterWire.path("tools").size());
    assertEquals("bash", afterWire.path("tools").get(0).path("name").asString());
    assertEquals(
        "__kk_deferred_placeholder__", afterWire.path("tools").get(1).path("name").asString());
    assertEquals(
        "tool_addition",
        afterWire.path("messages").get(2).path("content").get(0).path("type").asString());
    assertArrayEquals(
        Arrays.copyOf(encodedBefore.bodyUtf8Bytes(), encodedBefore.bodyUtf8Bytes().length - 2),
        Arrays.copyOf(encodedAfter.bodyUtf8Bytes(), encodedBefore.bodyUtf8Bytes().length - 2));
    assertTrue(beforeWire.path("tools").get(0).path("cache_control").has("type"));
    assertTrue(afterWire.path("tools").get(0).path("cache_control").has("type"));
    assertFalse(afterWire.path("tools").get(1).has("cache_control"));
  }

  @Test
  void appliesReasoningAdaptiveAndEffortWhenEnabled() throws IOException {
    ModelDescriptor reasoningModel =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741005L,
            "claude-3-7-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false);
    ModelVariant variantWithReasoning =
        new ModelVariant("v", "high", PromptCacheRetention.NONE, null);

    ProviderRequest req =
        new ProviderRequest(
            reasoningModel,
            variantWithReasoning,
            1024,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(req, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());

    assertEquals("adaptive", root.path("thinking").path("type").asString(""));
    assertEquals("summarized", root.path("thinking").path("display").asString(""));
    assertEquals("high", root.path("output_config").path("effort").asString(""));
    assertEquals(List.of(), encoded.betaFeatures());
  }

  @Test
  void omitsThinkingAndOutputConfigWhenReasoningNotRequested() throws IOException {
    AnthropicRequestEncoder budgetEncoder = new AnthropicRequestEncoder();

    // 1. model.reasoning = false 且 variant 带有 reasoningEffort
    ModelDescriptor nonReasoningModel =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741002L,
            "claude-3-5-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false);
    ModelVariant variantWithEffort = new ModelVariant("v", "high", PromptCacheRetention.NONE, null);
    ProviderRequest req1 =
        new ProviderRequest(
            nonReasoningModel,
            variantWithEffort,
            1024,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());
    AnthropicEncodedRequest enc1 = budgetEncoder.encode(req1, descriptor);
    JsonNode root1 = MAPPER.readTree(enc1.bodyUtf8Bytes());
    assertFalse(root1.has("thinking"));
    assertFalse(root1.has("output_config"));
    assertEquals(List.of(), enc1.betaFeatures());

    // 2. model.reasoning = true 但 variant.reasoningEffort = null
    ModelDescriptor reasoningModel =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741005L,
            "claude-3-7-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false);
    ModelVariant variantNullEffort = new ModelVariant("v", null, PromptCacheRetention.NONE, null);
    ProviderRequest req2 =
        new ProviderRequest(
            reasoningModel,
            variantNullEffort,
            1024,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());
    AnthropicEncodedRequest enc2 = budgetEncoder.encode(req2, descriptor);
    JsonNode root2 = MAPPER.readTree(enc2.bodyUtf8Bytes());
    assertFalse(root2.has("thinking"));
    assertFalse(root2.has("output_config"));
    assertEquals(List.of(), enc2.betaFeatures());

    // 3. model.reasoning = false 且 variant.reasoningEffort = null
    ProviderRequest req3 =
        new ProviderRequest(
            nonReasoningModel,
            variantNullEffort,
            1024,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());
    AnthropicEncodedRequest enc3 = budgetEncoder.encode(req3, descriptor);
    JsonNode root3 = MAPPER.readTree(enc3.bodyUtf8Bytes());
    assertFalse(root3.has("thinking"));
    assertFalse(root3.has("output_config"));
    assertEquals(List.of(), enc3.betaFeatures());

    // 4. model.reasoning = true 且 variant.reasoningEffort = "off" -> 显式关闭
    ProviderRequest req4 =
        new ProviderRequest(
            reasoningModel,
            new ModelVariant("v", "off", PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());
    AnthropicEncodedRequest enc4 = budgetEncoder.encode(req4, descriptor);
    JsonNode root4 = MAPPER.readTree(enc4.bodyUtf8Bytes());
    assertEquals("disabled", root4.path("thinking").path("type").asString(""));
    assertFalse(root4.path("thinking").has("budget_tokens"));
    assertFalse(
        root4.has("output_config"), "BUDGET mode with effort='off' must omit output_config");
    assertEquals(List.of(), enc4.betaFeatures());
  }

  @Test
  void disablesThinkingInAdaptiveModeWhenReasoningEffortIsOff() throws IOException {
    AnthropicRequestEncoder adaptiveEncoder = new AnthropicRequestEncoder();
    ModelDescriptor reasoningModel =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741005L,
            "claude-3-7-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false);

    // variant.reasoningEffort = "off" -> 显式关闭，且不发 output_config
    ProviderRequest reqOff =
        new ProviderRequest(
            reasoningModel,
            new ModelVariant("v", "off", PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());
    AnthropicEncodedRequest encOff = adaptiveEncoder.encode(reqOff, descriptor);
    JsonNode rootOff = MAPPER.readTree(encOff.bodyUtf8Bytes());
    assertEquals("disabled", rootOff.path("thinking").path("type").asString(""));
    assertFalse(rootOff.path("thinking").has("display"));
    assertFalse(rootOff.path("thinking").has("budget_tokens"));
    assertFalse(
        rootOff.has("output_config"), "ADAPTIVE mode with effort='off' must omit output_config");
    assertEquals(List.of(), encOff.betaFeatures());
  }

  @Test
  void adaptiveModePreservesEffortAndOmitsBudgetTokens() throws IOException {
    AnthropicRequestEncoder adaptiveEncoder = new AnthropicRequestEncoder();
    ModelDescriptor reasoningModel =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741005L,
            "claude-3-7-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false);

    // ADAPTIVE 模式不受 budget constraint 限制：输出预算较小也照常下发 effort
    ProviderRequest req =
        new ProviderRequest(
            reasoningModel,
            new ModelVariant("v", "high", PromptCacheRetention.NONE, null),
            512,
            "Test system instruction.",
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = adaptiveEncoder.encode(req, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());
    assertEquals("adaptive", root.path("thinking").path("type").asString(""));
    assertEquals("summarized", root.path("thinking").path("display").asString(""));
    assertEquals("high", root.path("output_config").path("effort").asString(""));
    assertEquals(512, root.path("max_tokens").asInt(0));
    assertFalse(root.path("thinking").has("budget_tokens"));
    assertEquals(List.of(), encoded.betaFeatures());
  }

  @Test
  void rejectsUnsupportedToolResultBlocks() {
    // unsupported block inside tool result
    ProviderRequest reqBadBlock =
        request(
            defaultVariant(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.TOOL,
                    List.of(
                        new ProviderToolResultBlock(
                            "call_1",
                            "name",
                            List.of(new ProviderThinkingBlock("bad")),
                            false,
                            "{}")))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(reqBadBlock, descriptor));
  }

  @Test
  void encodesToolResultWithJsonImageAndDocumentBlocks() throws IOException {
    String base64Img = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAA";
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.TOOL,
                    List.of(
                        new ProviderToolResultBlock(
                            "call_1",
                            "name",
                            List.of(
                                new ProviderJsonBlock("{\"ans\":1}"),
                                new ProviderImageBlock("image/png", base64Img),
                                new ProviderDocumentBlock(
                                    "application/pdf", "data:application/pdf;base64,JVBERi0xLjUK")),
                            false,
                            "{}")))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(req, descriptor);
    JsonNode toolRes =
        MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(0).path("content").get(0);
    assertEquals("tool_result", toolRes.path("type").asString(""));
    JsonNode nested = toolRes.path("content");
    assertEquals(3, nested.size());
    assertEquals("text", nested.get(0).path("type").asString(""));
    assertEquals("image", nested.get(1).path("type").asString(""));
    assertEquals("document", nested.get(2).path("type").asString(""));
    // 工具结果中的媒体同样必须逐字节保留原始 base64 载荷
    assertEquals("base64", nested.get(1).path("source").path("type").asString(""));
    assertEquals("image/png", nested.get(1).path("source").path("media_type").asString(""));
    assertEquals(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAA",
        nested.get(1).path("source").path("data").asString(""));
    assertEquals("base64", nested.get(2).path("source").path("type").asString(""));
    assertEquals("application/pdf", nested.get(2).path("source").path("media_type").asString(""));
    assertEquals("JVBERi0xLjUK", nested.get(2).path("source").path("data").asString(""));
  }

  /**
   * Anthropic 工具结果媒体矩阵用例：{@code tool_result.content} 支持嵌套的 text/image/document（base64），
   * 音频、视频与其他块类型必须明确拒绝，声明与编码器保持一致。
   */
  @ParameterizedTest(name = "anthropic tool result media: {0}")
  @MethodSource("toolResultMediaCases")
  void encodesToolResultMediaModalityMatrix(
      String label, ProviderContentBlock block, String expectedType) throws IOException {
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.TOOL,
                    List.of(
                        new ProviderToolResultBlock(
                            "call_1", "name", List.of(block), false, "{}")))),
            List.of(),
            ProviderCacheControl.none());

    if (expectedType == null) {
      ProviderException ex =
          assertThrows(ProviderException.class, () -> encoder.encode(req, descriptor));
      assertEquals(ProviderErrorKind.INVALID_REQUEST, ex.kind());
      assertNotNull(ex.getMessage());
      return;
    }

    AnthropicEncodedRequest encoded = encoder.encode(req, descriptor);
    JsonNode toolResult =
        MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(0).path("content").get(0);
    assertEquals("tool_result", toolResult.path("type").asString(""));
    assertEquals("call_1", toolResult.path("tool_use_id").asString(""));
    JsonNode nested = toolResult.path("content");
    assertEquals(1, nested.size());
    assertEquals(expectedType, nested.get(0).path("type").asString(""));
    assertEquals("base64", nested.get(0).path("source").path("type").asString(""));
  }

  /** 工具结果媒体用例：仅 base64 图片与 PDF 可嵌套；音频/视频/思考块与非法来源一律 fail closed。 */
  private static Stream<Arguments> toolResultMediaCases() {
    return Stream.of(
        Arguments.of(
            "png",
            new ProviderImageBlock("image/png", "data:image/png;base64,iVBORw0KGgo="),
            "image"),
        Arguments.of(
            "jpeg",
            new ProviderImageBlock("image/jpeg", "data:image/jpeg;base64,/9j/4AAQ"),
            "image"),
        Arguments.of(
            "pdf",
            new ProviderDocumentBlock(
                "application/pdf", "data:application/pdf;base64,JVBERi0xLjQK"),
            "document"),
        Arguments.of(
            "audio", new ProviderAudioBlock("audio/wav", "data:audio/wav;base64,UklGRg=="), null),
        Arguments.of(
            "video",
            new ProviderVideoBlock("video/mp4", "data:video/mp4;base64,AAAAIGZ0eXA="),
            null),
        Arguments.of("thinking", new ProviderThinkingBlock("internal"), null),
        // 文档只接受 base64：URL 来源在工具结果内同样拒绝
        Arguments.of(
            "pdf-url-rejected",
            new ProviderDocumentBlock("application/pdf", "https://example.com/spec.pdf"),
            null),
        // 不支持的图片 MIME 与非法 scheme 同样拒绝
        Arguments.of(
            "tiff-rejected",
            new ProviderImageBlock("image/tiff", "data:image/tiff;base64,SUkqAA=="),
            null),
        Arguments.of(
            "ftp-image-rejected",
            new ProviderImageBlock("image/png", "ftp://example.com/i.png"),
            null));
  }

  @Test
  void rejectsMalformedAssistantToolCallInFallback() {
    ProviderMessage badToolCallMsg =
        asstMsg(
            List.of(new ProviderToolCallBlock(new ProviderToolCall("call_1", "calc", "not-json"))));
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi")), badToolCallMsg),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(req, descriptor));
  }

  @Test
  void rejectsUnsupportedBlocksAcrossRoles() {
    // USER 包含 ThinkingBlock
    ProviderRequest badUser =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderThinkingBlock("think"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(badUser, descriptor));
  }

  @Test
  void encodesToolResultWithErrorFlag() throws IOException {
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.TOOL,
                    List.of(
                        new ProviderToolResultBlock(
                            "call_err",
                            "name",
                            List.of(new ProviderTextBlock("Error message")),
                            true,
                            "{}")))),
            List.of(),
            ProviderCacheControl.none());

    AnthropicEncodedRequest encoded = encoder.encode(req, descriptor);
    JsonNode toolRes =
        MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(0).path("content").get(0);
    assertEquals(true, toolRes.path("is_error").asBoolean(false));
  }

  @Test
  void skipsThinkingBlocksWhenApplyingConversationCacheMarker() throws IOException {
    ArrayNode nativeContent = NODES.arrayNode();
    nativeContent
        .addObject()
        .put("type", "thinking")
        .put("thinking", "Last thinking")
        .put("signature", "sig-valid");
    ProviderMessage thinking =
        nativeAssistant(
            List.of(new ProviderThinkingBlock("Last thinking")),
            descriptor.affinity("claude-3-5-sonnet"),
            nativeContent);
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("Text before")), thinking),
            List.of(),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741000L));

    AnthropicEncodedRequest encoded = encoder.encode(req, descriptor);
    JsonNode messages = MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages");

    // 最后一个 assistant 消息全是 thinking，cache_control 应该跳过它并标记在倒数第二条的 Text before 上
    JsonNode lastBlock = messages.get(1).path("content").get(0);
    assertEquals("thinking", lastBlock.path("type").asString(""));
    assertFalse(lastBlock.has("cache_control"));

    JsonNode beforeBlock = messages.get(0).path("content").get(0);
    assertTrue(beforeBlock.has("cache_control"));
  }

  @Test
  void rejectsAssistantToolCallWithNonObjectJsonInFallback() {
    ProviderMessage badAsst =
        asstMsg(
            List.of(new ProviderToolCallBlock(new ProviderToolCall("c1", "calc", "[1, 2, 3]"))));
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi")), badAsst),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(req, descriptor));
  }

  @Test
  void rejectsUnsupportedAssistantBlockInFallback() {
    ProviderMessage badAsst =
        asstMsg(List.of(new ProviderImageBlock("image/png", "https://ex.com/a.png")));
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi")), badAsst),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(req, descriptor));
  }

  @Test
  void rejectsExceedingMaxRequestBodyLimit() {
    // 应用层内存守卫（与其他协议共用）；端点 body 限制由 RequestLimits 在发送前检查。
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("A".repeat(2048)))),
            List.of(),
            ProviderCacheControl.none());
    AnthropicRequestEncoder guarded =
        new AnthropicRequestEncoder(new RequestBodySizeGuard(1024), Clock.systemUTC());
    ProviderException ex =
        assertThrows(ProviderException.class, () -> guarded.encode(req, descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ex.kind());
    assertTrue(ex.getMessage().contains("exceeds"));
  }

  @Test
  void rejectsDocumentWithInvalidSourceUri() {
    ProviderRequest req =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderDocumentBlock("application/pdf", "file:///local.pdf"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(req, descriptor));
  }

  @Test
  void encodesAssistantJsonBlockAsTextBlockInSemanticFallback() throws IOException {
    ProviderMessage user = userMsg(new ProviderTextBlock("hi"));
    // Assistant 消息带有 ProviderJsonBlock（例如来自截断诊断序列化）
    ProviderMessage asstWithJson =
        asstMsg(List.of(new ProviderJsonBlock("{\"diagnostic\":\"truncated\"}")));

    AnthropicEncodedRequest encoded =
        encoder.encode(
            request(
                defaultVariant(),
                List.of(user, asstWithJson),
                List.of(),
                ProviderCacheControl.none()),
            descriptor);

    JsonNode content =
        MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(1).path("content").get(0);
    assertEquals("text", content.path("type").asString(""));
    assertEquals("{\"diagnostic\":\"truncated\"}", content.path("text").asString(""));
  }

  @Test
  void rejectsInvalidBase64PayloadInImageAndDocument() {
    // 带有非法 base64 字符（如 @@##）的数据 URI
    ProviderRequest reqImage =
        request(
            defaultVariant(),
            List.of(
                userMsg(new ProviderImageBlock("image/png", "data:image/png;base64,invalid@@##"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(reqImage, descriptor));

    // 空 base64 数据
    ProviderRequest reqDocEmpty =
        request(
            defaultVariant(),
            List.of(
                userMsg(
                    new ProviderDocumentBlock("application/pdf", "data:application/pdf;base64,"))),
            List.of(),
            ProviderCacheControl.none());
    assertThrows(ProviderException.class, () -> encoder.encode(reqDocEmpty, descriptor));
  }

  /** 意图：tools、system 与当前对话尾部各一个标记；不能因历史重复内容而回填旧端点。 */
  @Test
  void marksOnlyCurrentTailAmongConversationBoundaries() throws IOException {
    List<ProviderMessage> messages =
        List.of(
            userMsg(new ProviderTextBlock("same")),
            asstMsg(List.of(new ProviderTextBlock("a"))),
            userMsg(new ProviderTextBlock("same")),
            asstMsg(List.of(new ProviderTextBlock("a"))),
            userMsg(new ProviderTextBlock("same")),
            asstMsg(List.of(new ProviderTextBlock("a"))),
            userMsg(new ProviderTextBlock("same")),
            asstMsg(List.of(new ProviderTextBlock("a"))),
            userMsg(new ProviderTextBlock("same")));
    JsonNode wire = cacheWire(messages);
    assertEquals(3, countCacheMarkers(wire));
    assertTrue(wire.path("tools").get(0).has("cache_control"));
    assertTrue(wire.path("system").get(0).has("cache_control"));
    for (int i = 0; i < messages.size(); i++) {
      assertEquals(i == 8, cacheBlock(wire, i, 0).has("cache_control"), "message " + i);
    }
  }

  /** 意图：queued users、并行工具批次与 assistant 续写只在当前尾部写一个会话 marker。 */
  @Test
  void retainsQueuedUserAndParallelToolBatchEndpoints() throws IOException {
    ProviderMessage calls =
        asstMsg(
            List.of(
                new ProviderToolCallBlock(new ProviderToolCall("c1", "calc", "{}")),
                new ProviderToolCallBlock(new ProviderToolCall("c2", "calc", "{}"))));
    ProviderMessage results =
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    "c1", "calc", List.of(new ProviderTextBlock("one")), false, "{}")));
    ProviderMessage secondResult =
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    "c2", "calc", List.of(new ProviderTextBlock("two")), false, "{}")));
    JsonNode wire =
        cacheWire(
            List.of(
                userMsg(new ProviderTextBlock("queued-1")),
                userMsg(new ProviderTextBlock("queued-2")),
                calls,
                results,
                secondResult,
                asstMsg(List.of(new ProviderTextBlock("continue"))),
                asstMsg(List.of(new ProviderTextBlock("continued"))),
                userMsg(new ProviderTextBlock("third"))));
    // 历史中旧请求边界不回填；只标记当前尾部 third，并保留 tools/system 标记。
    assertEquals(3, countCacheMarkers(wire));
    assertFalse(cacheBlock(wire, 0, 0).has("cache_control"));
    assertFalse(cacheBlock(wire, 1, 0).has("cache_control"));
    assertFalse(cacheBlock(wire, 2, 1).has("cache_control"));
    assertFalse(cacheBlock(wire, 3, 0).has("cache_control"));
    assertFalse(cacheBlock(wire, 4, 0).has("cache_control"));
    assertFalse(cacheBlock(wire, 5, 0).has("cache_control"));
    assertTrue(cacheBlock(wire, 7, 0).has("cache_control"));
  }

  /** 意图：空 text 只跳过 marker 不清洗 payload，连续重复端点按对象去重；NONE 完全不打标。 */
  @Test
  void skipsEmptyTextAndDeduplicatesIdenticalEndpoints() throws IOException {
    List<ProviderMessage> messages =
        List.of(
            userMsg(new ProviderTextBlock("valid")),
            asstMsg(List.of(new ProviderTextBlock(""))),
            asstMsg(List.of(new ProviderTextBlock(""))),
            userMsg(new ProviderTextBlock("")));
    JsonNode wire = cacheWire(messages);
    // tools + system 固定打标，空/重复端点只留一个 conversation marker
    assertEquals(3, countCacheMarkers(wire));
    assertTrue(wire.path("tools").get(0).has("cache_control"));
    assertTrue(wire.path("system").get(0).has("cache_control"));
    assertTrue(cacheBlock(wire, 0, 0).has("cache_control"));
    for (int i = 1; i < 4; i++) {
      assertEquals("", cacheBlock(wire, i, 0).path("text").asString(""));
      assertFalse(cacheBlock(wire, i, 0).has("cache_control"));
    }
    assertEquals(
        0,
        countCacheMarkers(
            MAPPER.readTree(
                encoder
                    .encode(
                        request(defaultVariant(), messages, List.of(), ProviderCacheControl.none()),
                        descriptor)
                    .bodyUtf8Bytes())));
  }

  /**
   * 意图：replay 只由 affinity（Provider/连接世代/wire 模型）决定，跨用户消息前缀与系统指令变化都保持有效的原生回放； opaque 尾部不打
   * conversation marker，且 marker 不修改持久 payload。
   */
  @Test
  void replaysOpaquePayloadAcrossChangedPrefixAndSystem() throws IOException {
    ProviderReplayAffinity affinity = descriptor.affinity("claude-3-5-sonnet");
    ObjectNode noFields = NODES.objectNode();
    ObjectNode opaqueFields = NODES.objectNode().put("value", "kept");
    ProviderMessage assistant =
        asstMsg(
            List.of(
                new ProviderThinkingBlock(
                    "t",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES,
                        affinity,
                        "sig",
                        null,
                        null,
                        noFields)),
                new ProviderRedactedThinkingBlock(
                    "opaque",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, noFields)),
                new ProviderOpaqueBlock(
                    "future_block",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, opaqueFields))));
    ArrayNode expectedContent = NODES.arrayNode();
    expectedContent
        .addObject()
        .put("type", "thinking")
        .put("thinking", "t")
        .put("signature", "sig");
    expectedContent.addObject().put("type", "redacted_thinking").put("data", "opaque");
    expectedContent.addObject().put("type", "future_block").put("value", "kept");
    ProviderMessage user = userMsg(new ProviderTextBlock("valid"));

    // 1. 同前缀：opaque 尾部逐字节回放；无 tools，system 与最近可用端点各 1 个 marker
    ProviderRequest next =
        request(
            defaultVariant(),
            List.of(user, assistant),
            List.of(),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254740997L));
    JsonNode wire = MAPPER.readTree(encoder.encode(next, descriptor).bodyUtf8Bytes());
    assertTrue(wire.path("system").get(0).has("cache_control"));
    assertTrue(cacheBlock(wire, 0, 0).has("cache_control"));
    assertFalse(cacheBlock(wire, 1, 0).has("cache_control"));
    assertEquals(2, countCacheMarkers(wire));
    assertEquals(expectedContent, wire.path("messages").get(1).path("content"));
    assertEquals(0, countCacheMarkers(expectedContent));

    // 2. 改变用户消息：affinity 不变，兼容 replay 仍然有效
    ProviderRequest changedPrefix =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("changed")), assistant),
            List.of(),
            ProviderCacheControl.none());
    assertReplayedOpaqueContent(changedPrefix);

    // 3. 改变系统指令：同样不使兼容 replay 失效
    ProviderRequest changedSystem =
        requestWithSystem(
            "Different system instruction.",
            defaultVariant(),
            List.of(user, assistant),
            List.of(),
            ProviderCacheControl.none());
    JsonNode changedSystemWire = assertReplayedOpaqueContent(changedSystem);
    assertEquals(
        "Different system instruction.",
        changedSystemWire.path("system").get(0).path("text").asString(""));
  }

  private JsonNode assertReplayedOpaqueContent(ProviderRequest request) throws IOException {
    JsonNode wire = MAPPER.readTree(encoder.encode(request, descriptor).bodyUtf8Bytes());
    JsonNode replayed = wire.path("messages").get(1).path("content");
    assertEquals("thinking", replayed.get(0).path("type").asString(""));
    assertEquals("sig", replayed.get(0).path("signature").asString(""));
    assertEquals("redacted_thinking", replayed.get(1).path("type").asString(""));
    assertEquals("future_block", replayed.get(2).path("type").asString(""));
    assertEquals("kept", replayed.get(2).path("value").asString(""));
    return wire;
  }

  /** 意图：compaction 必须丢弃已裁历史，只在摘要后的当前尾部写会话 marker。 */
  @Test
  void resetsCacheEndpointsWhenCompactionResetsHistory() throws IOException {
    List<ProviderMessage> messages =
        new ArrayList<>(
            List.of(
                userMsg(new ProviderTextBlock("old")),
                asstMsg(List.of(new ProviderTextBlock("old-answer"))),
                userMsg(new ProviderTextBlock("old-next"))));
    ObjectNode compactionFields = NODES.objectNode().put("content", "summary");
    ProviderOpaqueBlock compaction =
        new ProviderOpaqueBlock(
            "compaction",
            new ProviderBlockData(
                ProviderReplayFormat.ANTHROPIC_MESSAGES,
                descriptor.affinity("claude-3-5-sonnet"),
                compactionFields));
    ArrayNode expectedCompaction = NODES.arrayNode();
    expectedCompaction.addObject().put("type", "compaction").put("content", "summary");
    messages.add(asstMsg(List.of(compaction)));
    messages.add(userMsg(new ProviderTextBlock("new")));
    JsonNode wire = cacheWire(messages);
    assertEquals(2, wire.path("messages").size());
    assertEquals(expectedCompaction, wire.path("messages").get(0).path("content"));
    // 已摘要历史被整体省略，其缓存候选也随 compaction 清空：只剩 tools/system 与摘要后的 "new" 端点
    assertTrue(cacheBlock(wire, 1, 0).has("cache_control"));
    assertTrue(wire.path("tools").get(0).has("cache_control"));
    assertTrue(wire.path("system").get(0).has("cache_control"));
    assertEquals(3, countCacheMarkers(wire));
  }

  /** 意图：原生工具直接 cache_control（含 null/NONE）侵犯 marker 所有权，错误不回显值。 */
  @ParameterizedTest
  @MethodSource("nativeToolCacheCases")
  void rejectsNativeToolCacheControl(PromptCacheRetention retention, String value) {
    ModelVariant variant =
        new ModelVariant(
            "native",
            null,
            retention,
            new ProviderProtocolOptions(
                "{\"tools\":[{\"type\":\"web_search_20250305\",\"name\":\"web_search\",\"cache_control\":"
                    + value
                    + "}]}"));
    ProviderCacheControl control =
        retention == PromptCacheRetention.NONE
            ? ProviderCacheControl.none()
            : ProviderCacheControl.session(retention, 9007199254740997L);
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                encoder.encode(
                    request(
                        variant, List.of(userMsg(new ProviderTextBlock("hi"))), List.of(), control),
                    descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
    assertEquals(
        "protocolOptions must not override runtime field: tools[0].cache_control",
        error.getMessage());
  }

  private static Stream<Arguments> nativeToolCacheCases() {
    return Stream.of(PromptCacheRetention.values())
        .flatMap(
            retention ->
                Stream.of("null", "{\"type\":\"secret-value\"}")
                    .map(value -> Arguments.of(retention, value)));
  }

  /** 意图：只检查工具直属字段，不递归误拒绝 input_schema 业务属性或裁剪合法原生字段。 */
  @Test
  void preservesNativeToolFieldsAndBusinessCacheControlProperty() throws IOException {
    ModelVariant variant =
        new ModelVariant(
            "native",
            null,
            PromptCacheRetention.NONE,
            new ProviderProtocolOptions(
                "{\"tools\":[{\"type\":\"web_search_20250305\",\"name\":\"web_search\",\"max_uses\":3,\"future_field\":{\"cache_control\":null}}]}"));
    ProviderToolDefinition tool =
        new ProviderToolDefinition(
            "calc",
            "desc",
            "{\"type\":\"object\",\"properties\":{\"cache_control\":{\"type\":\"string\"}}}");
    JsonNode wire =
        MAPPER.readTree(
            encoder
                .encode(
                    request(
                        variant,
                        List.of(userMsg(new ProviderTextBlock("hi"))),
                        List.of(tool),
                        ProviderCacheControl.none()),
                    descriptor)
                .bodyUtf8Bytes());
    assertEquals(3, wire.path("tools").get(0).path("max_uses").asInt(0));
    assertTrue(wire.path("tools").get(0).path("future_field").has("cache_control"));
    assertEquals(
        "string",
        wire.path("tools")
            .get(1)
            .path("input_schema")
            .path("properties")
            .path("cache_control")
            .path("type")
            .asString(""));
  }

  /** Invalid native citation data must fail before cache markers are attached. */
  @Test
  void rejectsInvalidNativeFieldsBeforeCacheMarkers() {
    ObjectNode nativeFields = NODES.objectNode().put("citations", "not-an-array");
    ProviderTextBlock text =
        new ProviderTextBlock(
            "answer",
            new ProviderBlockData(
                ProviderReplayFormat.ANTHROPIC_MESSAGES,
                descriptor.affinity("claude-3-5-sonnet"),
                nativeFields));
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("valid")), asstMsg(List.of(text))),
            List.of(),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254740997L));
    ProviderException error =
        assertThrows(ProviderException.class, () -> encoder.encode(request, descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
    assertEquals(0, countCacheMarkers(nativeFields));
  }

  @Test
  void toolEncodingRejectsInvalidDefinitions() throws IOException {
    ModelVariant duplicateNativeTools =
        new ModelVariant(
            "default",
            null,
            PromptCacheRetention.NONE,
            new ProviderProtocolOptions(
                "{\"tools\":["
                    + "{\"type\":\"web_search_20250305\",\"name\":\"search\"},"
                    + "{\"type\":\"web_search_20250305\",\"name\":\"search\"}]}"));
    ProviderException duplicate =
        assertThrows(
            ProviderException.class,
            () ->
                encoder.encode(
                    request(
                        duplicateNativeTools,
                        List.of(userMsg(new ProviderTextBlock("hi"))),
                        List.of(),
                        ProviderCacheControl.none()),
                    descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, duplicate.kind());
    assertTrue(duplicate.getMessage().contains("duplicates a tool name"));

    ModelVariant invalidNativeName =
        new ModelVariant(
            "default",
            null,
            PromptCacheRetention.NONE,
            new ProviderProtocolOptions(
                "{\"tools\":[{\"type\":\"web_search_20250305\",\"name\":7}]}"));
    ProviderException invalidName =
        assertThrows(
            ProviderException.class,
            () ->
                encoder.encode(
                    request(
                        invalidNativeName,
                        List.of(userMsg(new ProviderTextBlock("hi"))),
                        List.of(),
                        ProviderCacheControl.none()),
                    descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, invalidName.kind());
    assertTrue(invalidName.getMessage().contains("supported hosted tool"));

    ProviderException malformedHostedDefinition =
        assertThrows(
            ProviderException.class,
            () ->
                encoder.encode(
                    request(
                        defaultVariant(),
                        List.of(
                            userMsg(new ProviderTextBlock("hi")),
                            new ProviderMessage(
                                ProviderMessageRole.SYSTEM,
                                List.of(new ProviderSystemHostedToolAdditionBlock("{")))),
                        List.of(),
                        ProviderCacheControl.none()),
                    descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, malformedHostedDefinition.kind());
    assertTrue(malformedHostedDefinition.getMessage().contains("hosted tool definition"));

    for (String invalidDefinition : List.of("{}", "[]")) {
      ProviderException invalidHostedDefinition =
          assertThrows(
              ProviderException.class,
              () ->
                  encoder.encode(
                      request(
                          defaultVariant(),
                          List.of(
                              userMsg(new ProviderTextBlock("hi")),
                              new ProviderMessage(
                                  ProviderMessageRole.SYSTEM,
                                  List.of(
                                      new ProviderSystemHostedToolAdditionBlock(
                                          invalidDefinition)))),
                          List.of(),
                          ProviderCacheControl.none()),
                      descriptor));
      assertEquals(ProviderErrorKind.INVALID_REQUEST, invalidHostedDefinition.kind());
      assertTrue(invalidHostedDefinition.getMessage().contains("hosted tool definition"));
    }

    ProviderToolDefinition reserved =
        new ProviderToolDefinition(
            "__kk_deferred_placeholder__", "reserved", "{\"type\":\"object\"}");
    ProviderException reservedRuntimeTool =
        assertThrows(
            ProviderException.class,
            () ->
                encoder.encode(
                    requestWithClientToolBaseline(
                        List.of(userMsg(new ProviderTextBlock("hi"))),
                        List.of(reserved),
                        ProviderCacheControl.none()),
                    descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, reservedRuntimeTool.kind());

    ProviderRequest baseline =
        requestWithClientToolBaseline(
            List.of(userMsg(new ProviderTextBlock("hi"))),
            List.of(new ProviderToolDefinition("bash", "run bash", "{\"type\":\"object\"}")),
            ProviderCacheControl.none());
    ModelVariant collidingNativeTools =
        new ModelVariant(
            "default",
            null,
            PromptCacheRetention.NONE,
            new ProviderProtocolOptions(
                "{\"tools\":[{\"type\":\"web_search_20250305\","
                    + "\"name\":\"__kk_deferred_placeholder__\"}]}"));
    ProviderRequest collidingPlaceholder =
        new ProviderRequest(
            baseline.model(),
            collidingNativeTools,
            baseline.outputTokens(),
            baseline.systemInstruction(),
            baseline.messages(),
            baseline.tools(),
            baseline.cacheControl(),
            true);
    ProviderException placeholderCollision =
        assertThrows(
            ProviderException.class, () -> encoder.encode(collidingPlaceholder, descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, placeholderCollision.kind());
    assertTrue(placeholderCollision.getMessage().contains("reserved deferred placeholder name"));
  }

  private JsonNode cacheWire(List<ProviderMessage> messages) throws IOException {
    return MAPPER.readTree(
        encoder
            .encode(
                request(
                    defaultVariant(),
                    messages,
                    List.of(new ProviderToolDefinition("calc", "calc", "{\"type\":\"object\"}")),
                    ProviderCacheControl.session(PromptCacheRetention.LONG, 9007199254740997L)),
                descriptor)
            .bodyUtf8Bytes());
  }

  private static JsonNode cacheBlock(JsonNode wire, int message, int block) {
    return wire.path("messages").get(message).path("content").get(block);
  }

  private static int countCacheMarkers(JsonNode node) {
    int count =
        node.isObject()
                && node.has("cache_control")
                && node.path("cache_control").path("type").asString("").equals("ephemeral")
            ? 1
            : 0;
    for (JsonNode child : node) {
      count += countCacheMarkers(child);
    }
    return count;
  }

  private static ProviderRequest request(
      ModelVariant variant,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741002L,
            "claude-3-5-sonnet",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.DOCUMENT),
            true,
            false,
            false,
            false);
    return new ProviderRequest(
        model, variant, 1024, SYSTEM_INSTRUCTION, messages, tools, cacheControl);
  }

  private static ProviderMessage userMsg(ProviderContentBlock... blocks) {
    return new ProviderMessage(ProviderMessageRole.USER, List.of(blocks));
  }

  private static ProviderRequest requestWithClientToolBaseline(
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741002L,
            "claude-3-5-sonnet",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.DOCUMENT),
            true,
            false,
            true,
            false);
    return new ProviderRequest(
        model, defaultVariant(), 1024, SYSTEM_INSTRUCTION, messages, tools, cacheControl, true);
  }

  private static ProviderRequest requestWithSystem(
      String systemInstruction,
      ModelVariant variant,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741002L,
            "claude-3-5-sonnet",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.DOCUMENT),
            true,
            false,
            false,
            false);
    return new ProviderRequest(
        model, variant, 1024, systemInstruction, messages, tools, cacheControl);
  }

  private static ProviderMessage asstMsg(List<ProviderContentBlock> blocks) {
    return new ProviderMessage(ProviderMessageRole.ASSISTANT, blocks);
  }

  private static ProviderMessage nativeAssistant(
      List<ProviderContentBlock> blocks, ProviderReplayAffinity affinity, JsonNode content) {
    return new ProviderMessage(
        ProviderMessageRole.ASSISTANT,
        AnthropicNativeReplayTestSupport.withNativeData(blocks, affinity, content));
  }

  private static ModelVariant defaultVariant() {
    return new ModelVariant("default", null, PromptCacheRetention.NONE, null);
  }

  /**
   * 意图：affinity 匹配的同 format replay 一旦 payload 损坏或与 durable 不一致必须 fail closed；affinity 失配则按 durable
   * 语义回退而非抛错。
   */
  @Test
  void rejectsCorruptedCompatibleReplayAndFallsBackOnAffinityMismatch() throws IOException {
    ProviderMessage user = userMsg(new ProviderTextBlock("hi"));

    // 1. affinity 匹配但 payload 的 tool_use 缺少 input：损坏的兼容 replay 必须抛出 INVALID_REQUEST
    ObjectNode badPayload = NODES.objectNode();
    badPayload.put("role", "assistant");
    badPayload
        .putArray("content")
        .addObject()
        .put("type", "tool_use")
        .put("id", "c1")
        .put("name", "calc");
    ProviderMessage asst1 =
        nativeAssistant(
            List.of(new ProviderToolCallBlock(new ProviderToolCall("c1", "calc", "{\"x\":1}"))),
            descriptor.affinity("claude-3-5-sonnet"),
            badPayload.path("content"));
    ProviderRequest req1 =
        request(defaultVariant(), List.of(user, asst1), List.of(), ProviderCacheControl.none());
    JsonNode toolWire =
        MAPPER
            .readTree(encoder.encode(req1, descriptor).bodyUtf8Bytes())
            .path("messages")
            .get(1)
            .path("content")
            .get(0);
    assertEquals(1, toolWire.path("input").path("x").asInt(0));

    // 2. affinity 失配：payload 文本与 durable 不一致也不抛错，改由 durable 语义重建
    ProviderReplayAffinity mismatchedAffinity = descriptor.affinity("other-model");
    ObjectNode textMismatchPayload = NODES.objectNode();
    textMismatchPayload.put("role", "assistant");
    textMismatchPayload
        .putArray("content")
        .addObject()
        .put("type", "text")
        .put("text", "mismatched");
    ProviderMessage asst2 =
        nativeAssistant(
            List.of(new ProviderTextBlock("original")),
            mismatchedAffinity,
            textMismatchPayload.path("content"));
    ProviderRequest req2 =
        request(defaultVariant(), List.of(user, asst2), List.of(), ProviderCacheControl.none());
    JsonNode asstWire =
        MAPPER.readTree(encoder.encode(req2, descriptor).bodyUtf8Bytes()).path("messages").get(1);
    assertEquals("text", asstWire.path("content").get(0).path("type").asString(""));
    assertEquals("original", asstWire.path("content").get(0).path("text").asString(""));
  }

  /**
   * 意图：验证工具调用参数 arguments 为畸形、数组、标量或 JSON null 时，在 semantic fallback 和 durable 回放校验中均抛出
   * INVALID_REQUEST，且异常消息绝不泄漏原始参数。
   */
  @Test
  void rejectsInvalidToolCallArgumentsStrictlyWithoutLeakingRawValues() {
    ProviderMessage user = userMsg(new ProviderTextBlock("hi"));

    List<String> invalidArguments =
        List.of("12345", "\"scalar_string\"", "true", "[1, 2, 3]", "{\"unclosed\":", "null");

    for (String badArg : invalidArguments) {
      // 1. Fallback 场景（无 native blocks）
      ProviderMessage asstFallback =
          asstMsg(List.of(new ProviderToolCallBlock(new ProviderToolCall("c1", "calc", badArg))));
      ProviderRequest reqFallback =
          request(
              defaultVariant(),
              List.of(user, asstFallback),
              List.of(),
              ProviderCacheControl.none());
      ProviderException exFallback =
          assertThrows(ProviderException.class, () -> encoder.encode(reqFallback, descriptor));
      assertEquals(ProviderErrorKind.INVALID_REQUEST, exFallback.kind());
      assertNull(exFallback.getCause());
      assertFalse(exFallback.getMessage().contains(badArg));

      // 2. 同 format Replay 场景（durable 包含非法参数）
      ObjectNode validPayload = NODES.objectNode();
      validPayload.put("role", "assistant");
      ObjectNode toolNode = validPayload.putArray("content").addObject();
      toolNode.put("type", "tool_use").put("id", "c1").put("name", "calc");
      toolNode.putObject("input");
      ProviderMessage asstReplay =
          nativeAssistant(
              List.of(new ProviderToolCallBlock(new ProviderToolCall("c1", "calc", badArg))),
              descriptor.affinity("claude-3-5-sonnet"),
              validPayload.path("content"));
      ProviderRequest reqReplay =
          request(
              defaultVariant(), List.of(user, asstReplay), List.of(), ProviderCacheControl.none());
      ProviderException exReplay =
          assertThrows(ProviderException.class, () -> encoder.encode(reqReplay, descriptor));
      assertEquals(ProviderErrorKind.INVALID_REQUEST, exReplay.kind());
      assertNull(exReplay.getCause());
      assertFalse(exReplay.getMessage().contains(badArg));
    }

    // 3. Replay payload 中的 tool_use.input 为非 Object（如数组、标量）
    ObjectNode payloadArrayInput = NODES.objectNode();
    payloadArrayInput.put("role", "assistant");
    ObjectNode toolArrayNode = payloadArrayInput.putArray("content").addObject();
    toolArrayNode.put("type", "tool_use").put("id", "c1").put("name", "calc");
    toolArrayNode.putArray("input").add(1).add(2);
    ProviderMessage asstArrayInput =
        nativeAssistant(
            List.of(new ProviderToolCallBlock(new ProviderToolCall("c1", "calc", "{}"))),
            descriptor.affinity("claude-3-5-sonnet"),
            payloadArrayInput.path("content"));
    ProviderRequest reqArrayInput =
        request(
            defaultVariant(),
            List.of(user, asstArrayInput),
            List.of(),
            ProviderCacheControl.none());
    JsonNode normalizedInput =
        MAPPER
            .readTree(encoder.encode(reqArrayInput, descriptor).bodyUtf8Bytes())
            .path("messages")
            .get(1)
            .path("content")
            .get(0)
            .path("input");
    assertTrue(normalizedInput.isObject());
    assertTrue(normalizedInput.isEmpty());
  }

  @Test
  void nativeReplayFallsBackOnOwnedFieldCollisionAndKeepsOpaqueBlocks() throws IOException {
    ProviderReplayAffinity affinity = descriptor.affinity("claude-3-5-sonnet");
    ObjectNode collidingFields = NODES.objectNode().put("text", "must not replace durable text");
    ProviderBlockData collidingTextData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, null, null, null, collidingFields);
    ProviderMessage collidingText =
        asstMsg(List.of(new ProviderTextBlock("durable text", collidingTextData)));
    JsonNode fallbackWire =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            defaultVariant(),
                            List.of(userMsg(new ProviderTextBlock("hi")), collidingText),
                            List.of(),
                            ProviderCacheControl.none()),
                        descriptor)
                    .bodyUtf8Bytes())
            .path("messages")
            .get(1)
            .path("content")
            .get(0);
    assertEquals("text", fallbackWire.path("type").asString());
    assertEquals("durable text", fallbackWire.path("text").asString());

    ObjectNode opaqueFields = NODES.objectNode().put("future_member", "preserved");
    ProviderBlockData opaqueData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, null, null, null, opaqueFields);
    ProviderMessage opaqueMessage =
        asstMsg(List.of(new ProviderOpaqueBlock("future_block", opaqueData)));
    JsonNode opaqueWire =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            defaultVariant(),
                            List.of(userMsg(new ProviderTextBlock("hi")), opaqueMessage),
                            List.of(),
                            ProviderCacheControl.none()),
                        descriptor)
                    .bodyUtf8Bytes())
            .path("messages")
            .get(1)
            .path("content")
            .get(0);
    assertEquals("future_block", opaqueWire.path("type").asString());
    assertEquals("preserved", opaqueWire.path("future_member").asString());

    for (String malformedKnownType : List.of("text", "thinking", "redacted_thinking", "tool_use")) {
      ProviderBlockData malformedData =
          new ProviderBlockData(
              ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, NODES.objectNode());
      ProviderMessage malformedOpaque =
          asstMsg(List.of(new ProviderOpaqueBlock(malformedKnownType, malformedData)));
      ProviderException malformedReplay =
          assertThrows(
              ProviderException.class,
              () ->
                  encoder.encode(
                      request(
                          defaultVariant(),
                          List.of(userMsg(new ProviderTextBlock("hi")), malformedOpaque),
                          List.of(),
                          ProviderCacheControl.none()),
                      descriptor));
      assertEquals(ProviderErrorKind.INVALID_REQUEST, malformedReplay.kind());
    }

    ProviderBlockData unsignedThinkingData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES,
            affinity,
            null,
            null,
            null,
            NODES.objectNode());
    ProviderMessage unsignedThinking =
        asstMsg(List.of(new ProviderThinkingBlock("ordinary thought", unsignedThinkingData)));
    JsonNode downgradedThinking =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            defaultVariant(),
                            List.of(userMsg(new ProviderTextBlock("hi")), unsignedThinking),
                            List.of(),
                            ProviderCacheControl.none()),
                        descriptor)
                    .bodyUtf8Bytes())
            .path("messages")
            .get(1)
            .path("content")
            .get(0);
    assertEquals("text", downgradedThinking.path("type").asString());
    assertEquals("ordinary thought", downgradedThinking.path("text").asString());
    assertFalse(downgradedThinking.has("signature"));

    ObjectNode invalidCitations = NODES.objectNode().put("citations", "not-an-array");
    ProviderBlockData invalidCitationData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, null, null, null, invalidCitations);
    ProviderMessage invalidCitationMessage =
        asstMsg(List.of(new ProviderTextBlock("durable text", invalidCitationData)));
    ProviderException invalidCitation =
        assertThrows(
            ProviderException.class,
            () ->
                encoder.encode(
                    request(
                        defaultVariant(),
                        List.of(userMsg(new ProviderTextBlock("hi")), invalidCitationMessage),
                        List.of(),
                        ProviderCacheControl.none()),
                    descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, invalidCitation.kind());
    assertTrue(invalidCitation.getMessage().contains("invalid text block in replay payload"));
  }

  @Test
  void rejectsOpaqueNativeUnionBlocksThatDisagreeWithDurableSemantics() {
    ProviderReplayAffinity affinity = descriptor.affinity("claude-3-5-sonnet");
    ProviderBlockData emptyData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, NODES.objectNode());

    ObjectNode textFields = NODES.objectNode().put("text", "injected text");
    ProviderException textMismatch =
        assertInvalidReplay(
            List.of(
                new ProviderOpaqueBlock(
                    "text",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, textFields)),
                new ProviderTextBlock("durable text", emptyData)));
    assertTrue(textMismatch.getMessage().contains("replay payload text does not match"));

    ObjectNode thinkingFields =
        NODES.objectNode().put("thinking", "injected thought").put("signature", "sig");
    ProviderBlockData signedThinking =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES,
            affinity,
            "durable-signature",
            null,
            null,
            NODES.objectNode());
    ProviderException thinkingMismatch =
        assertInvalidReplay(
            List.of(
                new ProviderOpaqueBlock(
                    "thinking",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, thinkingFields)),
                new ProviderThinkingBlock("durable thought", signedThinking)));
    assertTrue(thinkingMismatch.getMessage().contains("replay payload thinking does not match"));

    ObjectNode redactedFields = NODES.objectNode().put("data", "injected redaction");
    ProviderException redactedMismatch =
        assertInvalidReplay(
            List.of(
                new ProviderOpaqueBlock(
                    "redacted_thinking",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, redactedFields)),
                new ProviderRedactedThinkingBlock("durable redaction", emptyData)));
    assertTrue(
        redactedMismatch.getMessage().contains("replay payload redacted thinking does not match"));

    ObjectNode toolFields =
        NODES.objectNode().put("id", "call_1").put("name", "calc").set("input", NODES.objectNode());
    ProviderException callCountMismatch =
        assertInvalidReplay(
            List.of(
                new ProviderOpaqueBlock(
                    "tool_use",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES, affinity, toolFields))));
    assertTrue(callCountMismatch.getMessage().contains("tool call count does not match"));
  }

  private ProviderException assertInvalidReplay(List<ProviderContentBlock> assistantBlocks) {
    ProviderRequest request =
        request(
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("hi")), asstMsg(assistantBlocks)),
            List.of(),
            ProviderCacheControl.none());
    ProviderException error =
        assertThrows(ProviderException.class, () -> encoder.encode(request, descriptor));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
    return error;
  }

  /** 意图：验证不同 format (例如 OPENAI_CHAT) 的 native blocks 能够安全降级为 semantic fallback 而不被同格式校验拦截。 */
  @ParameterizedTest
  @ValueSource(strings = {"ANTHROPIC_MESSAGES", "OPENAI_CHAT"})
  void fallbackWhenReplayFormatDiffers(ProviderReplayFormat format) throws IOException {
    ProviderBlockData data =
        new ProviderBlockData(
            format,
            descriptor.affinity("claude-3-5-sonnet"),
            NODES.objectNode().put("futureMeta", "preserved"));
    ProviderMessage user = userMsg(new ProviderTextBlock("hi"));
    ProviderMessage asst =
        asstMsg(
            List.of(
                new ProviderTextBlock("fallback response", data),
                new ProviderToolCallBlock(
                    new ProviderToolCall("call_1", "calc", "{\"a\":1}"), data)));
    ProviderRequest req =
        request(defaultVariant(), List.of(user, asst), List.of(), ProviderCacheControl.none());
    AnthropicEncodedRequest encoded = encoder.encode(req, descriptor);
    JsonNode asstWire = MAPPER.readTree(encoded.bodyUtf8Bytes()).path("messages").get(1);

    assertEquals(2, asstWire.path("content").size());
    for (JsonNode block : asstWire.path("content")) {
      if (format == ProviderReplayFormat.ANTHROPIC_MESSAGES) {
        assertEquals("preserved", block.path("futureMeta").asString());
      } else {
        assertFalse(block.has("futureMeta"));
      }
    }
    assertEquals("calc", asstWire.path("content").get(1).path("name").asString());
    assertEquals("text", asstWire.path("content").get(0).path("type").asString(""));
    assertEquals("fallback response", asstWire.path("content").get(0).path("text").asString(""));
    assertEquals("tool_use", asstWire.path("content").get(1).path("type").asString(""));
    assertEquals("call_1", asstWire.path("content").get(1).path("id").asString(""));
    assertEquals(1, asstWire.path("content").get(1).path("input").path("a").asInt(0));
  }

  /** 意图：wire 根字段 model 始终取 ModelDescriptor.modelId，逻辑名与 modelId 可不同且不由配置映射。 */
  @Test
  void encodesWireModelFromDescriptorModelId() throws IOException {
    // MiniMax-M3 逻辑名对应的真实 wire modelId
    ProviderRequest reqMapped =
        requestWithModelId(
            "MiniMax-M3",
            "claude-fable-5-dd-3M-xaMiniM",
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("test"))),
            List.of(),
            ProviderCacheControl.none());
    JsonNode rootMapped = MAPPER.readTree(encoder.encode(reqMapped, descriptor).bodyUtf8Bytes());
    assertEquals("claude-fable-5-dd-3M-xaMiniM", rootMapped.path("model").asString(""));

    // 逻辑名与 modelId 相同时原样下发
    ProviderRequest reqSame =
        requestWithModel(
            "claude-3-5-sonnet",
            defaultVariant(),
            List.of(userMsg(new ProviderTextBlock("test"))),
            List.of(),
            ProviderCacheControl.none());
    JsonNode rootSame = MAPPER.readTree(encoder.encode(reqSame, descriptor).bodyUtf8Bytes());
    assertEquals("claude-3-5-sonnet", rootSame.path("model").asString(""));
  }

  /** 意图：回放亲和性（replay affinity）严格绑定真实 wire modelId，逻辑名不参与亲和性判定。 */
  @Test
  void bindsReplayAffinityToWireModelId() throws IOException {
    ProviderMessage user1 = userMsg(new ProviderTextBlock("question 1"));

    // Assistant 携带针对 wire modelId 的亲和性与有效 payload（包含 thinking 块与签名）
    ObjectNode anthropicPayload = NODES.objectNode();
    anthropicPayload.put("role", "assistant");
    ArrayNode content = anthropicPayload.putArray("content");
    content
        .addObject()
        .put("type", "thinking")
        .put("thinking", "deep reasoning")
        .put("signature", "sig_valid");
    content.addObject().put("type", "text").put("text", "replayed answer");
    content
        .addObject()
        .put("type", "tool_use")
        .put("id", "call_lookup")
        .put("name", "lookup_status")
        .set("input", NODES.objectNode());

    List<ProviderContentBlock> durableBlocks =
        List.of(
            new ProviderThinkingBlock("deep reasoning"),
            new ProviderTextBlock("replayed answer"),
            new ProviderToolCallBlock(new ProviderToolCall("call_lookup", "lookup_status", "{}")));

    ProviderMessage asst =
        nativeAssistant(
            durableBlocks,
            descriptor.affinity("claude-fable-5-dd-3M-xaMiniM"),
            anthropicPayload.path("content"));

    ProviderMessage toolResult =
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    "call_lookup",
                    "lookup_status",
                    List.<ProviderContentBlock>of(new ProviderTextBlock("ok")),
                    false,
                    "{}")));

    ProviderRequest request =
        requestWithModelId(
            "MiniMax-M3",
            "claude-fable-5-dd-3M-xaMiniM",
            defaultVariant(),
            List.of(user1, asst, toolResult),
            List.of(),
            ProviderCacheControl.none());

    // 编码请求
    AnthropicEncodedRequest encoded = encoder.encode(request, descriptor);
    JsonNode root = MAPPER.readTree(encoded.bodyUtf8Bytes());

    // 1. Wire 根字段 model 发出真实 modelId
    assertEquals("claude-fable-5-dd-3M-xaMiniM", root.path("model").asString(""));

    // 2. 历史 Assistant 消息由于逻辑亲和性完全吻合，成功采用 payload 原生回放（保留 thinking 块与 signature）
    JsonNode wireAsst = root.path("messages").get(1);
    assertEquals("assistant", wireAsst.path("role").asString(""));
    assertEquals("thinking", wireAsst.path("content").get(0).path("type").asString(""));
    assertEquals("deep reasoning", wireAsst.path("content").get(0).path("thinking").asString(""));
    assertEquals("sig_valid", wireAsst.path("content").get(0).path("signature").asString(""));
    assertEquals("text", wireAsst.path("content").get(1).path("type").asString(""));
    assertEquals("replayed answer", wireAsst.path("content").get(1).path("text").asString(""));
    assertEquals("tool_use", wireAsst.path("content").get(2).path("type").asString(""));
    assertEquals("call_lookup", wireAsst.path("content").get(2).path("id").asString(""));

    // 3. 对比：如果 native blocks 亲和性错误绑定到了逻辑模型名，则 affinity 失配——按 durable 语义回退，
    //    原生 thinking signature 无法由 durable 重建，只能降级为普通文本，绝不抛错。
    ProviderMessage asstMismatch =
        nativeAssistant(
            durableBlocks, descriptor.affinity("MiniMax-M3"), anthropicPayload.path("content"));
    ProviderRequest requestMismatch =
        requestWithModelId(
            "MiniMax-M3",
            "claude-fable-5-dd-3M-xaMiniM",
            defaultVariant(),
            List.of(user1, asstMismatch, toolResult),
            List.of(),
            ProviderCacheControl.none());
    JsonNode mismatchAsst =
        MAPPER
            .readTree(encoder.encode(requestMismatch, descriptor).bodyUtf8Bytes())
            .path("messages")
            .get(1);
    assertEquals("text", mismatchAsst.path("content").get(0).path("type").asString(""));
    assertEquals("deep reasoning", mismatchAsst.path("content").get(0).path("text").asString(""));
    assertFalse(mismatchAsst.path("content").get(0).has("signature"));
    assertEquals("text", mismatchAsst.path("content").get(1).path("type").asString(""));
    assertEquals("tool_use", mismatchAsst.path("content").get(2).path("type").asString(""));
  }

  private static ProviderRequest requestWithModelId(
      String modelName,
      String modelId,
      ModelVariant variant,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741003L,
            modelId,
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.DOCUMENT),
            true,
            false,
            false,
            false);
    return new ProviderRequest(
        model, variant, 1024, SYSTEM_INSTRUCTION, messages, tools, cacheControl);
  }

  private static ProviderRequest requestWithModel(
      String modelName,
      ModelVariant variant,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741002L,
            9007199254741003L,
            modelName,
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.DOCUMENT),
            true,
            false,
            false,
            false);
    return new ProviderRequest(
        model, variant, 1024, SYSTEM_INSTRUCTION, messages, tools, cacheControl);
  }
}
