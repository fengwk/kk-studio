package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 验证 OpenAI Responses 思考过程、加密推理保留与带工具回放语义。 */
class OpenAiResponsesThinkingTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final String VALID_PREFIX_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final ModelVariant DEFAULT_VARIANT =
      new ModelVariant("default", null, PromptCacheRetention.NONE, null);

  private ProviderDescriptor createDescriptor() {
    return new ProviderDescriptor(
        "openai_test",
        ProviderType.OPENAI_RESPONSES,
        "https://api.openai.com/v1",
        new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(60)));
  }

  private ModelDescriptor createModel() {
    return new ModelDescriptor(
        "openai_test",
        "gpt-5.4-mini",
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
        "Test system instruction.",
        messages != null ? messages : List.of(),
        List.of(),
        ProviderCacheControl.none());
  }

  /** 对应 upstream should_return_reasoning_summary：验证模型推理摘要流式输出与累加。 */
  @Test
  void should_return_reasoning_summary() throws Exception {
    List<ProviderStreamEvent> events = new ArrayList<>();
    ProviderRequest req = request(List.of());
    OpenAiResponsesStreamAccumulator acc =
        new OpenAiResponsesStreamAccumulator(req, createDescriptor(), events::add);

    acc.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_th\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"summary\":[]}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"summary_index\":0,\"delta\":\"Step 1: analyze\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_summary_text.done\",\"output_index\":0,\"summary_index\":0,\"text\":\"Step 1: analyze\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Step 1: analyze\"}]}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_th\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}"));

    ProviderResponse resp = acc.finish().response();
    assertEquals("Step 1: analyze", resp.thinking());
    assertEquals(1, events.size());
    assertTrue(events.get(0) instanceof ProviderStreamEvent.ThinkingDelta);
    assertEquals("Step 1: analyze", ((ProviderStreamEvent.ThinkingDelta) events.get(0)).text());
  }

  /** 对应 upstream should_not_return_reasoning_summary_when_not_requested：未产生推理输出时 thinking 为空。 */
  @Test
  void should_not_return_reasoning_summary_when_not_requested() throws Exception {
    ProviderRequest req = request(List.of());
    OpenAiResponsesStreamAccumulator acc =
        new OpenAiResponsesStreamAccumulator(req, createDescriptor(), e -> {});

    acc.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_no_th\"}}"));
    acc.processEvent(
        MAPPER.readTree("{\"type\":\"response.output_text.delta\",\"delta\":\"Just answer\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_no_th\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}"));

    ProviderResponse resp = acc.finish().response();
    assertEquals("", resp.thinking());
    assertEquals("Just answer", resp.text());
  }

  /**
   * 对应 upstream should_return_encrypted_reasoning_and_send_it_back__single_tool_call： 验证单工具调用场景下保留
   * encrypted_content 并能在下一轮原样发送回服务端。
   */
  @Test
  void should_return_encrypted_reasoning_and_send_it_back__single_tool_call() throws Exception {
    ProviderDescriptor desc = createDescriptor();

    // 1. Accumulator 接收带有 encrypted_content 的 reasoning 和 function_call
    ProviderRequest req1 =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("call tool")))));

    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();
    OpenAiResponsesEncodedRequest encReq1 = encoder.encode(req1, desc);

    OpenAiResponsesStreamAccumulator acc =
        new OpenAiResponsesStreamAccumulator(req1, desc, e -> {});

    acc.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_enc\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_enc\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_blob_123\",\"summary\":[]}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_enc\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_blob_123\",\"summary\":[]}}"));

    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":1,"
                + "\"item\":{\"id\":\"fc_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"query\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.delta\",\"output_index\":1,\"call_id\":\"call_1\",\"delta\":\"{}\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"output_index\":1,\"call_id\":\"call_1\",\"arguments\":\"{}\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":1,"
                + "\"item\":{\"id\":\"fc_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"query\",\"arguments\":\"{}\"}}"));

    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_enc\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}"));

    ProviderResponse resp = acc.finish().response();
    assertEquals(2, resp.blocks().size());
    ProviderOpaqueBlock reasoning = (ProviderOpaqueBlock) resp.blocks().get(0);
    assertEquals("reasoning", reasoning.providerBlockData().itemType());
    assertEquals("enc_blob_123", reasoning.providerBlockData().encryptedContent());
    assertEquals("rs_enc", reasoning.providerBlockData().itemId());
    ProviderToolCallBlock nativeCall = (ProviderToolCallBlock) resp.blocks().get(1);
    assertEquals("function_call", nativeCall.providerBlockData().itemType());

    // 2. 将带有原生 metadata 的 assistant blocks 放入后续请求
    ProviderMessage assistantMsg =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, resp.blocks());

    ProviderMessage toolResultMsg =
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    "call_1", "query", List.of(new ProviderTextBlock("res")), false, null)));

    ProviderRequest req2 =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("call tool"))),
                assistantMsg,
                toolResultMsg));

    OpenAiResponsesEncodedRequest encReq2 = encoder.encode(req2, desc);
    JsonNode root2 = MAPPER.readTree(encReq2.bodyUtf8Bytes());

    JsonNode input2 = root2.get("input");
    assertEquals(4, input2.size());
    assertEquals("message", input2.get(0).path("type").asString(""));
    assertEquals("reasoning", input2.get(1).path("type").asString(""));
    assertEquals("enc_blob_123", input2.get(1).path("encrypted_content").asString(""));
    assertEquals("function_call", input2.get(2).path("type").asString(""));
    assertEquals("function_call_output", input2.get(3).path("type").asString(""));
  }

  /**
   * 对应 upstream should_return_encrypted_reasoning_and_send_it_back__two_parallel_tool_calls：
   * 验证并发多工具调用时完整的加密推理与工具项原样有序回放。
   */
  @Test
  void should_return_encrypted_reasoning_and_send_it_back__two_parallel_tool_calls()
      throws Exception {
    ProviderDescriptor desc = createDescriptor();
    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();

    ProviderRequest req1 =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("parallel calls")))));
    OpenAiResponsesEncodedRequest encReq1 = encoder.encode(req1, desc);

    OpenAiResponsesStreamAccumulator acc =
        new OpenAiResponsesStreamAccumulator(req1, desc, e -> {});

    acc.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_2tools\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_2\",\"type\":\"reasoning\",\"encrypted_content\":\"blob_p\",\"summary\":[]}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":1,"
                + "\"item\":{\"id\":\"fc_p1\",\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"t1\",\"arguments\":\"{}\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":2,"
                + "\"item\":{\"id\":\"fc_p2\",\"type\":\"function_call\",\"call_id\":\"c2\",\"name\":\"t2\",\"arguments\":\"{}\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_2tools\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}"));

    ProviderResponse response = acc.finish().response();
    assertEquals(3, response.blocks().size());
    ProviderOpaqueBlock reasoning = (ProviderOpaqueBlock) response.blocks().get(0);
    assertEquals("reasoning", reasoning.providerBlockData().itemType());
    assertEquals("blob_p", reasoning.providerBlockData().encryptedContent());
    assertEquals("c1", ((ProviderToolCallBlock) response.blocks().get(1)).toolCall().id());
    assertEquals("c2", ((ProviderToolCallBlock) response.blocks().get(2)).toolCall().id());

    ProviderMessage assistantMsg =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, response.blocks());

    ProviderRequest req2 =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("parallel calls"))),
                assistantMsg));

    OpenAiResponsesEncodedRequest encReq2 = encoder.encode(req2, desc);
    JsonNode root = MAPPER.readTree(encReq2.bodyUtf8Bytes());
    JsonNode input = root.get("input");
    assertEquals(4, input.size());
    assertEquals("reasoning", input.get(1).path("type").asString(""));
    assertEquals("c1", input.get(2).path("call_id").asString(""));
    assertEquals("c2", input.get(3).path("call_id").asString(""));
  }

  /**
   * 精确非对称回归测试： output_item.done 包含 encrypted_content，而 terminal response.completed 包含相同的 reasoning
   * id 与 summary， 但省略了 encrypted_content；验证持久化 replay state 与下一轮请求中均完整保留并回传该 encrypted_content
   * blob。
   */
  @Test
  void preservesStreamedEncryptedReasoningAcrossTerminalAndReplay() throws Exception {
    ProviderDescriptor desc = createDescriptor();
    OpenAiResponsesRequestEncoder encoder = new OpenAiResponsesRequestEncoder();

    ProviderRequest req1 =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("asymmetric test")))));
    OpenAiResponsesEncodedRequest encReq1 = encoder.encode(req1, desc);

    OpenAiResponsesStreamAccumulator acc =
        new OpenAiResponsesStreamAccumulator(req1, desc, e -> {});

    // 1. 流式阶段：created -> reasoning added -> summary delta -> reasoning output_item.done (带
    // encrypted_content)
    acc.processEvent(
        MAPPER.readTree("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_asym\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_asym_1\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_blob_asym_999\",\"summary\":[]}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"summary_index\":0,\"delta\":\"Deliberating deeply\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,"
                + "\"item\":{\"id\":\"rs_asym_1\",\"type\":\"reasoning\",\"encrypted_content\":\"enc_blob_asym_999\","
                + "\"summary\":[{\"type\":\"summary_text\",\"text\":\"Deliberating deeply\"}]}}"));

    // 2. 工具调用阶段：added -> arguments.done -> output_item.done
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.added\",\"output_index\":1,"
                + "\"item\":{\"id\":\"fc_asym\",\"type\":\"function_call\",\"call_id\":\"call_asym\",\"name\":\"do_search\"}}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.function_call_arguments.done\",\"output_index\":1,\"call_id\":\"call_asym\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}"));
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.output_item.done\",\"output_index\":1,"
                + "\"item\":{\"id\":\"fc_asym\",\"type\":\"function_call\",\"call_id\":\"call_asym\",\"name\":\"do_search\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}}"));

    // 3. 终态 completed：显式提供 output 数组，包含同 id + summary 的 reasoning，但省略 encrypted_content！
    acc.processEvent(
        MAPPER.readTree(
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_asym\",\"status\":\"completed\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5},"
                + "\"output\":["
                + "{\"type\":\"reasoning\",\"id\":\"rs_asym_1\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Deliberating deeply\"}]},"
                + "{\"type\":\"function_call\",\"id\":\"fc_asym\",\"call_id\":\"call_asym\",\"name\":\"do_search\",\"arguments\":\"{\\\"q\\\":\\\"test\\\"}\"}"
                + "]}}"));

    ProviderResponse resp = acc.finish().response();
    assertEquals("Deliberating deeply", resp.thinking());
    assertEquals(1, resp.toolCalls().size());
    assertEquals("call_asym", resp.toolCalls().get(0).id());

    // 4. encrypted_content remains attached to its reasoning block after terminal reconciliation.
    ProviderThinkingBlock reasoning = (ProviderThinkingBlock) resp.blocks().getFirst();
    assertEquals("enc_blob_asym_999", reasoning.providerBlockData().encryptedContent());
    assertEquals("rs_asym_1", reasoning.providerBlockData().itemId());
    assertEquals("Deliberating deeply", reasoning.thinking());

    // 5. The same assistant blocks replay the encrypted content on the next request.
    ProviderMessage assistantMsg =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, resp.blocks());

    ProviderMessage toolResultMsg =
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    "call_asym",
                    "do_search",
                    List.of(new ProviderTextBlock("search result")),
                    false,
                    null)));

    ProviderRequest req2 =
        request(
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("asymmetric test"))),
                assistantMsg,
                toolResultMsg));

    OpenAiResponsesEncodedRequest encReq2 = encoder.encode(req2, desc);
    JsonNode root2 = MAPPER.readTree(encReq2.bodyUtf8Bytes());

    JsonNode input2 = root2.get("input");
    assertEquals(4, input2.size());
    assertEquals("message", input2.get(0).path("type").asString(""));
    // input2[1] 必须是带有 encrypted_content 的 reasoning 回放项
    assertEquals("reasoning", input2.get(1).path("type").asString(""));
    assertEquals("enc_blob_asym_999", input2.get(1).path("encrypted_content").asString(""));
    assertEquals(
        "Deliberating deeply", input2.get(1).path("summary").get(0).path("text").asString(""));
    // input2[2] 是 function_call，input2[3] 是 function_call_output
    assertEquals("function_call", input2.get(2).path("type").asString(""));
    assertEquals("call_asym", input2.get(2).path("call_id").asString(""));
    assertEquals("function_call_output", input2.get(3).path("type").asString(""));
  }
}
