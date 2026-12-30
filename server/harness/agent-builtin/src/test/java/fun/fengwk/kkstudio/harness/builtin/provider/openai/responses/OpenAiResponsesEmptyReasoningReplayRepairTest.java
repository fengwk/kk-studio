package fun.fengwk.kkstudio.harness.builtin.provider.openai.responses;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.request.ProviderMessageProjector;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ScriptedProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.ServerSentEvent;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** Responses reasoning metadata is persisted on the content block that owns each native item. */
class OpenAiResponsesEmptyReasoningReplayRepairTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final ModelVariant VARIANT =
      new ModelVariant("default", "medium", PromptCacheRetention.NONE, null);
  private static final String MODEL = "MiniMax-M2";

  private ProviderDescriptor descriptor() {
    return descriptor(ProviderType.OPENAI_RESPONSES);
  }

  private ProviderDescriptor descriptor(ProviderType type) {
    return new ProviderDescriptor(
        "minimax_test",
        type,
        "https://api.example.com/v1",
        new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));
  }

  private ProviderRequest request(List<ProviderMessage> messages) {
    return new ProviderRequest(
        new ModelDescriptor(
            id(303), id(216), MODEL, Set.of(ModelInputModality.TEXT), true, true, false, false),
        VARIANT,
        1024,
        "Test system instruction.",
        messages,
        List.of(),
        ProviderCacheControl.none());
  }

  private ProviderResponse accumulate(String responseEvent) {
    return ScriptedProvider.respond(
        descriptor(), request(List.of()), new ServerSentEvent(null, responseEvent));
  }

  @Test
  void placeholderOnlyReplaysStreamedThinkingAsSemanticText() throws Exception {
    ProviderResponse response =
        ScriptedProvider.respond(
            descriptor(),
            request(List.of()),
            new ServerSentEvent(
                null,
                """
            {"type":"response.reasoning_summary_text.delta","output_index":0,"summary_index":0,"delta":"Visible summary."}
            """),
            new ServerSentEvent(
                null,
                """
            {"type":"response.completed","response":{"id":"resp_empty","status":"completed",
             "usage":{"input_tokens":10,"output_tokens":5},"output":[{"type":"reasoning","summary":[]}]}}
            """));
    assertEquals(List.of(new ProviderThinkingBlock("Visible summary.")), response.blocks());
    JsonNode input =
        MAPPER
            .readTree(ScriptedProvider.requestBody(descriptor(), request(roundTrip(response))))
            .get("input");
    assertEquals(2, input.size());
    assertEquals(
        MAPPER.readTree(
            """
        {"type":"message","role":"assistant","content":[{"type":"output_text","text":"Visible summary."}]}
        """),
        input.get(1));
  }

  @Test
  void mixedPlaceholderReplaysNativelyButChatReceivesOnlyText() throws Exception {
    String event =
        """
            {"type":"response.completed","response":{"id":"resp_empty","status":"completed",
             "usage":{"input_tokens":10,"output_tokens":5},"output":[
              {"type":"reasoning","summary":[]},
              {"type":"message","role":"assistant","content":[
               {"type":"output_text","text":"The fix is bounded."}]}]}}
            """;
    ProviderResponse response = accumulate(event);
    assertEquals("The fix is bounded.", response.text());
    assertEquals(2, response.blocks().size());
    assertEquals(
        "reasoning",
        assertInstanceOf(ProviderOpaqueBlock.class, response.blocks().get(0)).blockType());
    ProviderTextBlock text = assertInstanceOf(ProviderTextBlock.class, response.blocks().get(1));
    assertEquals(response.text(), text.text());
    ProviderRequest next = request(roundTrip(response));
    assertNativeReplay(event, next);
    JsonNode messages =
        MAPPER
            .readTree(ScriptedProvider.requestBody(descriptor(ProviderType.OPENAI), next))
            .get("messages");
    assertEquals(3, messages.size());
    assertEquals(
        MAPPER.readTree(
            """
        {"role":"assistant","content":"The fix is bounded."}
        """),
        messages.get(2));
  }

  /**
   * Encrypted reasoning data survives the durable message codec and is replayed with its owner
   * block.
   */
  @Test
  void encryptedReasoningBlockSurvivesDurableRoundTripAndReplay() throws Exception {
    String event =
        """
        {"type":"response.completed","response":{"id":"resp_native","status":"completed",
         "usage":{"input_tokens":10,"output_tokens":5},"output":[
          {"id":"rs_native","type":"reasoning","encrypted_content":"opaque-cipher",
           "summary":[{"type":"summary_text","text":"Weigh the tradeoffs."}]},
          {"id":"msg_native","type":"message","role":"assistant","status":"completed",
           "content":[{"type":"output_text","text":"The fix is bounded.","annotations":[]}]}
         ]}}
        """;
    ProviderResponse response = accumulate(event);
    ProviderThinkingBlock thinking = (ProviderThinkingBlock) response.blocks().get(0);
    ProviderBlockData data = thinking.providerBlockData();
    assertNotNull(data);
    assertEquals(ProviderReplayFormat.OPENAI_RESPONSES, data.protocol());
    assertEquals("opaque-cipher", data.encryptedContent());
    assertEquals("rs_native", data.itemId());
    assertTrue(data.itemStart());

    assertNativeReplay(event, request(roundTrip(response)));
  }

  private List<ProviderMessage> roundTrip(ProviderResponse response) throws Exception {
    MessagePayload payload =
        new BuiltinHistoryPayloadMapper().assistantPayload(response, List.of(), null, null, null);
    HistoryEntryPayloadJsonCodec codec = new HistoryEntryPayloadJsonCodec();
    MessagePayload durable =
        (MessagePayload) codec.decode(EntryType.MESSAGE, codec.encode(payload));
    assertEquals(payload, durable);

    return new ProviderMessageProjector()
        .projectSources(
            List.of(
                ProviderMessageProjector.ProjectedMessage.of(
                    new AgentMessage(
                        AgentMessageRole.USER, List.of(new TextMessageContent("continue")))),
                ProviderMessageProjector.ProjectedMessage.of(durable.message())));
  }

  private void assertNativeReplay(String event, ProviderRequest next) throws Exception {
    JsonNode encoded =
        MAPPER.readTree(ScriptedProvider.requestBody(descriptor(), next)).get("input");
    JsonNode expectedOutput = MAPPER.readTree(event).path("response").path("output");
    assertEquals(3, encoded.size());
    assertEquals(expectedOutput.get(0), encoded.get(1));
    assertEquals(expectedOutput.get(1), encoded.get(2));
  }
}
