package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.entry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.path;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedToolChain;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.succeedToolWith;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.tool;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe.wrap;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.driver.HistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.spi.driver.ToolOutcomeAppender;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** ToolOutcomeAppender 只把已稳定的 terminal 结果映射成 history Entry，不消费 upload 或二次物化。 */
class ToolOutcomeAppenderTest {

  private static final HistoryPayloadMapper PAYLOAD_MAPPER = new HistoryPayloadMapper();

  @Test
  void nonSucceededStatusesUseOrdinaryErrorPayloads() {
    for (ToolInvocationStatus status :
        List.of(
            ToolInvocationStatus.FAILED,
            ToolInvocationStatus.CANCELLED,
            ToolInvocationStatus.UNKNOWN)) {
      InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
      var chain =
          seedToolChain(store, List.of("call-1"), ModelInvocationStatus.SUCCEEDED, List.of(status));
      ToolInvocation invocation = tool(store, chain.toolInvocationIds().getFirst());
      var before = path(store, chain.turn().threadId());
      ToolOutcomeAppender.Applied applied =
          store.transaction(
              tx ->
                  ToolOutcomeAppender.append(
                      tx,
                      before.root().sessionId(),
                      chain.assistantEntryId(),
                      invocation,
                      ImageInputTier.P1080,
                      NOW));

      MessagePayload actual =
          assertInstanceOf(MessagePayload.class, entry(store, applied.headEntryId()).payload());
      assertEquals(PAYLOAD_MAPPER.toolResultPayload(invocation, ImageInputTier.P1080), actual);
    }
  }

  @Test
  void succeededStatusPersistsStableSessionResource() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    var chain =
        seedToolChain(
            store,
            List.of("call-1"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.READY));
    UUID fileToken = key(1);
    ResourceRef resource =
        new ResourceRef(
            ResourceRef.sessionResourceUri(fileToken),
            "text/plain",
            "report.txt",
            3L,
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    succeedToolWith(
        store,
        chain.toolInvocationIds().getFirst(),
        new ToolResult(
            "call-1",
            List.of(new ResourceResultContent(resource, "complete preview")),
            false,
            "{}"));
    ToolInvocation invocation = tool(store, chain.toolInvocationIds().getFirst());
    var before = path(store, chain.turn().threadId());

    ToolOutcomeAppender.Applied applied =
        store.transaction(
            tx ->
                ToolOutcomeAppender.append(
                    tx,
                    before.root().sessionId(),
                    chain.assistantEntryId(),
                    invocation,
                    ImageInputTier.P1080,
                    NOW));

    ToolResultMessageContent result =
        assertInstanceOf(
            ToolResultMessageContent.class,
            ((MessagePayload) entry(store, applied.headEntryId()).payload())
                .message()
                .contents()
                .getFirst());
    ResourceMessageContent mapped =
        assertInstanceOf(ResourceMessageContent.class, result.contents().getFirst());
    assertEquals(fileToken, mapped.fileToken());
    assertEquals("report.txt", mapped.name());
    assertEquals("complete preview", mapped.preview());
  }

  /** append 只接受 terminal Tool：READY 行被拒绝（不进入任何 Entry 追加）。 */
  @Test
  void rejectsNonTerminalToolAppend() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    var chain =
        seedToolChain(
            store,
            List.of("call-1"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.READY));
    ToolInvocation invocation = tool(store, chain.toolInvocationIds().getFirst());
    var before = path(store, chain.turn().threadId());
    var inserts = new AtomicInteger();

    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx ->
                    ToolOutcomeAppender.append(
                        wrap(
                            tx,
                            (call, next) -> {
                              if (call.operation().equals("entries.insert")) {
                                inserts.incrementAndGet();
                              }
                              return next.invoke();
                            }),
                        before.root().sessionId(),
                        chain.assistantEntryId(),
                        invocation,
                        ImageInputTier.P1080,
                        NOW)));
    assertEquals(0, inserts.get());
    assertEquals(before, path(store, chain.turn().threadId()));
  }

  /** 空结果稳定落为空 TextMessageContent，head ToolResult 仍被持久化。 */
  @Test
  void emptyResultFallsBackToEmptyText() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    var chain =
        seedToolChain(
            store,
            List.of("call-1"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.READY));
    succeedToolWith(
        store,
        chain.toolInvocationIds().getFirst(),
        new ToolResult("call-1", List.of(), false, "{}"));
    ToolInvocation invocation = tool(store, chain.toolInvocationIds().getFirst());
    var before = path(store, chain.turn().threadId());

    ToolOutcomeAppender.Applied applied =
        store.transaction(
            tx ->
                ToolOutcomeAppender.append(
                    tx,
                    before.root().sessionId(),
                    chain.assistantEntryId(),
                    invocation,
                    ImageInputTier.P1080,
                    NOW));

    ToolResultMessageContent result =
        assertInstanceOf(
            ToolResultMessageContent.class,
            ((MessagePayload) entry(store, applied.headEntryId()).payload())
                .message()
                .contents()
                .getFirst());
    assertEquals(List.of(new TextMessageContent("")), result.contents());
  }
}
