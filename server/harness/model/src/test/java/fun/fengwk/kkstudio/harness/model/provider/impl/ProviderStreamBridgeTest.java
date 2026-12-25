package fun.fengwk.kkstudio.harness.model.provider.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderProtocolEvent;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderOpaqueBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRedactedThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallDiagnostic;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link ProviderStreamBridge} 权威生命周期契约测试。
 *
 * <p>四个协议适配器共用同一个桥接器，所以它的 terminal-once 与 handler 回调封口语义只在这里锁定一次；各协议自己的原生事件次序与
 * 端到端取消语义由对应协议包的集成测试覆盖。
 */
class ProviderStreamBridgeTest {

  /** 测试意图：正常路径下增量与 complete 各交付一次，complete 之后到达的增量、error 不再交付，未取消也未封口 handler 失败。 */
  @Test
  void normalDispatchAndComplete() {
    List<ProviderStreamEvent> events = new ArrayList<>();
    AtomicInteger completedCount = new AtomicInteger();
    AtomicInteger errorCount = new AtomicInteger();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {
                events.add(event);
              }

              @Override
              public void onComplete(ProviderCompletion completion) {
                completedCount.incrementAndGet();
              }

              @Override
              public void onError(ProviderException error) {
                errorCount.incrementAndGet();
              }
            });

    bridge.emitEvent(new ProviderStreamEvent.TextDelta("hi"));
    assertEquals(1, events.size());
    assertFalse(bridge.handlerFailed());

    bridge.emitComplete(dummyCompletion());
    assertEquals(1, completedCount.get());

    bridge.emitEvent(new ProviderStreamEvent.TextDelta("more"));
    bridge.emitError(new ProviderException(ProviderErrorKind.TRANSIENT, "late error"));
    assertEquals(1, events.size());
    assertEquals(0, errorCount.get());
  }

  /** 测试意图：complete 是终态，随后的 complete 与 error 都不得再进入 handler。 */
  @Test
  void terminalOnceCompletionWinsOverLaterError() {
    AtomicInteger completedCount = new AtomicInteger();
    AtomicInteger errorCount = new AtomicInteger();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {}

              @Override
              public void onComplete(ProviderCompletion completion) {
                completedCount.incrementAndGet();
              }

              @Override
              public void onError(ProviderException error) {
                errorCount.incrementAndGet();
              }
            });

    bridge.emitComplete(dummyCompletion());
    bridge.emitComplete(dummyCompletion());
    bridge.emitError(new ProviderException(ProviderErrorKind.TRANSIENT, "error"));

    assertEquals(1, completedCount.get());
    assertEquals(0, errorCount.get());
  }

  /** 测试意图：error 是终态，随后的 error 与 complete 都不得再进入 handler。 */
  @Test
  void terminalOnceErrorWinsOverLaterCompletion() {
    AtomicInteger completedCount = new AtomicInteger();
    AtomicInteger errorCount = new AtomicInteger();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {}

              @Override
              public void onComplete(ProviderCompletion completion) {
                completedCount.incrementAndGet();
              }

              @Override
              public void onError(ProviderException error) {
                errorCount.incrementAndGet();
              }
            });

    bridge.emitError(new ProviderException(ProviderErrorKind.TRANSIENT, "first"));
    bridge.emitError(new ProviderException(ProviderErrorKind.TRANSIENT, "second"));
    bridge.emitComplete(dummyCompletion());

    assertEquals(1, errorCount.get());
    assertEquals(0, completedCount.get());
  }

  /** 测试意图：原生协议帧与规范化增量共用同一派发闸门——取消或终态后一律静默；原生帧本身不消耗终态，成功终态仍可交付。 */
  @Test
  void protocolEventSharesDispatchGateAndDoesNotChangeTerminalState() {
    List<ProviderProtocolEvent> protocolEvents = new ArrayList<>();
    AtomicInteger completedCount = new AtomicInteger();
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
              public void onComplete(ProviderCompletion completion) {
                completedCount.incrementAndGet();
              }

              @Override
              public void onError(ProviderException error) {}
            });

    bridge.emitProtocolEvent(new ProviderProtocolEvent("message", "{\"id\":\"1\"}"));
    assertEquals(1, protocolEvents.size());
    assertEquals("message", protocolEvents.get(0).eventType());
    assertEquals("{\"id\":\"1\"}", protocolEvents.get(0).data());

    // 原生帧只做观测，不改变 terminal 状态：成功终态仍必须交付一次
    bridge.emitComplete(dummyCompletion());
    assertEquals(1, completedCount.get());

    // 终态之后不再派发原生帧
    bridge.emitProtocolEvent(new ProviderProtocolEvent("message", "{\"id\":\"2\"}"));
    assertEquals(1, protocolEvents.size());
  }

  /** 测试意图：handler 抛出的异常必须原样传播，同时把流封口并标记 handlerFailed，使随后的传输失败不再二次进入 onError。 */
  @Test
  void handlerThrowSealsTerminalAndReportsHandlerFailure() {
    AtomicInteger completedCount = new AtomicInteger();
    AtomicInteger errorCount = new AtomicInteger();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {
                throw new ProviderException(ProviderErrorKind.INVALID_REQUEST, "handler failed");
              }

              @Override
              public void onComplete(ProviderCompletion completion) {
                completedCount.incrementAndGet();
              }

              @Override
              public void onError(ProviderException error) {
                errorCount.incrementAndGet();
              }
            });

    assertThrows(
        ProviderException.class, () -> bridge.emitEvent(new ProviderStreamEvent.TextDelta("boom")));
    assertTrue(bridge.handlerFailed());

    bridge.emitComplete(dummyCompletion());
    bridge.emitError(new ProviderException(ProviderErrorKind.TRANSIENT, "late transport error"));
    assertEquals(0, completedCount.get());
    assertEquals(0, errorCount.get());
  }


  @Test
  void sanitizesReadOnlyModelOutputAndPreservesArgumentsAndOpaqueData() {
    List<ProviderStreamEvent> events = new ArrayList<>();
    List<ProviderCompletion> completions = new ArrayList<>();
    ProviderStreamBridge bridge =
        new ProviderStreamBridge(
            new ProviderStreamHandler() {
              @Override
              public void onEvent(ProviderStreamEvent event) {
                events.add(event);
              }

              @Override
              public void onComplete(ProviderCompletion completion) {
                completions.add(completion);
              }

              @Override
              public void onError(ProviderException error) {}
            });

    String rawArguments = "{\"k\":\"a\u0000b\"}";
    bridge.emitEvent(new ProviderStreamEvent.TextDelta("a\u0000b"));
    bridge.emitEvent(new ProviderStreamEvent.ThinkingDelta("t\u0000h"));
    bridge.emitEvent(
        new ProviderStreamEvent.ToolCallDelta(0, "id\u0000x", "na\u0000me", rawArguments));
    assertEquals(new ProviderStreamEvent.TextDelta("a\uFFFDb"), events.get(0));
    assertEquals(new ProviderStreamEvent.ThinkingDelta("t\uFFFDh"), events.get(1));
    assertEquals(
        new ProviderStreamEvent.ToolCallDelta(
            0, "id\uFFFDx", "na\uFFFDme", rawArguments),
        events.get(2));

    JsonNodeFactory nodes = JsonNodeFactory.instance;
    ProviderBlockData blockData =
        new ProviderBlockData(
            ProviderReplayFormat.OPENAI_RESPONSES,
            new ProviderReplayAffinity(ProviderType.OPENAI_RESPONSES, "openai", "model"),
            "sig\u0000",
            "enc\u0000",
            "item\u0000",
            "type\u0000",
            "ct\u0000",
            false,
            null,
            true,
            nodes.objectNode().set("native", nodes.stringNode("n\u0000v")));
    ProviderToolCall call =
        new ProviderToolCall("id\u0000x", "na\u0000me", rawArguments);
    ProviderToolCallDiagnostic diagnostic =
        new ProviderToolCallDiagnostic(1, "d\u0000id", "d\u0000name", "p\u0000a", "m\u0000sg");
    ProviderResponse response =
        new ProviderResponse(
            List.of(
                new ProviderTextBlock("a\u0000b", blockData),
                new ProviderThinkingBlock("t\u0000h", blockData),
                new ProviderToolCallBlock(call, blockData),
                new ProviderRedactedThinkingBlock("red\u0000data", blockData),
                new ProviderOpaqueBlock("opaque\u0000type", blockData)),
            GenerationStopReason.COMPLETE,
            new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L),
            "req\u0000id",
            "tier\u0000x",
            "{}",
            List.of(diagnostic),
            null);
    bridge.emitComplete(new ProviderCompletion(response));

    ProviderResponse sanitized = completions.getFirst().response();
    assertEquals("a\uFFFDb", ((ProviderTextBlock) sanitized.blocks().get(0)).text());
    assertSame(blockData, ((ProviderTextBlock) sanitized.blocks().get(0)).providerBlockData());
    assertEquals("t\uFFFDh", ((ProviderThinkingBlock) sanitized.blocks().get(1)).thinking());
    ProviderToolCall sanitizedCall =
        ((ProviderToolCallBlock) sanitized.blocks().get(2)).toolCall();
    assertEquals("id\uFFFDx", sanitizedCall.id());
    assertEquals("na\uFFFDme", sanitizedCall.name());
    assertEquals(rawArguments, sanitizedCall.argumentsJson());
    ProviderRedactedThinkingBlock redacted =
        (ProviderRedactedThinkingBlock) sanitized.blocks().get(3);
    assertEquals("red\u0000data", redacted.data());
    assertSame(blockData, redacted.providerBlockData());
    ProviderOpaqueBlock opaque = (ProviderOpaqueBlock) sanitized.blocks().get(4);
    assertEquals("opaque\u0000type", opaque.blockType());
    assertSame(blockData, opaque.providerBlockData());
    assertEquals("req\uFFFD" + "id", sanitized.requestId());
    assertEquals("tier\uFFFDx", sanitized.serviceTier());
    ProviderToolCallDiagnostic sanitizedDiagnostic = sanitized.toolCallDiagnostics().getFirst();
    assertEquals("d\uFFFD" + "id", sanitizedDiagnostic.id());
    assertEquals("d\uFFFDname", sanitizedDiagnostic.name());
    assertEquals("p\u0000a", sanitizedDiagnostic.partialArguments());
    assertEquals("m\uFFFDsg", sanitizedDiagnostic.message());
  }

  private static ProviderCompletion dummyCompletion() {
    ProviderResponse response =
        new ProviderResponse(
            "text",
            "",
            List.of(),
            GenerationStopReason.COMPLETE,
            new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L),
            "req1",
            "tier1");
    return new ProviderCompletion(response);
  }

  private static class NoopHandler implements ProviderStreamHandler {

    @Override
    public void onEvent(ProviderStreamEvent event) {}

    @Override
    public void onComplete(ProviderCompletion completion) {}

    @Override
    public void onError(ProviderException error) {}
  }
}
