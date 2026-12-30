package fun.fengwk.kkstudio.harness.model.provider.impl.openai;

import static fun.fengwk.kkstudio.harness.model.provider.impl.openai.OpenAiGoldenSupport.assertGolden;
import static fun.fengwk.kkstudio.harness.model.provider.impl.openai.OpenAiGoldenSupport.renderStream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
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
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.ProviderVideoBlock;
import fun.fengwk.kkstudio.harness.model.provider.impl.ScriptedProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.ServerSentEvent;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 守护 OpenAI Chat 与 Responses 协议实际请求体和流式终态的完整文本。
 *
 * <p>锁定请求字段顺序、增量序列、block 顺序、replay metadata、用量与错误文案。
 */
class OpenAiProviderGoldenTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private static final ModelVariant PLAIN_VARIANT =
      new ModelVariant("default", null, PromptCacheRetention.NONE, null);

  private static final ProviderDescriptor CHAT_DESCRIPTOR =
      new ProviderDescriptor(
          "openai",
          ProviderType.OPENAI,
          "https://api.openai.com/v1",
          new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));

  private static final ProviderDescriptor RESPONSES_DESCRIPTOR =
      new ProviderDescriptor(
          "openai_test",
          ProviderType.OPENAI_RESPONSES,
          "https://api.openai.com/v1",
          new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));

  private static final ModelDescriptor CHAT_MODEL =
      new ModelDescriptor(
          9007199254740997L,
          9007199254741011L,
          "gpt-4o",
          Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE),
          true,
          true,
          false,
          false);

  private static final ModelDescriptor RESPONSES_MODEL =
      new ModelDescriptor(
          9007199254741019L,
          9007199254741012L,
          "gpt-5.4-mini",
          Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE),
          true,
          true,
          false,
          false);

  private static ModelVariant variant(
      String id, String effort, PromptCacheRetention retention, String protocolOptions) {
    return new ModelVariant(
        id,
        effort,
        retention,
        protocolOptions == null ? null : new ProviderProtocolOptions(protocolOptions));
  }

  private static ModelVariant plainVariant() {
    return PLAIN_VARIANT;
  }

  private static ProviderRequest chatRequest(
      ModelVariant variant,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    return new ProviderRequest(
        CHAT_MODEL, variant, 1024, "You are helpful.", messages, tools, cacheControl);
  }

  private static ProviderRequest responsesRequest(
      ModelVariant variant,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      ProviderCacheControl cacheControl) {
    return new ProviderRequest(
        RESPONSES_MODEL, variant, 1024, "You are helpful.", messages, tools, cacheControl);
  }

  private static ProviderMessage user(String text) {
    return new ProviderMessage(ProviderMessageRole.USER, List.of(new ProviderTextBlock(text)));
  }

  private static ProviderToolDefinition tool(String name) {
    return new ProviderToolDefinition(
        name,
        "Look things up.",
        "{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}},\"required\":[\"q\"]}");
  }

  private static String chatEncoding(ProviderRequest request) {
    return new String(
        ScriptedProvider.requestBody(CHAT_DESCRIPTOR, request), StandardCharsets.UTF_8);
  }

  private static String responsesEncoding(ProviderRequest request) {
    return new String(
        ScriptedProvider.requestBody(RESPONSES_DESCRIPTOR, request), StandardCharsets.UTF_8);
  }

  private static String chatFailure(ProviderRequest request) {
    ProviderException error =
        assertThrows(
            ProviderException.class, () -> ScriptedProvider.requestBody(CHAT_DESCRIPTOR, request));
    return error.kind().name() + "|" + error.getMessage();
  }

  private static String responsesFailure(ProviderRequest request) {
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () -> ScriptedProvider.requestBody(RESPONSES_DESCRIPTOR, request));
    return error.kind().name() + "|" + error.getMessage();
  }

  private static String chatStream(List<String> frames) {
    ProviderRequest request =
        chatRequest(
            plainVariant(),
            List.of(user("Hello")),
            List.of(tool("lookup")),
            ProviderCacheControl.none());
    List<ServerSentEvent> sse = new ArrayList<>();
    for (String frame : frames) {
      sse.add(new ServerSentEvent(null, frame));
    }
    var handler =
        ScriptedProvider.call(CHAT_DESCRIPTOR, request, sse.toArray(new ServerSentEvent[0]));
    if (!handler.errors().isEmpty()) {
      throw handler.errors().get(0);
    }
    return renderStream(handler.events(), handler.completions().get(0).response());
  }

  private static String responsesStream(List<ObjectNode> frames) {
    ProviderRequest request =
        responsesRequest(
            plainVariant(),
            List.of(user("Hello")),
            List.of(tool("lookup")),
            ProviderCacheControl.none());
    List<ServerSentEvent> sse = new ArrayList<>();
    for (ObjectNode frame : frames) {
      sse.add(new ServerSentEvent(null, frame.toString()));
    }
    var handler =
        ScriptedProvider.call(RESPONSES_DESCRIPTOR, request, sse.toArray(new ServerSentEvent[0]));
    if (!handler.errors().isEmpty()) {
      throw handler.errors().get(0);
    }
    return renderStream(handler.events(), handler.completions().get(0).response());
  }

  private static ObjectNode frame(String json) {
    return (ObjectNode) MAPPER.readTree(json);
  }

  /** 纯文本请求：system 前导消息、默认 variant、无工具、无缓存。 */
  @Test
  void chatPlainRequest() {
    assertGolden(
        "chat-plain",
        chatEncoding(
            chatRequest(
                plainVariant(), List.of(user("Hello")), List.of(), ProviderCacheControl.none())));
  }

  /** 工具 + 三档缓存留存：守护 prompt_cache_key/retention 的写入位置与顺序。 */
  @Test
  void chatToolsWithCacheRetentions() {
    assertGolden(
        "chat-tools-cache-short",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(user("Hello")),
                List.of(tool("lookup")),
                ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741028L))));
    assertThrows(
        ProviderException.class,
        () ->
            chatEncoding(
                chatRequest(
                    plainVariant(),
                    List.of(user("Hello")),
                    List.of(tool("lookup"), tool("search")),
                    ProviderCacheControl.session(PromptCacheRetention.LONG, 9007199254741029L))));
    assertGolden(
        "chat-tools-cache-none",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(user("Hello")),
                List.of(tool("lookup")),
                ProviderCacheControl.none())));
  }

  /** reasoning 参数：声明 effort、显式 off、native 自带 thinking 与非推理模型。 */
  @Test
  void chatReasoningParameters() {
    assertGolden(
        "chat-reasoning-high",
        chatEncoding(
            chatRequest(
                variant("high", "high", PromptCacheRetention.NONE, null),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-reasoning-off",
        chatEncoding(
            chatRequest(
                variant("off", "off", PromptCacheRetention.NONE, null),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-reasoning-native-thinking",
        chatEncoding(
            chatRequest(
                variant(
                    "plain",
                    null,
                    PromptCacheRetention.NONE,
                    "{\"thinking\":{\"type\":\"enabled\"}}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-reasoning-conflict",
        chatFailure(
            chatRequest(
                variant(
                    "high", "high", PromptCacheRetention.NONE, "{\"reasoning_effort\":\"low\"}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** native protocolOptions：无损并入官方字段并合并 stream_options / tools 容器。 */
  @Test
  void chatNativeProtocolOptions() {
    assertGolden(
        "chat-native-merge",
        chatEncoding(
            chatRequest(
                variant(
                    "native",
                    null,
                    PromptCacheRetention.NONE,
                    "{\"temperature\":0.25,\"stream_options\":{\"chunk_include\":true},"
                        + "\"tools\":[],\"metadata\":{\"tenant\":\"t1\"}}"),
                List.of(user("Hello")),
                List.of(tool("lookup")),
                ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741030L))));
    assertGolden(
        "chat-native-runtime-field",
        chatFailure(
            chatRequest(
                variant("native", null, PromptCacheRetention.NONE, "{\"messages\":[]}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-native-legacy-tools",
        chatFailure(
            chatRequest(
                variant("native", null, PromptCacheRetention.NONE, "{\"function_call\":{}}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-native-multi-choice",
        chatFailure(
            chatRequest(
                variant("native", null, PromptCacheRetention.NONE, "{\"n\":2}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-native-include-usage",
        chatFailure(
            chatRequest(
                variant(
                    "native",
                    null,
                    PromptCacheRetention.NONE,
                    "{\"stream_options\":{\"include_usage\":false}}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** 用户消息的多种内容块：parts 数组、音频 data URI 与视频拒绝。 */
  @Test
  void chatUserContentBlocks() {
    assertGolden(
        "chat-user-parts",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(
                            new ProviderTextBlock("Describe"),
                            new ProviderImageBlock("image/png", "data:image/png;base64,AAAA"),
                            new ProviderTextBlock("and"),
                            new ProviderDocumentBlock("application/pdf", "JVBERi0xLjQK")))),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-user-audio",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(
                            new ProviderTextBlock("Transcribe"),
                            new ProviderAudioBlock("audio/wav", "data:audio/wav;base64,BBBB")))),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-user-audio-url-before-video",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(
                            new ProviderAudioBlock("audio/wav", "https://e/a.wav"),
                            new ProviderVideoBlock("video/mp4", "https://e/v.mp4")))),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-user-video",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(
                            new ProviderTextBlock("Watch"),
                            new ProviderVideoBlock("video/mp4", "https://example.com/v.mp4")))),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** assistant 语义回退：文本、思考、JSON 诊断与工具调用合并到同一 wire message。 */
  @Test
  void chatAssistantSemanticFallback() {
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderThinkingBlock("reasoning"),
                new ProviderTextBlock("answer"),
                new ProviderJsonBlock("{\"note\":\"diag\"}"),
                new ProviderToolCallBlock(
                    new ProviderToolCall("call_1", "lookup", "{\"q\":\"x\"}"))));
    assertGolden(
        "chat-assistant-fallback",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(user("Hello"), assistant),
                List.of(tool("lookup")),
                ProviderCacheControl.none())));
  }

  /** assistant 原生回放：affinity 匹配时原样回放 native 字段与 audio id。 */
  @Test
  void chatAssistantNativeReplay() {
    ProviderBlockData affinityData =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_CHAT,
            CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId()),
            MAPPER.createObjectNode());
    ObjectNode messageFields =
        (ObjectNode)
            MAPPER.readTree(
                "{\"vendor_future_field\":{\"trace_id\":\"t-1\"},"
                    + "\"audio\":{\"id\":\"audio_1\"},"
                    + "\"function_call\":{\"name\":\"legacy\",\"arguments\":\"{}\"}}");
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderTextBlock("answer", affinityData),
                new ProviderOpaqueBlock(
                    "openai_chat_message",
                    new ProviderBlockData(
                        ProviderReplayFormat.OPENAI_CHAT,
                        CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId()),
                        messageFields))));
    assertGolden(
        "chat-assistant-native-replay",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(user("Hello"), assistant),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** 同亲和时拒绝与 durable 矛盾的回放，失配时仅使用语义正文。 */
  @Test
  void chatAssistantReplayMismatch() {
    assertGolden(
        "chat-assistant-replay-mismatch", chatFailure(conflictingReplay(CHAT_MODEL.modelId())));
    var fallback = MAPPER.readTree(chatEncoding(conflictingReplay("other-model")));
    assertEquals(
        MAPPER.readTree("{\"role\":\"assistant\",\"content\":\"answer\"}"),
        fallback.path("messages").get(2));
  }

  private ProviderRequest conflictingReplay(String modelId) {
    ProviderBlockData affinityData =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_CHAT,
            CHAT_DESCRIPTOR.affinity(modelId),
            MAPPER.createObjectNode());
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderTextBlock("answer", affinityData),
                new ProviderOpaqueBlock(
                    "openai_chat_message",
                    new ProviderBlockData(
                        ProviderReplayFormat.OPENAI_CHAT,
                        CHAT_DESCRIPTOR.affinity(modelId),
                        MAPPER.readTree("{\"refusal\":\"extra\"}")))));
    return chatRequest(
        plainVariant(), List.of(user("Hello"), assistant), List.of(), ProviderCacheControl.none());
  }

  /** 用户/工具消息的角色约束与非法块：错误文案与判断顺序被逐字守护。 */
  @Test
  void chatMessageShapeErrors() {
    assertGolden(
        "chat-mid-system-message",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.SYSTEM, List.of(new ProviderTextBlock("mid")))),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-tool-result-unsupported-block",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.TOOL,
                        List.of(
                            new ProviderToolResultBlock(
                                "call_1",
                                "lookup",
                                List.of(new ProviderImageBlock("image/png", "https://e/i.png")),
                                false,
                                "{}")))),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-user-audio-url",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(
                            new ProviderTextBlock("Transcribe"),
                            new ProviderAudioBlock("audio/wav", "https://e/a.wav")))),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-user-document-type",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(new ProviderDocumentBlock("text/plain", "aGVsbG8=")))),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** assistant 回放 payload 的结构错误：每类拒绝的文案与顺序被守护。 */
  @Test
  void chatReplayPayloadErrors() {
    Map<String, String> payloads = new LinkedHashMap<>();
    payloads.put("annotations-only", "{\"annotations\":[]}");
    payloads.put("blank-audio-id", "{\"audio\":{\"id\":\"\"}}");
    payloads.put("non-string-refusal", "{\"refusal\":12}");
    payloads.put("non-array-reasoning-details", "{\"reasoning_details\":5}");
    payloads.put(
        "array-arguments",
        "{\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":"
            + "{\"name\":\"f\",\"arguments\":\"[]\"}}]}");
    for (Map.Entry<String, String> payload : payloads.entrySet()) {
      ProviderBlockData affinityData =
          new ProviderBlockData(
              ProviderReplayFormat.OPENAI_CHAT,
              CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId()),
              MAPPER.createObjectNode());
      ProviderMessage assistant =
          new ProviderMessage(
              ProviderMessageRole.ASSISTANT,
              List.of(
                  new ProviderTextBlock("answer", affinityData),
                  new ProviderOpaqueBlock(
                      "openai_chat_message",
                      new ProviderBlockData(
                          ProviderReplayFormat.OPENAI_CHAT,
                          CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId()),
                          MAPPER.readTree(payload.getValue())))));
      assertGolden(
          "chat-replay-payload-error-" + payload.getKey(),
          chatFailure(
              chatRequest(
                  plainVariant(),
                  List.of(user("Hello"), assistant),
                  List.of(),
                  ProviderCacheControl.none())));
    }
  }

  /** assistant 回放 payload 的其余结构错误：tool_calls 与 audio 的每类非法形状。 */
  @Test
  void chatReplayPayloadToolShapes() {
    Map<String, String> payloads = new LinkedHashMap<>();
    payloads.put("non-object-audio", "{\"audio\":\"ref\"}");
    payloads.put("non-array-tool-calls", "{\"tool_calls\":{}}");
    payloads.put("non-object-tool-call", "{\"tool_calls\":[1]}");
    payloads.put(
        "tool-call-index",
        "{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
            + "\"type\":\"function\",\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]}");
    payloads.put(
        "blank-tool-call-id",
        "{\"tool_calls\":[{\"id\":\"\",\"type\":\"function\","
            + "\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]}");
    payloads.put(
        "missing-tool-call-type",
        "{\"tool_calls\":[{\"id\":\"c1\","
            + "\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]}");
    payloads.put(
        "missing-tool-function", "{\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\"}]}");
    payloads.put(
        "blank-tool-name",
        "{\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\","
            + "\"function\":{\"name\":\" \",\"arguments\":\"{}\"}}]}");
    payloads.put(
        "blank-tool-arguments",
        "{\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\","
            + "\"function\":{\"name\":\"f\",\"arguments\":\"\"}}]}");
    for (Map.Entry<String, String> payload : payloads.entrySet()) {
      assertGolden(
          "chat-replay-shape-" + payload.getKey(),
          chatFailure(
              chatRequest(
                  plainVariant(),
                  List.of(user("Hello"), chatReplayAssistant(payload.getValue())),
                  List.of(),
                  ProviderCacheControl.none())));
    }
  }

  /** 回放 payload 与 durable 语义不一致：文本、思考与工具调用分别拒绝。 */
  @Test
  void chatReplayDurableMismatches() {
    assertGolden(
        "chat-replay-text-mismatch",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(user("Hello"), chatReplayAssistant("{\"refusal\":\"extra\"}")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-replay-thinking-mismatch",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(user("Hello"), chatReplayAssistant("{\"reasoning_content\":\"other\"}")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-replay-tool-count-mismatch",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    chatReplayAssistant(
                        "{\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                            + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]}")),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** 回放不适用的 native 事实一律退回语义编码，不拒绝整个请求。 */
  @Test
  void chatReplayFallbacks() {
    ProviderReplayAffinity chatAffinity = CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId());
    assertGolden(
        "chat-replay-plain-durable",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    new ProviderMessage(
                        ProviderMessageRole.ASSISTANT, List.of(new ProviderTextBlock("answer")))),
                List.of(),
                ProviderCacheControl.none())));
    ProviderBlockData foreignProtocol =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_RESPONSES,
            RESPONSES_DESCRIPTOR.affinity(RESPONSES_MODEL.modelId()),
            MAPPER.createObjectNode());
    assertGolden(
        "chat-replay-foreign-protocol",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    new ProviderMessage(
                        ProviderMessageRole.ASSISTANT,
                        List.of(new ProviderTextBlock("answer", foreignProtocol)))),
                List.of(),
                ProviderCacheControl.none())));
    ProviderBlockData conflictingFields =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_CHAT,
            chatAffinity,
            MAPPER.readTree("{\"role\":\"other\"}"));
    assertGolden(
        "chat-replay-conflicting-fields",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    new ProviderMessage(
                        ProviderMessageRole.ASSISTANT,
                        List.of(new ProviderThinkingBlock("thought", conflictingFields)))),
                List.of(),
                ProviderCacheControl.none())));
    ProviderBlockData conflictingFunction =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_CHAT,
            chatAffinity,
            MAPPER.readTree("{\"function\":{\"name\":\"other\"}}"));
    assertGolden(
        "chat-replay-conflicting-function",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    new ProviderMessage(
                        ProviderMessageRole.ASSISTANT,
                        List.of(
                            new ProviderToolCallBlock(
                                new ProviderToolCall("call_1", "lookup", "{\"q\":\"x\"}"),
                                conflictingFunction)))),
                List.of(),
                ProviderCacheControl.none())));
    ProviderBlockData redactedData =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_CHAT, chatAffinity, MAPPER.createObjectNode());
    assertGolden(
        "chat-replay-redacted",
        chatEncoding(
            chatRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    new ProviderMessage(
                        ProviderMessageRole.ASSISTANT,
                        List.of(new ProviderRedactedThinkingBlock("opaque", redactedData)))),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** Responses replay item 的结构错误：message/reasoning/function_call 的必需字段逐项拒绝。 */
  @Test
  void responsesReplayPayloadErrors() {
    Map<String, String> items = new LinkedHashMap<>();
    items.put("message-content-not-object", "{\"type\":\"message\",\"content\":[1]}");
    items.put("message-content-missing-type", "{\"type\":\"message\",\"content\":[{}]}");
    items.put(
        "output-text-missing-text",
        "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\"}]}");
    items.put(
        "refusal-missing-refusal", "{\"type\":\"message\",\"content\":[{\"type\":\"refusal\"}]}");
    items.put("blank-message-id", "{\"type\":\"message\",\"id\":\"\",\"content\":[]}");
    items.put("blank-message-phase", "{\"type\":\"message\",\"phase\":\"\",\"content\":[]}");
    items.put("blank-reasoning-encrypted", "{\"type\":\"reasoning\",\"encrypted_content\":\"\"}");
    items.put("reasoning-summary-not-object", "{\"type\":\"reasoning\",\"summary\":[1]}");
    items.put(
        "reasoning-summary-wrong-type",
        "{\"type\":\"reasoning\",\"summary\":[{\"type\":\"text\"}]}");
    items.put(
        "reasoning-summary-missing-text",
        "{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\"}]}");
    items.put(
        "function-call-missing-identity",
        "{\"type\":\"function_call\",\"name\":\"f\",\"arguments\":\"{}\"}");
    items.put(
        "function-call-blank-name",
        "{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"\",\"arguments\":\"{}\"}");
    items.put(
        "function-call-missing-arguments",
        "{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"f\"}");
    items.put(
        "function-call-invalid-arguments",
        "{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"f\",\"arguments\":\"[]\"}");
    for (Map.Entry<String, String> item : items.entrySet()) {
      assertGolden(
          "responses-replay-shape-" + item.getKey(),
          responsesFailure(
              responsesRequest(
                  plainVariant(),
                  List.of(user("Hello"), responsesReplayAssistant(item.getValue())),
                  List.of(),
                  ProviderCacheControl.none())));
    }
  }

  /** Responses replay 与 durable 语义不一致，以及只含空 reasoning 占位符时的语义回退。 */
  @Test
  void responsesReplayDurableOutcomes() {
    assertGolden(
        "responses-replay-text-mismatch",
        responsesFailure(
            responsesRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    responsesReplayAssistant(
                        "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\","
                            + "\"text\":\"other\"}]}")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-replay-thinking-mismatch",
        responsesFailure(
            responsesRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    responsesReplayAssistant(
                        "{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\","
                            + "\"text\":\"other\"}]}")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-replay-tool-count-mismatch",
        responsesFailure(
            responsesRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    responsesReplayAssistant(
                        "{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"f\","
                            + "\"arguments\":\"{}\"}")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-replay-empty-reasoning-placeholder",
        responsesEncoding(
            responsesRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    responsesReplayAssistant("{\"type\":\"reasoning\",\"summary\":[]}")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-replay-unknown-item",
        responsesEncoding(
            responsesRequest(
                plainVariant(),
                List.of(
                    user("Hello"),
                    responsesReplayAssistant(
                        "{\"type\":\"web_search_call\",\"id\":\"ws_1\","
                            + "\"action\":{\"query\":\"x\"}}")),
                List.of(),
                ProviderCacheControl.none())));
  }

  private static ProviderMessage chatReplayAssistant(String payloadJson) {
    return new ProviderMessage(
        ProviderMessageRole.ASSISTANT,
        List.of(
            new ProviderTextBlock("answer", chatAffinityData()), chatReplayPayload(payloadJson)));
  }

  private static ProviderOpaqueBlock chatReplayPayload(String payloadJson) {
    return new ProviderOpaqueBlock(
        "openai_chat_message",
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_CHAT,
            CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId()),
            MAPPER.readTree(payloadJson)));
  }

  private static ProviderBlockData chatAffinityData() {
    return new ProviderBlockData(
        ProviderReplayFormat.OPENAI_CHAT,
        CHAT_DESCRIPTOR.affinity(CHAT_MODEL.modelId()),
        MAPPER.createObjectNode());
  }

  /** 用一条不透明 block 承载任意原生 Responses output item，item 边界由该 block 独占。 */
  private static ProviderMessage responsesReplayAssistant(String itemJson) {
    JsonNode item = MAPPER.readTree(itemJson);
    ObjectNode nativeFields = MAPPER.createObjectNode();
    nativeFields.set("item", item);
    ProviderBlockData data =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_RESPONSES,
            RESPONSES_DESCRIPTOR.affinity(RESPONSES_MODEL.modelId()),
            null,
            null,
            null,
            item.path("type").asString(""),
            null,
            false,
            null,
            true,
            nativeFields);
    return new ProviderMessage(
        ProviderMessageRole.ASSISTANT, List.of(new ProviderOpaqueBlock("responses_item", data)));
  }

  /** native tools 非空与 n=1 的组合：判断顺序被守护。 */
  @Test
  void chatNativeToolsAndChoice() {
    assertGolden(
        "chat-native-tools-nonempty",
        chatFailure(
            chatRequest(
                variant(
                    "native",
                    null,
                    PromptCacheRetention.NONE,
                    "{\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"x\"}}]}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "chat-native-single-choice",
        chatEncoding(
            chatRequest(
                variant("native", null, PromptCacheRetention.NONE, "{\"n\":1}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** 非推理模型声明 effort：不下发任何推理字段。 */
  @Test
  void chatNonReasoningModelIgnoresEffort() {
    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                9007199254740997L,
                9007199254741013L,
                "gpt-4o-mini",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            variant("high", "high", PromptCacheRetention.NONE, null),
            1024,
            "You are helpful.",
            List.of(user("Hello")),
            List.of(),
            ProviderCacheControl.none());
    assertGolden("chat-non-reasoning-effort", chatEncoding(request));
  }

  /** 工具 schema 非法时在合并 tools 阶段失败。 */
  @Test
  void chatInvalidToolSchema() {
    ProviderToolDefinition bad =
        new ProviderToolDefinition("broken", "desc", "[\"not-an-object\"]");
    assertGolden(
        "chat-invalid-tool-schema",
        chatFailure(
            chatRequest(
                plainVariant(),
                List.of(user("Hello")),
                List.of(bad),
                ProviderCacheControl.none())));
  }

  /** 基础请求：model/stream/store/instructions 与输出预算。 */
  @Test
  void responsesPlainRequest() {
    assertGolden(
        "responses-plain",
        responsesEncoding(
            responsesRequest(
                plainVariant(), List.of(user("Hello")), List.of(), ProviderCacheControl.none())));
  }

  /** reasoning 与 include 合并：auto summary、encrypted content、原生子字段与去重。 */
  @Test
  void responsesReasoningMerge() {
    assertGolden(
        "responses-reasoning-high",
        responsesEncoding(
            responsesRequest(
                variant("high", "high", PromptCacheRetention.NONE, null),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-reasoning-off",
        responsesEncoding(
            responsesRequest(
                variant("off", "off", PromptCacheRetention.NONE, null),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-reasoning-native",
        responsesEncoding(
            responsesRequest(
                variant(
                    "native",
                    "low",
                    PromptCacheRetention.NONE,
                    "{\"reasoning\":{\"summary\":\"concise\",\"verbosity\":\"low\"},"
                        + "\"include\":[\"message.output_text.logprobs\","
                        + "\"message.output_text.logprobs\"]}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** hosted 工具保留、runtime 工具追加，缓存档位写入 cache 字段。 */
  @Test
  void responsesToolsWithHostedAndCache() {
    ModelVariant options =
        variant(
            "native",
            null,
            PromptCacheRetention.NONE,
            "{\"tools\":[{\"type\":\"web_search\"},"
                + "{\"type\":\"mcp\",\"require_approval\":\"never\",\"server_label\":\"s\"}],"
                + "\"background\":false,\"temperature\":0.4}");
    var messages = List.of(user("Hello"));
    var tools = List.of(tool("lookup"));
    var body =
        MAPPER.readTree(
            responsesEncoding(
                responsesRequest(
                    options,
                    messages,
                    tools,
                    ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741031L))));
    assertEquals("9007199254741031", body.path("prompt_cache_key").stringValue());
    assertEquals(
        MAPPER.readTree(
            """
        [{"type":"web_search"},{"type":"mcp","require_approval":"never","server_label":"s"},
         {"type":"function","name":"lookup","description":"Look things up.",
          "strict":true,"parameters":{"type":"object","properties":{"q":{"type":"string"}},
          "required":["q"],"additionalProperties":false}}]
        """),
        body.path("tools"));
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                responsesEncoding(
                    responsesRequest(
                        options,
                        messages,
                        tools,
                        ProviderCacheControl.session(
                            PromptCacheRetention.LONG, 9007199254741031L))));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
    assertEquals(
        "prompt cache retention LONG is unsupported for this provider model", error.getMessage());
    assertGolden(
        "responses-cache-short",
        responsesEncoding(
            responsesRequest(
                plainVariant(),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741032L))));
  }

  /** native 冲突与非法容器：错误文案与判断顺序被守护。 */
  @Test
  void responsesNativeConflicts() {
    assertGolden(
        "responses-stateful-field",
        responsesFailure(
            responsesRequest(
                variant(
                    "native", null, PromptCacheRetention.NONE, "{\"previous_response_id\":\"r\"}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-runtime-effort-conflict",
        responsesFailure(
            responsesRequest(
                variant(
                    "native",
                    "high",
                    PromptCacheRetention.NONE,
                    "{\"reasoning\":{\"effort\":\"low\"}}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-unsupported-tool",
        responsesFailure(
            responsesRequest(
                variant(
                    "native",
                    null,
                    PromptCacheRetention.NONE,
                    "{\"tools\":[{\"type\":\"function\",\"name\":\"lookup\"}]}"),
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
    assertGolden(
        "responses-output-budget",
        responsesFailure(
            new ProviderRequest(
                RESPONSES_MODEL,
                plainVariant(),
                8,
                "You are helpful.",
                List.of(user("Hello")),
                List.of(),
                ProviderCacheControl.none())));
  }

  /** 用户内容块与工具结果：input_text/input_image/input_file 与 function_call_output。 */
  @Test
  void responsesUserAndToolResults() {
    assertGolden(
        "responses-user-parts",
        responsesEncoding(
            responsesRequest(
                plainVariant(),
                List.of(
                    new ProviderMessage(
                        ProviderMessageRole.USER,
                        List.of(
                            new ProviderTextBlock("Describe"),
                            new ProviderImageBlock("image/png", "https://example.com/i.png"),
                            new ProviderDocumentBlock(
                                "application/pdf", "data:application/pdf;base64,JVBERi0xLjQK"))),
                    new ProviderMessage(
                        ProviderMessageRole.TOOL,
                        List.of(
                            new ProviderToolResultBlock(
                                "call_1",
                                "lookup",
                                List.of(
                                    new ProviderTextBlock("result"),
                                    new ProviderJsonBlock("{\"n\":1}"),
                                    new ProviderImageBlock(
                                        "image/png", "https://example.com/r.png")),
                                false,
                                "{}")))),
                List.of(tool("lookup")),
                ProviderCacheControl.none())));
  }

  /** assistant 语义回退：文本/思考/JSON 合并，工具调用成为独立 function_call item。 */
  @Test
  void responsesAssistantSemanticFallback() {
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderThinkingBlock("reasoning"),
                new ProviderTextBlock("answer"),
                new ProviderJsonBlock("{\"note\":\"diag\"}"),
                new ProviderToolCallBlock(
                    new ProviderToolCall("call_1", "lookup", "{\"q\":\"x\"}")),
                new ProviderTextBlock("tail")));
    assertGolden(
        "responses-assistant-fallback",
        responsesEncoding(
            responsesRequest(
                plainVariant(),
                List.of(user("Hello"), assistant),
                List.of(tool("lookup")),
                ProviderCacheControl.none())));
  }

  /** assistant 原生回放：message/reasoning/function_call 的完整 item 原样带回。 */
  @Test
  void responsesAssistantNativeReplay() {
    ProviderReplayAffinity affinity = RESPONSES_DESCRIPTOR.affinity(RESPONSES_MODEL.modelId());
    ProviderBlockData messageItem =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_RESPONSES,
            affinity,
            null,
            null,
            "msg_1",
            "message",
            "output_text",
            false,
            null,
            true,
            MAPPER.readTree(
                "{\"itemFields\":{\"status\":\"completed\",\"role\":\"assistant\"},"
                    + "\"contentFields\":{\"annotations\":[{\"type\":\"url_citation\"}]}}"));
    ProviderBlockData reasoningItem =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_RESPONSES,
            affinity,
            null,
            "enc_1",
            "rs_1",
            "reasoning",
            "summary_text",
            false,
            null,
            true,
            MAPPER.readTree("{\"itemFields\":{\"status\":\"completed\"}}"));
    ProviderBlockData functionCallItem =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_RESPONSES,
            affinity,
            null,
            null,
            "fc_1",
            "function_call",
            null,
            false,
            null,
            true,
            MAPPER.readTree("{\"itemFields\":{\"status\":\"completed\"}}"));
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderThinkingBlock("thought", reasoningItem),
                new ProviderTextBlock("answer", messageItem),
                new ProviderToolCallBlock(
                    new ProviderToolCall("call_1", "lookup", "{\"q\":\"x\"}"), functionCallItem)));
    assertGolden(
        "responses-assistant-native-replay",
        responsesEncoding(
            responsesRequest(
                plainVariant(),
                List.of(user("Hello"), assistant),
                List.of(tool("lookup")),
                ProviderCacheControl.none())));
  }

  /** 文本 + 工具调用 + usage 的完整流：增量顺序、replay metadata 与用量归一化。 */
  @Test
  void chatStreamTextAndToolCall() {
    assertGolden(
        "chat-stream-text-tool",
        chatStream(
            List.of(
                "{\"id\":\"c-1\",\"service_tier\":\"default\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"id\":\"call_1\",\"type\":\"function\","
                    + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\"}}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"function\":{\"arguments\":\"\\\"x\\\"}\"}}]},"
                    + "\"finish_reason\":\"tool_calls\"}]}",
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,"
                    + "\"total_tokens\":15,"
                    + "\"prompt_tokens_details\":{\"cached_tokens\":2},"
                    + "\"completion_tokens_details\":{\"reasoning_tokens\":1}}}",
                "[DONE]")));
  }

  /** reasoning + refusal + native 扩展字段的流。 */
  @Test
  void chatStreamReasoningAndNativeFields() {
    assertGolden(
        "chat-stream-reasoning",
        chatStream(
            List.of(
                "{\"id\":\"c-2\",\"choices\":[{\"index\":0,\"delta\":"
                    + "{\"reasoning_content\":\"think\","
                    + "\"reasoning_details\":[{\"type\":\"summary\"}],"
                    + "\"vendor_future_field\":{\"trace_id\":\"t-1\"}}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer\"}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"refusal\":\"nope\"}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}",
                "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}",
                "[DONE]")));
  }

  private static String chatStreamFailure(List<String> frames) {
    return chatFrameFailure(frames);
  }

  private static String chatFrameFailure(List<String> frames) {
    ProviderRequest request =
        chatRequest(
            plainVariant(),
            List.of(user("Hello")),
            List.of(tool("lookup")),
            ProviderCacheControl.none());
    List<ServerSentEvent> sse = new ArrayList<>();
    for (String frame : frames) {
      sse.add(new ServerSentEvent(null, frame));
    }
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                ScriptedProvider.respond(
                    CHAT_DESCRIPTOR, request, sse.toArray(new ServerSentEvent[0])));
    return error.kind().name() + "|" + error.getMessage();
  }

  /** 流式累积器的错误路径：文案与判断顺序逐字守护。 */
  @Test
  void chatStreamErrorPaths() {
    assertGolden(
        "chat-stream-after-done",
        chatFrameFailure(
            List.of("[DONE]", "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}")));
    assertGolden(
        "chat-stream-non-string-finish-reason",
        chatFrameFailure(List.of("{\"choices\":[{\"index\":0,\"finish_reason\":5}]}")));
    assertGolden(
        "chat-stream-unsupported-finish-reason",
        chatFrameFailure(List.of("{\"choices\":[{\"index\":0,\"finish_reason\":\"weird\"}]}")));
    assertGolden(
        "chat-stream-conflicting-tail",
        chatFrameFailure(
            List.of(
                "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}]}",
                "{\"choices\":[{\"index\":1,\"finish_reason\":\"stop\"}]}")));
    assertGolden(
        "chat-stream-semantic-tail",
        chatFrameFailure(
            List.of(
                "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"late\"}}]}")));
    assertGolden(
        "chat-stream-invalid-choice-index",
        chatFrameFailure(List.of("{\"choices\":[{\"index\":-1,\"finish_reason\":\"stop\"}]}")));
    assertGolden(
        "chat-stream-tool-function-not-object",
        chatFrameFailure(
            List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"id\":\"c\",\"type\":\"function\",\"function\":{\"name\":\"f\"}}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"function\":5}]}}]}")));
    assertGolden(
        "chat-stream-incomplete-tool-on-complete",
        chatStreamFailure(
            List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"id\":\"c\",\"type\":\"function\",\"function\":{\"name\":\"f\"}}]},"
                    + "\"finish_reason\":\"tool_calls\"}]}",
                "{\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}",
                "[DONE]")));
    assertGolden(
        "chat-stream-missing-usage",
        chatStreamFailure(
            List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"},"
                    + "\"finish_reason\":\"stop\"}]}",
                "[DONE]")));
    assertGolden(
        "chat-stream-missing-done",
        chatStreamFailure(
            List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"},"
                    + "\"finish_reason\":\"stop\"}]}",
                "{\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}")));
    assertGolden(
        "chat-stream-invalid-usage-field",
        chatFrameFailure(List.of("{\"usage\":{\"prompt_tokens\":-1,\"completion_tokens\":1}}")));
    assertGolden("chat-stream-usage-not-object", chatFrameFailure(List.of("{\"usage\":[]}")));
  }

  /** LENGTH 截断与 FILTERED 的终态：诊断与工具清空行为被守护。 */
  @Test
  void chatStreamLengthAndFiltered() {
    assertGolden(
        "chat-stream-length-truncated",
        chatStream(
            List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\","
                    + "\"arguments\":\"{\\\"q\\\":\"}}]},\"finish_reason\":\"length\"}]}",
                "{\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":2}}",
                "[DONE]")));
    assertGolden(
        "chat-stream-filtered",
        chatStream(
            List.of(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"blocked\","
                    + "\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"function\","
                    + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]},"
                    + "\"finish_reason\":\"content_filter\"}]}",
                "{\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1}}",
                "[DONE]")));
  }

  /** 编码器矩阵：tools × 缓存档位 × reasoning × native 选项，逐格守护完整请求体字节。 */
  @Test
  void chatEncoderMatrix() {
    List<List<ProviderToolDefinition>> toolSets =
        List.of(List.of(), List.of(tool("lookup")), List.of(tool("a"), tool("b")));
    List<ProviderCacheControl> caches =
        List.of(
            ProviderCacheControl.none(),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741033L));
    assertThrows(
        ProviderException.class,
        () ->
            chatEncoding(
                chatRequest(
                    plainVariant(),
                    List.of(user("Hello")),
                    List.of(),
                    ProviderCacheControl.session(PromptCacheRetention.LONG, 9007199254741034L))));
    List<ModelVariant> variants =
        List.of(
            plainVariant(),
            variant("high", "high", PromptCacheRetention.NONE, null),
            variant("off", "off", PromptCacheRetention.NONE, null),
            variant("native", null, PromptCacheRetention.NONE, "{\"temperature\":0.1}"));
    for (int t = 0; t < toolSets.size(); t++) {
      for (int c = 0; c < caches.size(); c++) {
        for (int v = 0; v < variants.size(); v++) {
          assertGolden(
              "chat-matrix-" + t + "-" + c + "-" + v,
              chatEncoding(
                  chatRequest(
                      variants.get(v), List.of(user("Hello")), toolSets.get(t), caches.get(c))));
        }
      }
    }
  }

  /** Responses 编码器矩阵：tools × 缓存档位 × reasoning × native 选项。 */
  @Test
  void responsesEncoderMatrix() {
    List<List<ProviderToolDefinition>> toolSets = List.of(List.of(), List.of(tool("lookup")));
    List<ProviderCacheControl> caches =
        List.of(
            ProviderCacheControl.none(),
            ProviderCacheControl.session(PromptCacheRetention.SHORT, 9007199254741035L));
    assertThrows(
        ProviderException.class,
        () ->
            responsesEncoding(
                responsesRequest(
                    plainVariant(),
                    List.of(user("Hello")),
                    List.of(),
                    ProviderCacheControl.session(PromptCacheRetention.LONG, 9007199254741036L))));
    List<ModelVariant> variants =
        List.of(
            plainVariant(),
            variant("high", "high", PromptCacheRetention.NONE, null),
            variant("off", "off", PromptCacheRetention.NONE, null),
            variant(
                "native",
                null,
                PromptCacheRetention.NONE,
                "{\"include\":[\"message.output_text.logprobs\"]}"));
    for (int t = 0; t < toolSets.size(); t++) {
      for (int c = 0; c < caches.size(); c++) {
        for (int v = 0; v < variants.size(); v++) {
          assertGolden(
              "responses-matrix-" + t + "-" + c + "-" + v,
              responsesEncoding(
                  responsesRequest(
                      variants.get(v), List.of(user("Hello")), toolSets.get(t), caches.get(c))));
        }
      }
    }
  }

  /** 文本/推理增量 + function_call + 终态 output 的完整 Responses 流。 */
  @Test
  void responsesStreamWithToolCall() {
    assertGolden(
        "responses-stream-tool",
        responsesStream(
            List.of(
                frame(
                    "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\","
                        + "\"service_tier\":\"default\",\"usage\":{\"input_tokens\":1,"
                        + "\"output_tokens\":0}}}"),
                frame(
                    "{\"type\":\"response.output_text.delta\",\"delta\":\"Hel\","
                        + "\"output_index\":1}"),
                frame("{\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"think\"}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":2,\"item\":"
                        + "{\"id\":\"fc_1\",\"type\":\"function_call\",\"call_id\":\"call_1\","
                        + "\"name\":\"lookup\"}}"),
                frame(
                    "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\","
                        + "\"delta\":\"{\\\"q\\\":\"}"),
                frame(
                    "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"fc_1\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}"),
                frame(
                    "{\"type\":\"response.output_item.done\",\"item\":{\"id\":\"fc_1\","
                        + "\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}}"),
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\","
                        + "\"service_tier\":\"default\",\"status\":\"completed\","
                        + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5,"
                        + "\"total_tokens\":15,"
                        + "\"input_tokens_details\":{\"cached_tokens\":2},"
                        + "\"output_tokens_details\":{\"reasoning_tokens\":1}},\"output\":["
                        + "{\"id\":\"rs_1\",\"type\":\"reasoning\",\"status\":\"completed\","
                        + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"think\"}],"
                        + "\"encrypted_content\":\"enc_1\"},"
                        + "{\"id\":\"msg_1\",\"type\":\"message\",\"status\":\"completed\","
                        + "\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\","
                        + "\"text\":\"Hello\",\"annotations\":[{\"type\":\"url_citation\"}]}]},"
                        + "{\"id\":\"fc_1\",\"type\":\"function_call\",\"status\":\"completed\","
                        + "\"call_id\":\"call_1\",\"name\":\"lookup\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}]}}"))));
  }

  /** incomplete(LENGTH) 与未知官方 item 的不透明保留。 */
  @Test
  void responsesStreamIncompleteWithOpaqueItem() {
    assertGolden(
        "responses-stream-incomplete",
        responsesStream(
            List.of(
                frame(
                    "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_2\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"ws_1\",\"type\":\"web_search_call\",\"status\":\"completed\","
                        + "\"action\":{\"query\":\"Paris\"}}}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":"
                        + "{\"id\":\"fc_2\",\"type\":\"function_call\",\"call_id\":\"call_2\","
                        + "\"name\":\"lookup\"}}"),
                frame(
                    "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_2\","
                        + "\"delta\":\"{\\\"q\\\":\\\"P\"}"),
                frame(
                    "{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp_2\","
                        + "\"status\":\"incomplete\",\"incomplete_details\":"
                        + "{\"reason\":\"max_output_tokens\"},"
                        + "\"usage\":{\"input_tokens\":7,\"output_tokens\":3},\"output\":["
                        + "{\"id\":\"ws_1\",\"type\":\"web_search_call\",\"status\":\"completed\","
                        + "\"action\":{\"query\":\"Paris\"}},"
                        + "{\"id\":\"fc_2\",\"type\":\"function_call\",\"status\":\"incomplete\","
                        + "\"call_id\":\"call_2\",\"name\":\"lookup\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"P\"}]}}"))));
  }

  /** 工具调用只在 output_item.done / 终态 output 出现，以及 delta 先于 added 的乱序帧。 */
  @Test
  void responsesStreamToolDiscoveryOrder() {
    assertGolden(
        "responses-stream-tool-done-only",
        responsesStream(
            List.of(
                frame(
                    "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_3\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}"),
                frame(
                    "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_9\","
                        + "\"delta\":\"ignored\"}"),
                frame(
                    "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"fc_3\",\"type\":\"function_call\","
                        + "\"call_id\":\"call_3\",\"name\":\"lookup\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}}"),
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_3\","
                        + "\"usage\":{\"input_tokens\":4,\"output_tokens\":2},\"output\":["
                        + "{\"id\":\"fc_3\",\"type\":\"function_call\",\"status\":\"completed\","
                        + "\"call_id\":\"call_3\",\"name\":\"lookup\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}]}}"))));
    assertGolden(
        "responses-stream-tool-terminal-only",
        responsesStream(
            List.of(
                frame(
                    "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_4\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}"),
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_4\","
                        + "\"usage\":{\"input_tokens\":4,\"output_tokens\":2},\"output\":["
                        + "{\"type\":\"function_call\",\"status\":\"completed\","
                        + "\"call_id\":\"call_4\",\"name\":\"lookup\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"y\\\"}\"}]}}"))));
    assertGolden(
        "responses-stream-tool-truncated-identity",
        responsesStream(
            List.of(
                frame(
                    "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_5\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"fc_5\",\"type\":\"function_call\","
                        + "\"call_id\":\"call_5\"}}"),
                frame(
                    "{\"type\":\"response.incomplete\",\"response\":{\"id\":\"resp_5\","
                        + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"},"
                        + "\"usage\":{\"input_tokens\":2,\"output_tokens\":1}}}"))));
    assertGolden(
        "responses-stream-tool-duplicate-added",
        responsesStream(
            List.of(
                frame(
                    "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_6\","
                        + "\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"fc_6\",\"type\":\"function_call\","
                        + "\"call_id\":\"call_6\",\"name\":\"lookup\"}}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"fc_6\",\"type\":\"function_call\","
                        + "\"call_id\":\"call_6\",\"name\":\"lookup\"}}"),
                frame(
                    "{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"fc_6\","
                        + "\"arguments\":\"{\\\"q\\\":\\\"z\\\"}\"}"),
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_6\","
                        + "\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}}"))));
  }

  private static String responsesFailureOf(List<ObjectNode> frames) {
    ProviderRequest request =
        responsesRequest(
            plainVariant(),
            List.of(user("Hello")),
            List.of(tool("lookup")),
            ProviderCacheControl.none());
    List<ServerSentEvent> sse = new ArrayList<>();
    for (ObjectNode frame : frames) {
      sse.add(new ServerSentEvent(null, frame.toString()));
    }
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                ScriptedProvider.respond(
                    RESPONSES_DESCRIPTOR, request, sse.toArray(new ServerSentEvent[0])));
    return error.kind().name() + "|" + error.getMessage();
  }

  /** Responses 流式累积的错误路径：用量、终态与工具完整性。 */
  @Test
  void responsesStreamErrorPaths() {
    assertGolden(
        "responses-stream-missing-usage",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"r\","
                        + "\"status\":\"completed\",\"output\":[]}}"))));
    assertGolden(
        "responses-stream-incomplete-usage",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"r\","
                        + "\"status\":\"completed\",\"usage\":{\"input_tokens\":1},"
                        + "\"output\":[]}}"))));
    assertGolden(
        "responses-stream-output-not-array",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"r\","
                        + "\"status\":\"completed\",\"usage\":{\"input_tokens\":1,"
                        + "\"output_tokens\":1},\"output\":{}}}"))));
    assertGolden(
        "responses-stream-premature-eof",
        responsesFailureOf(List.of(frame("{\"type\":\"response.created\",\"response\":{}}"))));
    assertGolden(
        "responses-stream-failed-event",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.failed\",\"response\":{\"error\":"
                        + "{\"code\":\"server_error\",\"message\":\"boom\"}}}"))));
    assertGolden(
        "responses-stream-duplicate-item-identity",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"fc\",\"type\":\"function_call\",\"call_id\":\"c1\","
                        + "\"name\":\"lookup\"}}"),
                frame(
                    "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":"
                        + "{\"id\":\"fc\",\"type\":\"function_call\",\"call_id\":\"c2\","
                        + "\"name\":\"lookup\"}}"))));
    assertGolden(
        "responses-stream-complete-missing-arguments",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.completed\",\"response\":{\"id\":\"r\","
                        + "\"status\":\"completed\",\"usage\":{\"input_tokens\":1,"
                        + "\"output_tokens\":1},\"output\":[{\"id\":\"fc\","
                        + "\"type\":\"function_call\",\"status\":\"completed\","
                        + "\"call_id\":\"c1\",\"name\":\"lookup\"}]}}"))));
    assertGolden(
        "responses-stream-invalid-reasoning-content",
        responsesFailureOf(
            List.of(
                frame(
                    "{\"type\":\"response.output_item.done\",\"item\":"
                        + "{\"id\":\"rs\",\"type\":\"reasoning\",\"content\":\"bad\"}}"))));
  }

  /** 终止后语义事件必须拒绝：错误文案被守护。 */
  @Test
  void responsesStreamRejectsSemanticEventAfterTerminal() {
    ProviderRequest request =
        responsesRequest(
            plainVariant(), List.of(user("Hello")), List.of(), ProviderCacheControl.none());
    ProviderException error =
        assertThrows(
            ProviderException.class,
            () ->
                ScriptedProvider.respond(
                    RESPONSES_DESCRIPTOR,
                    request,
                    new ServerSentEvent(
                        null,
                        "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_3\","
                            + "\"status\":\"completed\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1},"
                            + "\"output\":[]}}"),
                    new ServerSentEvent(
                        null, "{\"type\":\"response.output_text.delta\",\"delta\":\"x\"}")));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    assertGolden("responses-stream-after-terminal", error.getMessage());
  }
}
