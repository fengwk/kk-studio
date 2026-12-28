package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;

/** Local Driver 明确声明原生工具尾部与最终回答的关系，不依赖 rendererKey。 */
class LocalAgentDriverFinalAnswerTest {

  private final LocalAgentDriver driver = new LocalAgentDriver(worker());
  private static final UUID SESSION = UUID.randomUUID();

  private static LocalTurnWorker worker() {
    return new LocalTurnWorker(
        proxy(HarnessStore.class),
        proxy(LocalTurnGateway.class),
        proxy(LocalTurnWorker.Journal.class),
        () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
        proxy(ScheduledExecutorService.class),
        Runnable::run);
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type) {
    return (T)
        Proxy.newProxyInstance(
            type.getClassLoader(), new Class<?>[] {type}, (p, method, args) -> null);
  }

  @Test
  void nativeToolTailSelectsAssistantRegardlessOfToolRendererKey() {
    Entry assistant = assistant(UUID.randomUUID(), "native final answer", true);
    UUID assistantId = assistant.id();
    for (String rendererKey : List.of("native", "native-v2-card", "plain")) {
      List<Entry> turn = List.of(assistant, tool(UUID.randomUUID(), assistantId, rendererKey));
      assertEquals(assistantId, driver.finalAnswerEntry(TurnEndOutcome.COMPLETED, false, turn));
    }
  }

  @Test
  void toolOnlyFailedOrContinuingStepsProduceNoFinalAnswer() {
    UUID assistantId = UUID.randomUUID();
    List<Entry> withTail =
        List.of(
            assistant(assistantId, "answer", true), tool(UUID.randomUUID(), assistantId, "native"));
    assertNull(driver.finalAnswerEntry(TurnEndOutcome.FAILED, false, withTail));
    assertNull(driver.finalAnswerEntry(TurnEndOutcome.COMPLETED, true, withTail));

    UUID onlyCallsId = UUID.randomUUID();
    List<Entry> toolOutputOnly =
        List.of(assistant(onlyCallsId, null, true), tool(UUID.randomUUID(), onlyCallsId, "native"));
    assertNull(driver.finalAnswerEntry(TurnEndOutcome.COMPLETED, false, toolOutputOnly));
    assertNull(
        driver.finalAnswerEntry(
            TurnEndOutcome.COMPLETED,
            false,
            List.of(tool(UUID.randomUUID(), onlyCallsId, "native"))));
  }

  private static Entry assistant(UUID id, String text, boolean withCall) {
    List<AgentMessageContent> contents = new ArrayList<>();
    if (withCall) {
      contents.add(new ToolCallMessageContent("call-1", "native_exec", "native", "{}"));
    }
    if (text != null) {
      contents.add(new TextMessageContent(text));
    }
    return new Entry(
        id,
        SESSION,
        UUID.randomUUID(),
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, contents),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 1L)),
            null),
        Instant.EPOCH);
  }

  private static Entry tool(UUID id, UUID assistantId, String rendererKey) {
    return new Entry(
        id,
        SESSION,
        assistantId,
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-1",
                        "native_exec",
                        rendererKey,
                        List.of(new TextMessageContent("tool output")),
                        false,
                        "{}"))),
            null,
            new ToolResultMetadata(
                UUID.randomUUID(), assistantId, 0, ToolResultStatus.SUCCEEDED, null, null)),
        Instant.EPOCH);
  }
}
