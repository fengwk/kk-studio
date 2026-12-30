package fun.fengwk.kkstudio.harness.builtin.provider;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.builtin.request.ProviderMessageProjector;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderJsonBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ScriptedProvider;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * 四协议历史保真的生产路径夹具：assistant JSON 诊断的合法文本投影，以及 bindings/environment 变化后的跨协议语义回退。
 *
 * <p>全部通过四个真实 provider 实际发出的请求体观察最终 wire；数据为合成标记，不触碰网络，也不回显任何真实历史或凭据。
 */
class AssistantHistoryFallbackWireTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final String JSON_DIAGNOSTIC = "{\"synthetic\":\"tool_call_diagnostic\"}";
  private static final String TEXT = "synthetic assistant answer";
  private static final ModelCallTimeoutPolicy TIMEOUT_POLICY =
      new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10));

  /**
   * 意图：assistant 的 {@code ProviderJsonBlock} 诊断在四个协议都必须投影为合法文本，而不是 INVALID_REQUEST； 且不得被伪装成原生
   * reasoning/thinking 结构。
   */
  @Test
  void assistantJsonDiagnosticProjectsAsLegalTextAcrossFourProtocols() throws Exception {
    List<ProviderContentBlock> contents = List.of(new ProviderJsonBlock(JSON_DIAGNOSTIC));

    JsonNode chatWire = encode(chatDescriptor(), assistantRequest(chatModel(), contents));
    JsonNode chatAssistant = itemWithRole(chatWire.path("messages"), "assistant");
    assertTrue(chatAssistant.path("content").asString("").contains(JSON_DIAGNOSTIC));

    JsonNode responsesInput =
        encode(responsesDescriptor(), assistantRequest(responsesModel(), contents)).path("input");
    JsonNode responsesText = itemOfType(responsesInput, "message").path("content").get(0);
    assertEquals("output_text", responsesText.path("type").asString(""));
    assertTrue(responsesText.path("text").asString("").contains(JSON_DIAGNOSTIC));

    JsonNode geminiParts =
        itemWithRole(
                encode(geminiDescriptor(), assistantRequest(geminiModel(), contents))
                    .path("contents"),
                "model")
            .path("parts");
    assertEquals(JSON_DIAGNOSTIC, geminiParts.get(0).path("text").asString(""));
    assertFalse(geminiParts.get(0).has("thought"), "JSON diagnostic must not be forged as thought");

    JsonNode anthropicContent =
        itemWithRole(
                encode(anthropicDescriptor(), assistantRequest(anthropicModel(), contents))
                    .path("messages"),
                "assistant")
            .path("content");
    assertEquals("text", anthropicContent.get(0).path("type").asString(""));
    assertEquals(JSON_DIAGNOSTIC, anthropicContent.get(0).path("text").asString(""));
  }

  /**
   * Historical tool calls remain native on the wire even when absent from the current binding set.
   */
  @Test
  void projectedHistoricalCallEncodesAcrossFourProtocols() throws Exception {
    AgentMessage assistant =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                new TextMessageContent(TEXT),
                new ToolCallMessageContent("call-native", "lookup", "lookup", "{}"),
                new ToolCallMessageContent(
                    "call-unbound", "bash", "bash", "{\"cmd\":\"ls\"}", "run bash")));
    AgentMessage nativeResult =
        new AgentMessage(
            AgentMessageRole.TOOL,
            List.of(
                new ToolResultMessageContent(
                    "call-native",
                    "lookup",
                    "lookup",
                    List.of(new TextMessageContent("native output")),
                    false,
                    "{}")));

    // 当前 request 没有 bash binding，历史中的调用及其参数仍须保留为原生调用。
    List<ProviderMessage> projected =
        new ProviderMessageProjector()
            .projectSources(
                List.of(
                    ProviderMessageProjector.ProjectedMessage.of(assistant),
                    ProviderMessageProjector.ProjectedMessage.of(nativeResult)));

    assertEquals(TEXT, ((ProviderTextBlock) projected.get(0).contents().get(0)).text());
    assertEquals(
        "call-native",
        ((ProviderToolCallBlock) projected.get(0).contents().get(1)).toolCall().id());

    assertProjectedWireContainsHistoricalCalls(
        encode(chatDescriptor(), request(chatModel(), projected)));
    assertProjectedWireContainsHistoricalCalls(
        encode(responsesDescriptor(), request(responsesModel(), projected)));
    assertProjectedWireContainsHistoricalCalls(
        encode(geminiDescriptor(), request(geminiModel(), projected)));
    assertProjectedWireContainsHistoricalCalls(
        encode(anthropicDescriptor(), request(anthropicModel(), projected)));
  }

  private static void assertProjectedWireContainsHistoricalCalls(JsonNode wire) {
    String text = wire.toString();
    assertTrue(text.contains("lookup"), "native call must survive into the wire: " + text);
    assertTrue(text.contains(TEXT), "assistant text must survive into the wire");
    assertTrue(text.contains("call-unbound"), "historical tool-call identity must be preserved");
    assertTrue(text.contains("bash"), "historical tool name must be preserved");
    assertTrue(text.contains("ls"), "historical tool arguments must be preserved");
  }

  private static ModelDescriptor chatModel() {
    return model(id(305), id(216), "gpt-synthetic");
  }

  private static ModelDescriptor responsesModel() {
    return model(id(303), id(217), "gpt-synthetic");
  }

  private static ModelDescriptor anthropicModel() {
    return model(id(302), id(218), "claude-synthetic");
  }

  private static ModelDescriptor geminiModel() {
    return model(id(304), id(219), "gemini-synthetic");
  }

  private static ModelDescriptor model(Long providerRef, Long modelRef, String modelId) {
    return new ModelDescriptor(
        providerRef, modelRef, modelId, Set.of(ModelInputModality.TEXT), true, true, false, false);
  }

  private static ProviderDescriptor descriptor(ProviderType type, String providerName) {
    return new ProviderDescriptor(providerName, type, "https://example.invalid/v1", TIMEOUT_POLICY);
  }

  private static ProviderDescriptor chatDescriptor() {
    return descriptor(ProviderType.OPENAI, "openai_chat_synthetic");
  }

  private static ProviderDescriptor responsesDescriptor() {
    return descriptor(ProviderType.OPENAI_RESPONSES, "responses_synthetic");
  }

  private static ProviderDescriptor anthropicDescriptor() {
    return descriptor(ProviderType.ANTHROPIC, "anthropic_synthetic");
  }

  private static ProviderDescriptor geminiDescriptor() {
    return descriptor(ProviderType.GOOGLE, "gemini_synthetic");
  }

  private static ProviderRequest assistantRequest(
      ModelDescriptor model, List<ProviderContentBlock> contents) {
    return new ProviderRequest(
        model,
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "Synthetic system instruction.",
        List.of(new ProviderMessage(ProviderMessageRole.ASSISTANT, contents)),
        List.of(),
        ProviderCacheControl.none());
  }

  private static ProviderRequest request(ModelDescriptor model, List<ProviderMessage> messages) {
    return new ProviderRequest(
        model,
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "Synthetic system instruction.",
        messages,
        List.of(),
        ProviderCacheControl.none());
  }

  private static JsonNode encode(ProviderDescriptor descriptor, ProviderRequest request)
      throws Exception {
    return MAPPER.readTree(ScriptedProvider.requestBody(descriptor, request));
  }

  private static JsonNode itemOfType(JsonNode array, String type) {
    for (JsonNode item : array) {
      if (type.equals(item.path("type").asString(""))) {
        return item;
      }
    }
    throw new AssertionError("no item of type " + type + " in " + array);
  }

  private static JsonNode itemWithRole(JsonNode array, String role) {
    for (JsonNode item : array) {
      if (role.equals(item.path("role").asString(""))) {
        return item;
      }
    }
    throw new AssertionError("no item with role " + role + " in " + array);
  }
}
