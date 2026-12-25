package fun.fengwk.kkstudio.harness.builtin.provider.openai.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.NativeAssistantBlockContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.request.ProviderMessageProjector;
import fun.fengwk.kkstudio.harness.codec.AgentMessageJsonCodec;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesEncodedRequest;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesRequestEncoder;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesStreamAccumulator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 验证 encrypted reasoning 的完整 durable 链路：Responses 流捕获 → provider replay state 持久化 codec → session
 * 投影 → 下一轮请求回放，且不外泄加密推理内容之外的私有推理文本。
 */
class OpenAiResponsesDurableReplayTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final ModelVariant DEFAULT_VARIANT =
      new ModelVariant("default", "medium", PromptCacheRetention.NONE, null);
  private static final ProviderToolDefinition TOOL =
      new ProviderToolDefinition(
          "query",
          "query tool",
          """
          {"type":"object","properties":{"q":{"type":"string"}},"required":["q"],
           "additionalProperties":false}
          """);

  private ProviderDescriptor createDescriptor() {
    return new ProviderDescriptor(
        "openai_test",
        ProviderType.OPENAI_RESPONSES,
        "https://api.openai.com/v1",
        new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));
  }

  private ProviderRequest request(List<ProviderMessage> messages) {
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
        DEFAULT_VARIANT,
        1024,
        "Test system instruction.",
        messages,
        List.of(TOOL),
        ProviderCacheControl.none());
  }

  private JsonNode replayDurableReasoningItem(String itemJson) throws Exception {
    ProviderDescriptor descriptor = createDescriptor();
    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();
    ProviderRequest firstRequest =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("first")))));
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(firstRequest, descriptor, event -> {});
    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_summary\"}}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_summary\","
                + "\"status\":\"completed\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1},"
                + "\"output\":["
                + itemJson
                + "]}}"));

    List<AgentMessageContent> durableContents = new ArrayList<>();
    for (ProviderContentBlock block : accumulator.finish().response().blocks()) {
      if (block instanceof ProviderThinkingBlock thinking) {
        durableContents.add(
            new ThinkingMessageContent(thinking.thinking(), thinking.providerBlockData()));
      } else if (block instanceof ProviderOpaqueBlock opaque) {
        durableContents.add(
            new NativeAssistantBlockContent(opaque.blockType(), opaque.providerBlockData()));
      } else {
        throw new AssertionError("unexpected reasoning block type: " + block.getClass());
      }
    }
    AgentMessageJsonCodec codec = new AgentMessageJsonCodec();
    AgentMessage durableAssistant =
        codec.decodeNode(
            codec.encodeNode(new AgentMessage(AgentMessageRole.ASSISTANT, durableContents)));
    List<ProviderMessage> projected =
        new ProviderMessageProjector()
            .projectSources(
                List.of(
                    ProviderMessageProjector.ProjectedMessage.of(
                        new AgentMessage(
                            AgentMessageRole.USER, List.of(new TextMessageContent("first")))),
                    ProviderMessageProjector.ProjectedMessage.of(durableAssistant),
                    ProviderMessageProjector.ProjectedMessage.of(
                        new AgentMessage(
                            AgentMessageRole.USER, List.of(new TextMessageContent("next"))))));
    return MAPPER
        .readTree(encoder.encode(request(projected), descriptor).bodyUtf8Bytes())
        .path("input")
        .get(1);
  }

  /**
   * The durable history codec preserves each summary part's boundary and the empty-summary case.
   */
  @Test
  void multiPartAndEmptySummariesSurviveDurableCodecAndReplay() throws Exception {
    String multiPartItem =
        "{\"id\":\"rs_multi\",\"type\":\"reasoning\",\"status\":\"completed\","
            + "\"encrypted_content\":\"enc_multi\",\"summary\":["
            + "{\"type\":\"summary_text\",\"text\":\"A\",\"channel\":\"analysis\"},"
            + "{\"type\":\"summary_text\",\"text\":\"B\",\"metadata\":{\"index\":2}}]}";
    String emptyItem =
        "{\"id\":\"rs_empty\",\"type\":\"reasoning\",\"status\":\"completed\","
            + "\"encrypted_content\":\"enc_empty\",\"summary\":[]}";

    assertEquals(MAPPER.readTree(multiPartItem), replayDurableReasoningItem(multiPartItem));
    assertEquals(MAPPER.readTree(emptyItem), replayDurableReasoningItem(emptyItem));
  }

  /**
   * 意图：encrypted reasoning 必须从流式与终态 output 捕获、经 durable codec/投影后在下一轮以原 reasoning item 回放； 私有
   * reasoning 文本与不透明密文都不得出现在 durable 消息内容中。
   */
  @Test
  void encryptedReasoningSurvivesDurableRoundTripAndReplay() throws Exception {
    ProviderDescriptor descriptor = createDescriptor();
    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();
    ProviderRequest firstRequest =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("call the tool")))));
    OpenAiResponsesEncodedRequest first = encoder.encode(firstRequest, descriptor);

    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(firstRequest, descriptor, event -> {});
    accumulator.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_durable\"}}"));
    // 私有推理文本草稿：只用于流式草稿，绝不允许进入 durable thinking 或 replay summary。
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_text.delta\",\"output_index\":0,\"delta\":\"private"
                + " draft\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"summary_index\":0,\"delta\":\"Check"
                + " the weather\"}"));
    accumulator.processEvent(
        MAPPER.readTree(
            """
            {"type":"response.completed","response":{"id":"resp_durable","status":"completed","usage":{"input_tokens":10,"output_tokens":5},"output":[
              {"id":"rs_durable","type":"reasoning","encrypted_content":"enc_blob_durable",
               "summary":[{"type":"summary_text","text":"Check the weather"}]},
              {"id":"fc_durable","type":"function_call","call_id":"call_1","name":"query",
               "arguments":"{\\"q\\":\\"Paris\\"}"}
            ]}}
            """));

    ProviderResponse response = accumulator.finish().response();
    assertEquals("Check the weather", response.thinking());
    assertFalse(
        response.thinking().contains("private draft"),
        "private reasoning text must not be exposed");
    assertFalse(
        response.thinking().contains("enc_blob_durable"),
        "encrypted blob must not be exposed as text");
    assertEquals(1, response.toolCalls().size());

    ProviderThinkingBlock reasoning = (ProviderThinkingBlock) response.blocks().get(0);
    ProviderToolCallBlock functionCall = (ProviderToolCallBlock) response.blocks().get(1);
    ProviderBlockData reasoningData = reasoning.providerBlockData();
    assertNotNull(reasoningData);
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, reasoningData.protocol());
    assertEquals(descriptor.affinity(firstRequest.model().modelId()), reasoningData.affinity());
    assertTrue(reasoningData.itemStart());
    assertEquals("enc_blob_durable", reasoningData.encryptedContent());
    assertEquals("rs_durable", reasoningData.itemId());
    assertEquals("reasoning", reasoningData.itemType());
    assertEquals("summary_text", reasoningData.contentType());
    assertEquals("fc_durable", functionCall.providerBlockData().itemId());

    // Durable message content owns replay metadata on the corresponding thinking/tool blocks.
    AgentMessage durableAssistant =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                new ThinkingMessageContent(response.thinking(), reasoningData),
                new ToolCallMessageContent(
                    "call_1",
                    "query",
                    "query",
                    "{\"q\":\"Paris\"}",
                    null,
                    functionCall.providerBlockData())));
    AgentMessage durableToolResult =
        new AgentMessage(
            AgentMessageRole.TOOL,
            List.of(
                new ToolResultMessageContent(
                    "call_1",
                    "query",
                    "query",
                    List.of(new TextMessageContent("sunny")),
                    false,
                    "{}")));
    // 只有当前请求绑定的 native 工具名才保持 provider 原生结构，否则回放与 native tool 结果都会被降级
    List<ProviderMessage> projected =
        new ProviderMessageProjector()
            .projectSources(
                List.of(
                    ProviderMessageProjector.ProjectedMessage.of(
                        new AgentMessage(
                            AgentMessageRole.USER,
                            List.of(new TextMessageContent("call the tool")))),
                    ProviderMessageProjector.ProjectedMessage.of(durableAssistant),
                    ProviderMessageProjector.ProjectedMessage.of(durableToolResult)));

    OpenAiResponsesEncodedRequest second = encoder.encode(request(projected), descriptor);
    JsonNode input = MAPPER.readTree(second.bodyUtf8Bytes()).get("input");

    // input 移位：user(0) → reasoning(1) → function_call(2) → function_call_output(3)
    assertEquals(4, input.size());
    assertEquals("user", input.get(0).path("role").asString(""));
    assertEquals("reasoning", input.get(1).path("type").asString(""));
    assertEquals("enc_blob_durable", input.get(1).path("encrypted_content").asString(""));
    assertEquals(
        "Check the weather", input.get(1).path("summary").get(0).path("text").asString(""));
    assertEquals("function_call", input.get(2).path("type").asString(""));
    assertEquals("call_1", input.get(2).path("call_id").asString(""));
    assertEquals("function_call_output", input.get(3).path("type").asString(""));
    assertEquals("sunny", input.get(3).path("output").asString(""));
    assertFalse(
        MAPPER.readTree(second.bodyUtf8Bytes()).toString().contains("private draft"),
        "private reasoning text must never reach the wire replay");
  }

  /**
   * Semantic-only history becomes ordinary assistant text and never invents encrypted reasoning.
   */
  @Test
  void durableHistoryWithoutNativeBlocksFallsBackToSemanticEncoding() throws Exception {
    ProviderDescriptor descriptor = createDescriptor();
    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();

    // 只有当前请求绑定的 native 工具名才保持 provider 原生结构，否则回放与 native tool 结果都会被降级
    List<ProviderMessage> projected =
        new ProviderMessageProjector()
            .projectSources(
                List.of(
                    ProviderMessageProjector.ProjectedMessage.of(
                        new AgentMessage(
                            AgentMessageRole.USER,
                            List.of(new TextMessageContent("call the tool")))),
                    ProviderMessageProjector.ProjectedMessage.of(
                        new AgentMessage(
                            AgentMessageRole.ASSISTANT,
                            List.of(
                                new ThinkingMessageContent("durable thought"),
                                new ToolCallMessageContent(
                                    "call_1", "query", "query", "{\"q\":\"Paris\"}")))),
                    ProviderMessageProjector.ProjectedMessage.of(
                        new AgentMessage(
                            AgentMessageRole.TOOL,
                            List.of(
                                new ToolResultMessageContent(
                                    "call_1",
                                    "query",
                                    "query",
                                    List.of(new TextMessageContent("sunny")),
                                    false,
                                    "{}"))))));

    JsonNode input =
        MAPPER
            .readTree(encoder.encode(request(projected), descriptor).bodyUtf8Bytes())
            .get("input");

    assertEquals(4, input.size());
    assertEquals("user", input.get(0).path("role").asString(""));
    assertEquals("message", input.get(1).path("type").asString(""));
    assertEquals("durable thought", input.get(1).path("content").get(0).path("text").asString(""));
    assertFalse(input.get(1).has("encrypted_content"));
    assertEquals("function_call", input.get(2).path("type").asString(""));
    assertTrue(input.get(2).has("arguments"));
    assertEquals("function_call_output", input.get(3).path("type").asString(""));
  }

  /** 测试意图：Responses message 内未知对象类型 content part 经流解码、持久化 codec 与历史投影后，在下一轮请求中完整回放。 */
  @Test
  void unknownMessageContentPartSurvivesDurableCodecAndReplay() throws Exception {
    ProviderDescriptor descriptor = createDescriptor();
    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();
    ProviderRequest firstRequest =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("generate report")))));
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(firstRequest, descriptor, event -> {});
    accumulator.processEvent(
        MAPPER.readTree(
            """
            {"type":"response.completed","response":{"id":"resp_msg_part","status":"completed",
             "usage":{"input_tokens":6,"output_tokens":4},"output":[
              {"id":"msg_part","type":"message","role":"assistant","status":"completed","content":[
                {"type":"output_text","text":"See attachment.","annotations":[]},
                {"type":"container_file_citation","container_id":"cntr_1","file_id":"cfile_9"}
              ]}
            ]}}
            """));

    MessagePayload payload =
        new BuiltinHistoryPayloadMapper()
            .assistantPayload(accumulator.finish().response(), List.of(), null, null, null);
    HistoryEntryPayloadJsonCodec codec = new HistoryEntryPayloadJsonCodec();
    MessagePayload durable =
        (MessagePayload) codec.decode(EntryType.MESSAGE, codec.encode(payload));
    assertEquals(payload, durable);

    List<ProviderMessage> projected =
        new ProviderMessageProjector()
            .projectSources(
                List.of(
                    ProviderMessageProjector.ProjectedMessage.of(
                        AgentMessage.user("generate report")),
                    ProviderMessageProjector.ProjectedMessage.of(durable.message()),
                    ProviderMessageProjector.ProjectedMessage.of(AgentMessage.user("next"))));
    JsonNode input =
        MAPPER
            .readTree(encoder.encode(request(projected), descriptor).bodyUtf8Bytes())
            .path("input");

    assertEquals(3, input.size());
    JsonNode replayedMessage = input.get(1);
    assertEquals("msg_part", replayedMessage.path("id").asString(""));
    assertEquals(2, replayedMessage.path("content").size());
    assertEquals(
        "See attachment.", replayedMessage.path("content").get(0).path("text").asString(""));
    assertEquals(
        "container_file_citation",
        replayedMessage.path("content").get(1).path("type").asString(""));
    assertEquals(
        "cntr_1", replayedMessage.path("content").get(1).path("container_id").asString(""));
    assertEquals("cfile_9", replayedMessage.path("content").get(1).path("file_id").asString(""));
  }
}
