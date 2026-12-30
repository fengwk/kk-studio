package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderJsonBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRedactedThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderStreamBridge;
import fun.fengwk.kkstudio.harness.model.provider.impl.RecordingStreamHandler;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** Verifies that Responses native items are replayed from their owning ordered assistant blocks. */
class OpenAiResponsesOpaqueItemReplayTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final ModelVariant DEFAULT_VARIANT =
      new ModelVariant("default", null, PromptCacheRetention.NONE, null);
  private static final String INSTRUCTION = "Test system instruction.";
  private final OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();

  private static ProviderDescriptor createDescriptor() {
    return new ProviderDescriptor(
        "openai_test",
        ProviderType.OPENAI_RESPONSES,
        "https://api.openai.com/v1",
        new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));
  }

  private static ModelDescriptor createModel() {
    return new ModelDescriptor(
        9007199254741021L,
        9007199254741012L,
        "gpt-5.4-mini",
        Set.of(ModelInputModality.TEXT),
        true,
        true,
        false,
        false);
  }

  private ProviderRequest request(List<ProviderMessage> messages) {
    return new ProviderRequest(
        createModel(),
        DEFAULT_VARIANT,
        1024,
        INSTRUCTION,
        messages,
        List.of(),
        ProviderCacheControl.none());
  }

  /**
   * Native extension items stay ordered with their owning block metadata during same-model replay.
   */
  @Test
  void preservesOpaqueItemsInBlockOrderAtMatchingAffinity() throws Exception {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ObjectNode searchFields = MAPPER.createObjectNode();
    searchFields
        .putObject("item")
        .put("status", "completed")
        .putObject("action")
        .put("type", "search")
        .put("query", "weather");
    ObjectNode messageFields = MAPPER.createObjectNode();
    messageFields.putObject("itemFields").put("status", "completed").put("phase", "final");
    messageFields
        .putArray("annotations")
        .addObject()
        .put("type", "url_citation")
        .put("url", "https://example.com");
    ObjectNode imageFields = MAPPER.createObjectNode();
    imageFields.putObject("item").put("status", "completed").put("result", "aGVsbG8=");

    ProviderOpaqueBlock search =
        new ProviderOpaqueBlock(
            "web_search_call",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                "ws_1",
                "web_search_call",
                null,
                false,
                null,
                true,
                searchFields));
    ProviderTextBlock message =
        new ProviderTextBlock(
            "sunny",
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
                messageFields));
    ProviderOpaqueBlock image =
        new ProviderOpaqueBlock(
            "image_generation_call",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                "img_1",
                "image_generation_call",
                null,
                false,
                null,
                true,
                imageFields));

    assertEquals("ws_1", search.providerBlockData().itemId());
    assertEquals(
        "weather",
        search
            .providerBlockData()
            .nativeFields()
            .path("item")
            .path("action")
            .path("query")
            .asString(""));
    assertEquals("output_text", message.providerBlockData().contentType());
    assertEquals(
        "completed",
        message.providerBlockData().nativeFields().path("itemFields").path("status").asString(""));
    assertEquals(
        "aGVsbG8=",
        image.providerBlockData().nativeFields().path("item").path("result").asString(""));

    ProviderMessage assistant =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, List.of(search, message, image));
    JsonNode input =
        MAPPER
            .readTree(
                encoder.encode(request(List.of(assistant)), createDescriptor()).bodyUtf8Bytes())
            .path("input");
    assertEquals(3, input.size());
    assertEquals("web_search_call", input.get(0).path("type").asString(""));
    assertEquals("ws_1", input.get(0).path("id").asString(""));
    assertEquals("message", input.get(1).path("type").asString(""));
    assertEquals("sunny", input.get(1).path("content").get(0).path("text").asString(""));
    assertEquals(
        "https://example.com",
        input.get(1).path("content").get(0).path("annotations").get(0).path("url").asString(""));
    assertEquals("image_generation_call", input.get(2).path("type").asString(""));
    assertEquals("aGVsbG8=", input.get(2).path("result").asString(""));
  }

  /** A mismatched block affinity triggers semantic fallback and omits non-portable opaque items. */
  @Test
  void dropsOpaqueItemWhenAffinityDoesNotMatch() throws Exception {
    ObjectNode fields = MAPPER.createObjectNode();
    fields.putObject("item").put("status", "completed");
    ProviderOpaqueBlock search =
        new ProviderOpaqueBlock(
            "web_search_call",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                createDescriptor().affinity("other-model"),
                null,
                null,
                "ws_1",
                "web_search_call",
                null,
                false,
                null,
                true,
                fields));
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT, List.of(search, new ProviderTextBlock("sunny")));

    JsonNode input =
        MAPPER
            .readTree(
                encoder.encode(request(List.of(assistant)), createDescriptor()).bodyUtf8Bytes())
            .path("input");
    assertEquals(1, input.size());
    assertEquals("message", input.get(0).path("type").asString(""));
    assertEquals("sunny", input.get(0).path("content").get(0).path("text").asString(""));
    assertFalse(input.toString().contains("web_search_call"));
  }

  @Test
  void replaysOpaqueMessageContentFromItsOwningBlock() throws Exception {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ObjectNode itemFields = MAPPER.createObjectNode();
    itemFields.putObject("itemFields").put("status", "completed");
    ObjectNode contentFields = MAPPER.createObjectNode();
    contentFields.putObject("contentFields").put("file_id", "file_1");
    ProviderTextBlock text =
        new ProviderTextBlock(
            "hello",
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
                itemFields));
    ProviderOpaqueBlock content =
        new ProviderOpaqueBlock(
            "message_content",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                "msg_1",
                "message",
                "image_file",
                false,
                null,
                false,
                contentFields));

    JsonNode input =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            List.of(
                                new ProviderMessage(
                                    ProviderMessageRole.ASSISTANT, List.of(text, content)))),
                        createDescriptor())
                    .bodyUtf8Bytes())
            .path("input");

    assertEquals(1, input.size());
    assertEquals("hello", input.get(0).path("content").get(0).path("text").asString(""));
    assertEquals("image_file", input.get(0).path("content").get(1).path("type").asString(""));
    assertEquals("file_1", input.get(0).path("content").get(1).path("file_id").asString(""));
  }

  /** 测试意图：Responses 流终态 message 携带未知对象类型 content part 时，归一化保留该对象块并通过 contentFields 在下一轮原样回放。 */
  @Test
  void unknownMessageContentPartSurvivesStreamAccumulatorAndNextTurnReplay() throws Exception {
    ProviderDescriptor descriptor = createDescriptor();
    ProviderRequest firstRequest =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("render file")))));
    OpenAiResponsesStreamAccumulator accumulator =
        new OpenAiResponsesStreamAccumulator(
            firstRequest, descriptor, new ProviderStreamBridge(new RecordingStreamHandler()));
    accumulator.handleEvent(
        null,
        """
            {"type":"response.completed","response":{"id":"resp_msg_opaque","status":"completed",
             "usage":{"input_tokens":4,"output_tokens":3},"output":[
              {"id":"msg_opaque","type":"message","role":"assistant","status":"completed","content":[
                {"type":"output_text","text":"attached ","annotations":[]},
                {"type":"image_file","file_id":"file_abc","detail":"high"}
              ]}
            ]}}
            """);

    ProviderResponse response = accumulator.finish().response();
    assertEquals("attached ", response.text());
    assertEquals(2, response.blocks().size());

    JsonNode input =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            List.of(
                                firstRequest.messages().getFirst(),
                                new ProviderMessage(
                                    ProviderMessageRole.ASSISTANT, response.blocks()))),
                        descriptor)
                    .bodyUtf8Bytes())
            .path("input");

    assertEquals(2, input.size());
    JsonNode replayedMessage = input.get(1);
    assertEquals("msg_opaque", replayedMessage.path("id").asString(""));
    assertEquals(2, replayedMessage.path("content").size());
    assertEquals("output_text", replayedMessage.path("content").get(0).path("type").asString(""));
    assertEquals("attached ", replayedMessage.path("content").get(0).path("text").asString(""));
    assertEquals("image_file", replayedMessage.path("content").get(1).path("type").asString(""));
    assertEquals("file_abc", replayedMessage.path("content").get(1).path("file_id").asString(""));
    assertEquals("high", replayedMessage.path("content").get(1).path("detail").asString(""));
  }

  /** 测试意图：流式补入无 providerBlockData 的 ProviderThinkingBlock 与同亲和原生块并存时，同亲和下一轮仍走原生回放而不整体降级。 */
  @Test
  void unannotatedSynthesizedThinkingDoesNotBreakSameAffinityNativeReplay() throws Exception {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ObjectNode reasoningFields = MAPPER.createObjectNode();
    reasoningFields.putObject("item").put("status", "completed").putArray("summary");
    ProviderOpaqueBlock opaqueReasoning =
        new ProviderOpaqueBlock(
            "reasoning",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                "enc_cipher",
                "rs_1",
                "reasoning",
                null,
                false,
                null,
                true,
                reasoningFields));
    ObjectNode messageFields = MAPPER.createObjectNode();
    messageFields.putObject("itemFields").put("status", "completed");
    ProviderTextBlock answer =
        new ProviderTextBlock(
            "done",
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
                messageFields));

    JsonNode input =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            List.of(
                                new ProviderMessage(
                                    ProviderMessageRole.ASSISTANT,
                                    List.of(
                                        new ProviderThinkingBlock("streamed thought"),
                                        opaqueReasoning,
                                        answer)))),
                        createDescriptor())
                    .bodyUtf8Bytes())
            .path("input");

    assertEquals(2, input.size());
    assertEquals("reasoning", input.get(0).path("type").asString(""));
    assertEquals("enc_cipher", input.get(0).path("encrypted_content").asString(""));
    assertEquals("message", input.get(1).path("type").asString(""));
    assertEquals("msg_1", input.get(1).path("id").asString(""));
    assertEquals("done", input.get(1).path("content").get(0).path("text").asString(""));
  }

  @Test
  void redactedThinkingUsesSemanticFallbackWhenNoNativeEncodingExists() throws Exception {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ProviderRedactedThinkingBlock redacted =
        new ProviderRedactedThinkingBlock(
            "secret",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                "rs_1",
                "reasoning",
                null,
                false,
                null,
                true,
                MAPPER.createObjectNode()));

    JsonNode input =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            List.of(
                                new ProviderMessage(
                                    ProviderMessageRole.ASSISTANT, List.of(redacted)))),
                        createDescriptor())
                    .bodyUtf8Bytes())
            .path("input");

    assertEquals(0, input.size());
  }

  @Test
  void opaqueMessageContentWithoutPortableFieldsFallsBackSemantically() throws Exception {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ProviderOpaqueBlock content =
        new ProviderOpaqueBlock(
            "message_content",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                "msg_1",
                "message",
                "image_file",
                false,
                null,
                true,
                MAPPER.createObjectNode()));

    JsonNode input =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            List.of(
                                new ProviderMessage(
                                    ProviderMessageRole.ASSISTANT, List.of(content)))),
                        createDescriptor())
                    .bodyUtf8Bytes())
            .path("input");

    assertEquals(0, input.size());
  }

  @Test
  void jsonBlocksWithoutNativeMetadataUseSemanticFallback() throws Exception {
    JsonNode input =
        MAPPER
            .readTree(
                encoder
                    .encode(
                        request(
                            List.of(
                                new ProviderMessage(
                                    ProviderMessageRole.ASSISTANT,
                                    List.of(new ProviderJsonBlock("{\"ok\":true}"))))),
                        createDescriptor())
                    .bodyUtf8Bytes())
            .path("input");

    assertEquals("{\"ok\":true}", input.get(0).path("content").get(0).path("text").asString(""));
  }

  @Test
  void rejectsSameAffinityBlockWithMissingItemType() {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ProviderTextBlock invalidBlock =
        new ProviderTextBlock(
            "answer",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                null,
                null,
                "output_text",
                false,
                null,
                true,
                MAPPER.createObjectNode()));

    assertThrows(
        ProviderException.class,
        () ->
            encoder.encode(
                request(
                    List.of(
                        new ProviderMessage(ProviderMessageRole.ASSISTANT, List.of(invalidBlock)))),
                createDescriptor()));
  }

  @Test
  void rejectsSameAffinityBlockWithNonObjectNativeItemFields() {
    ProviderReplayAffinity affinity = createDescriptor().affinity("gpt-5.4-mini");
    ObjectNode fields = MAPPER.createObjectNode();
    fields.putArray("itemFields").add("invalid");
    ProviderTextBlock invalidBlock =
        new ProviderTextBlock(
            "answer",
            new ProviderBlockData(
                ProviderReplayFormat.OPENAI_RESPONSES,
                affinity,
                null,
                null,
                null,
                "message",
                "output_text",
                false,
                null,
                true,
                fields));

    assertThrows(
        ProviderException.class,
        () ->
            encoder.encode(
                request(
                    List.of(
                        new ProviderMessage(ProviderMessageRole.ASSISTANT, List.of(invalidBlock)))),
                createDescriptor()));
  }
}
