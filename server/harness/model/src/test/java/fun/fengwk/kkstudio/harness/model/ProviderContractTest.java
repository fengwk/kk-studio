package fun.fengwk.kkstudio.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAudioBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderProtocolEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderVideoBlock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Provider message、流增量和完整响应的结构化契约测试。 */
class ProviderContractTest {

  /** 消息 block 必须保留多模态输入、thinking、assistant tool call 和结构化 tool result。 */
  @Test
  void preservesStructuredMessageContentsAcrossRoles() {
    ProviderToolCall call = new ProviderToolCall("call-1", "read", "{\"path\":\"README.md\"}");
    ProviderMessage user =
        new ProviderMessage(
            ProviderMessageRole.USER,
            List.of(
                new ProviderTextBlock("inspect this"),
                new ProviderImageBlock("image/png", "data:image/png;base64,AQID"),
                new ProviderAudioBlock("audio/wav", "artifact://audio-1")));
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderThinkingBlock("need file content"), new ProviderToolCallBlock(call)));
    ProviderMessage tool =
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    "call-1",
                    "read",
                    List.of(
                        new ProviderTextBlock("content"),
                        new ProviderVideoBlock("video/mp4", "artifact://video-1")),
                    false,
                    "{\"bytes\":7}")));

    assertEquals(3, user.contents().size());
    assertEquals(call, ((ProviderToolCallBlock) assistant.contents().get(1)).toolCall());
    assertEquals("call-1", ((ProviderToolResultBlock) tool.contents().get(0)).toolCallId());
    assertEquals("read", ((ProviderToolResultBlock) tool.contents().get(0)).toolName());
    assertEquals(2, ((ProviderToolResultBlock) tool.contents().get(0)).contents().size());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ProviderMessage(
                ProviderMessageRole.TOOL,
                List.of(
                    new ProviderToolResultBlock("call-1", "read", List.of(), false, "{}"),
                    new ProviderToolResultBlock("call-2", "read", List.of(), false, "{}"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ProviderMessage(
                ProviderMessageRole.USER, List.of(new ProviderToolCallBlock(call))));
  }

  /** Provider 可按 source index 分别发送 id、name 和参数片段，供 Agent 后续聚合和补齐。 */
  @Test
  void acceptsPartialToolCallDeltasAndRejectsGapsWithoutData() {
    List<ProviderStreamEvent.ToolCallDelta> deltas =
        List.of(
            new ProviderStreamEvent.ToolCallDelta(0, "call-1", null, null),
            new ProviderStreamEvent.ToolCallDelta(0, null, "read", null),
            new ProviderStreamEvent.ToolCallDelta(0, null, null, "{\"path\":\"README.md\"}"));

    assertEquals("call-1", deltas.get(0).id());
    assertEquals("read", deltas.get(1).name());
    assertEquals("{\"path\":\"README.md\"}", deltas.get(2).argumentsJson());
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderStreamEvent.ToolCallDelta(0, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderStreamEvent.ToolCallDelta(-1, "call-1", null, null));
  }

  /** 原生协议事件必须非空白 eventType、非 null data，并按原样保留 data；toString 绝不输出原生 payload。 */
  @Test
  void carriesNativeProtocolEventsWithoutLeakingPayloadIntoToString() {
    String rawData = "{\"encrypted_content\":\"attempt-only-secret\"}";
    ProviderProtocolEvent event = new ProviderProtocolEvent("response.output_item.done", rawData);

    assertEquals("response.output_item.done", event.eventType());
    assertEquals(rawData, event.data());
    assertEquals(event, new ProviderProtocolEvent(event.eventType(), event.data()));
    assertTrue(event.toString().contains("response.output_item.done"));
    assertFalse(event.toString().contains("attempt-only-secret"));
    assertThrows(IllegalArgumentException.class, () -> new ProviderProtocolEvent("   ", rawData));
    assertThrows(
        NullPointerException.class, () -> new ProviderProtocolEvent("message_delta", null));
  }

  /** 现有实现不需要任何改动：只需规范化增量的实现者不覆盖 onProtocolEvent 也能编译并安全忽略原生事件；显式覆盖者按序收到事件。 */
  @Test
  void deliversProtocolEventsOnlyToExplicitImplementations() {
    ProviderProtocolEvent event = new ProviderProtocolEvent("message_delta", "{\"delta\":{}}");

    ProviderStreamHandler ignoring =
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent ignoredEvent) {}

          @Override
          public void onComplete(ProviderCompletion ignoredCompletion) {}

          @Override
          public void onError(ProviderException error) {}
        };
    ignoring.onProtocolEvent(event);

    List<ProviderProtocolEvent> received = new ArrayList<>();
    ProviderStreamHandler explicit =
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent ignoredEvent) {}

          @Override
          public void onProtocolEvent(ProviderProtocolEvent protocolEvent) {
            received.add(protocolEvent);
          }

          @Override
          public void onComplete(ProviderCompletion ignoredCompletion) {}

          @Override
          public void onError(ProviderException error) {}
        };
    explicit.onProtocolEvent(event);

    assertEquals(List.of(event), received);
  }

  /** 完整响应必须携带非空 usage，并原样保留由 Turn Engine 校验的结束原因。 */
  @Test
  void requiresCompleteResponseAccountingAndPreservesStopReason() {
    ModelUsage usage = new ModelUsage(1, 2, 0, 0, Map.of(), 0L, 3L);
    assertThrows(
        NullPointerException.class,
        () ->
            new ProviderResponse(
                "", "", List.of(), GenerationStopReason.COMPLETE, null, null, null));
    ProviderResponse response =
        new ProviderResponse(
            "", "", List.of(), GenerationStopReason.COMPLETE, usage, "req-1", "default");
    assertEquals(GenerationStopReason.COMPLETE, response.stopReason());
    assertEquals(usage, response.usage());
    assertEquals("req-1", response.requestId());
    assertEquals("default", response.serviceTier());
  }

  /** 厂商没有报告的请求标识与服务档位只能是 null，空白文本不是合法事实。 */
  @Test
  void rejectsBlankRequestIdAndServiceTier() {
    ModelUsage usage = new ModelUsage(1, 2, 0, 0, Map.of(), 0L, 3L);
    IllegalArgumentException requestId =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ProviderResponse(
                    "", "", List.of(), GenerationStopReason.COMPLETE, usage, " ", null));
    assertEquals("requestId must be null or non-blank", requestId.getMessage());
    IllegalArgumentException serviceTier =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ProviderResponse(
                    "", "", List.of(), GenerationStopReason.COMPLETE, usage, null, " "));
    assertEquals("serviceTier must be null or non-blank", serviceTier.getMessage());
  }
}
