package fun.fengwk.kkstudio.harness.spi.driver;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 最终回答只由 TURN_END 结局、续作义务及 Driver 声明的尾部关系决定，与工具 rendererKey 无关。 */
class FinalAnswerEntryTest {

  private static final Long SESSION_ID = id(1);
  private static final Long PARENT_ID = id(2);
  private static final Instant NOW = Instant.parse("2026-10-26T00:00:00Z");

  @Test
  void completedAssistantTailFreezesFinalAnswer() {
    Entry assistant = assistant(id(3), "final answer");

    assertEquals(
        assistant.id(),
        FinalAnswerEntry.resolve(TurnEndOutcome.COMPLETED, false, List.of(assistant)));
  }

  @Test
  void failedOrContinuingTurnFreezesNoFinalAnswer() {
    List<Entry> assistant = List.of(assistant(id(3), "final answer"));

    assertNull(FinalAnswerEntry.resolve(TurnEndOutcome.FAILED, false, assistant));
    assertNull(FinalAnswerEntry.resolve(TurnEndOutcome.COMPLETED, true, assistant));
    assertNull(FinalAnswerEntry.resolveWithToolTail(TurnEndOutcome.FAILED, false, assistant));
    assertNull(FinalAnswerEntry.resolveWithToolTail(TurnEndOutcome.COMPLETED, true, assistant));
  }

  @Test
  void nonAssistantTailOrMissingPrecedingEntryFreezesNoFinalAnswer() {
    Entry user = user(id(3));

    assertNull(FinalAnswerEntry.resolve(TurnEndOutcome.COMPLETED, false, List.of(user)));
    assertNull(FinalAnswerEntry.resolve(TurnEndOutcome.COMPLETED, false, List.of()));
    assertNull(
        FinalAnswerEntry.resolve(
            TurnEndOutcome.COMPLETED, false, List.of(assistant(id(4), "ok"), user)));
  }

  @Test
  void toolTailRuleSelectsAssistantIndependentOfToolRendererKey() {
    Entry assistant = assistant(id(3), "answer before native tail", "call-1");
    Long assistantId = assistant.id();

    for (String rendererKey : List.of("native", "custom-native-card", "tool")) {
      List<Entry> turn = List.of(assistant, toolResult(id(4), assistantId, 0, rendererKey));

      assertEquals(
          assistantId, FinalAnswerEntry.resolveWithToolTail(TurnEndOutcome.COMPLETED, false, turn));
      assertNull(
          FinalAnswerEntry.resolve(TurnEndOutcome.COMPLETED, false, turn),
          "default rule does not silently skip trailing tool messages");
    }
  }

  @Test
  void toolTailRuleRejectsToolOnlyOrForeignTailOrNonAssistantAnswer() {
    Entry assistant = assistant(id(3), "answer", "call-1");
    Long assistantId = assistant.id();
    List<Entry> goodTail = List.of(assistant, toolResult(id(4), assistantId, 0, "native"));

    // 仅有工具输出（无 ASSISTANT）不产生回答。
    assertNull(
        FinalAnswerEntry.resolveWithToolTail(
            TurnEndOutcome.COMPLETED, false, List.of(toolResult(id(4), assistantId, 0, "native"))));
    // 助手只有工具调用而没有回答文本，工具输出不能被包装成虚假回答。
    Entry toolCallsOnly = assistantWithOnlyToolCalls(id(5), "call-1");
    assertNull(
        FinalAnswerEntry.resolveWithToolTail(
            TurnEndOutcome.COMPLETED,
            false,
            List.of(toolCallsOnly, toolResult(id(6), toolCallsOnly.id(), 0, "native"))));
    // 工具尾部属于其它助手或夹有非工具条目时不借用更早助手。
    assertNull(
        FinalAnswerEntry.resolveWithToolTail(
            TurnEndOutcome.COMPLETED,
            false,
            List.of(assistant, toolResult(id(7), id(99), 0, "native"))));
    assertNull(
        FinalAnswerEntry.resolveWithToolTail(
            TurnEndOutcome.COMPLETED, false, append(goodTail, user(id(8)))));
  }

  private static List<Entry> append(List<Entry> base, Entry extra) {
    List<Entry> result = new ArrayList<>(base);
    result.add(extra);
    return result;
  }

  private static Entry assistant(Long entryId, String text, String... callIds) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (String callId : callIds) {
      contents.add(new ToolCallMessageContent(callId, "native_tool", "view-a", "{}"));
    }
    contents.add(new TextMessageContent(text));
    return new Entry(
        entryId,
        SESSION_ID,
        PARENT_ID,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, contents),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(10L, 2L, 0L, 0L, Map.of(), 0L, 12L)),
            null),
        NOW);
  }

  private static Entry assistantWithOnlyToolCalls(Long entryId, String callId) {
    return new Entry(
        entryId,
        SESSION_ID,
        PARENT_ID,
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(new ToolCallMessageContent(callId, "native_tool", "view-a", "{}"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(10L, 2L, 0L, 0L, Map.of(), 0L, 12L)),
            null),
        NOW);
  }

  private static Entry toolResult(
      Long entryId, Long assistantEntryId, int callIndex, String rendererKey) {
    return new Entry(
        entryId,
        SESSION_ID,
        assistantEntryId,
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-" + (callIndex + 1),
                        "native_tool",
                        rendererKey,
                        List.of(new TextMessageContent("tool output")),
                        false,
                        "{}"))),
            null,
            new ToolResultMetadata(
                id(entryId.hashCode() & 0xffffL),
                assistantEntryId,
                callIndex,
                ToolResultStatus.SUCCEEDED,
                null,
                null)),
        NOW);
  }

  private static Entry user(Long entryId) {
    return new Entry(
        entryId,
        SESSION_ID,
        PARENT_ID,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("question"))),
            null,
            null),
        NOW);
  }

  private static Long id(long value) {
    return TestIds.id(value);
  }
}
