package fun.fengwk.kkstudio.harness.runtime.history;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPathTestMetrics;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 当前状态只保留分类锚点：控制 Entry、open/closed Turn、settings 与精确计数各自独立。 */
class EntryCurrentStateTest {

  private static final UUID SESSION = id(1L);
  private static final UUID OWNER = id(9L);
  private static final Instant BASE = Instant.parse("2026-10-31T00:00:00Z");

  @Test
  void trailingControlEntriesDoNotHideClosedTurnOrAppliedSettings() {
    // 意图：尾部 Notification/Settings 不改变已关闭回合，settings 取最近 SETTINGS。
    Entry root = root(settings("root"));
    Entry start = turn(id(2L), root.id(), TurnStartReason.INPUT, settings("turn"));
    Entry user = message(id(3L), start.id(), AgentMessageRole.USER, false);
    Entry end = turnEnd(id(4L), user.id(), start.id());
    Entry settings = settings(id(5L), end.id(), settings("applied"));
    Entry notice = notification(id(6L), settings.id());

    EntryCurrentState state =
        EntryCurrentState.from(new EntryPath(List.of(root, start, user, end, settings, notice)));

    assertEquals(notice, state.head());
    assertEquals(end, state.headIgnoringTrailingControlEntries());
    assertTrue(state.openTurnStart().isEmpty());
    assertEquals(start, state.referencedTurnStartEntry());
    assertEquals(settings("applied"), state.baseSettings());
  }

  @Test
  void openTurnExposesItsStartUntilTurnEnd() {
    // 意图：未关闭回合暴露 TURN_START，且没有 referenced start。
    Entry root = root(settings("root"));
    Entry start = turn(id(2L), root.id(), TurnStartReason.INPUT, settings("turn"));
    Entry user = message(id(3L), start.id(), AgentMessageRole.USER, false);

    EntryCurrentState state = EntryCurrentState.from(new EntryPath(List.of(root, start, user)));

    assertEquals(user, state.head());
    assertEquals(start, state.openTurnStart().orElseThrow());
    assertNull(state.referencedTurnStartEntry());
    assertEquals(settings("turn"), state.baseSettings());
  }

  @Test
  void closedTurnReferencesItsOwnStartAndSkipsCompactionSettings() {
    // 意图：TURN_END 暴露被引用且在祖先链上的 TURN_START；COMPACTION settings 不覆盖分支模型。
    Entry root = root(settings("root"));
    Entry start = turn(id(2L), root.id(), TurnStartReason.INPUT, settings("live"));
    Entry user = message(id(3L), start.id(), AgentMessageRole.USER, false);
    Entry assistant = message(id(4L), user.id(), AgentMessageRole.ASSISTANT, true);
    Entry end = turnEnd(id(5L), assistant.id(), start.id());
    Entry compaction =
        compaction(
            id(6L),
            end.id(),
            new BranchSettings(settings("poison").agentId(), new ExecutionSelection("s", "{}")));
    Entry summary = compactionResult(id(7L), compaction.id());
    Entry compactionEnd =
        new Entry(
            id(8L),
            compaction.sessionId(),
            summary.id(),
            new CompactionEndPayload(compaction.id(), TurnEndOutcome.COMPLETED, true, null),
            compaction.createdAt());
    Entry control = notification(id(9L), compactionEnd.id());

    EntryCurrentState openCompaction =
        EntryCurrentState.from(
            new EntryPath(List.of(root, start, user, assistant, end, compaction)));
    assertEquals(compaction, openCompaction.headIgnoringTrailingControlEntries());
    assertTrue(openCompaction.openTurnStart().isEmpty());
    assertEquals(compaction, openCompaction.openCompactionStart().orElseThrow());
    assertNull(openCompaction.referencedTurnStartEntry());
    assertEquals(settings("live"), openCompaction.baseSettings());

    EntryCurrentState state =
        EntryCurrentState.from(
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistant,
                    end,
                    compaction,
                    summary,
                    compactionEnd,
                    control)));

    assertEquals(compactionEnd, state.headIgnoringTrailingControlEntries());
    assertTrue(state.openTurnStart().isEmpty());
    assertTrue(state.openCompactionStart().isEmpty());
    assertNull(state.referencedTurnStartEntry());
    assertEquals(settings("live"), state.baseSettings());
  }

  @Test
  void rootOnlyHasNoOpenOrReferencedTurn() {
    Entry root = root(settings("root"));

    EntryCurrentState state = EntryCurrentState.from(new EntryPath(List.of(root)));

    assertEquals(root, state.head());
    assertEquals(root, state.headIgnoringTrailingControlEntries());
    assertFalse(state.openTurnStart().isPresent());
    assertNull(state.referencedTurnStartEntry());
    assertEquals(settings("root"), state.baseSettings());
  }

  @Test
  void metricsCountInputAndContinuationButOnlyAssistantToolCalls() {
    // 意图：COMPACTION 与 STOP 控制边界不计轮次；USER/TOOL 消息里的 ToolCall 内容不计工具调用。
    Entry root = root(settings("root"));
    Entry input = turn(id(2L), root.id(), TurnStartReason.INPUT, settings("live"));
    Entry user = message(id(3L), input.id(), AgentMessageRole.USER, false);
    Entry assistant = message(id(4L), user.id(), AgentMessageRole.ASSISTANT, true);
    Entry end = turnEnd(id(5L), assistant.id(), input.id());
    Entry continuation = turn(id(6L), end.id(), TurnStartReason.CONTINUATION, settings("live"));
    Entry continuationEnd = turnEnd(id(7L), continuation.id(), continuation.id());
    Entry compaction = compaction(id(8L), continuationEnd.id(), settings("poison"));
    Entry summary = compactionResult(id(9L), compaction.id());
    Entry compactionEnd = turnEnd(id(10L), summary.id(), compaction.id());
    Entry stop =
        new Entry(
            id(11L),
            SESSION,
            compactionEnd.id(),
            new StopPayload(TurnEndReason.USER_STOP, OWNER),
            BASE.plusSeconds(11));

    EntryPathMetrics metrics =
        EntryPathTestMetrics.from(
            List.of(
                root,
                input,
                user,
                assistant,
                end,
                continuation,
                continuationEnd,
                compaction,
                summary,
                compactionEnd,
                stop));

    assertEquals(2, metrics.turnCount());
    assertEquals(1, metrics.toolCallCount());
    assertEquals(
        new EntryPathMetrics(0, 0),
        EntryPathTestMetrics.from(new EntryPath(List.of(root)).entries()));
    assertThrows(IllegalArgumentException.class, () -> new EntryPathMetrics(-1, 0));
  }

  private static Entry root(BranchSettings settings) {
    return new Entry(id(1L), SESSION, null, new RootPayload(settings), BASE);
  }

  private static Entry turn(
      UUID entryId, UUID parentId, TurnStartReason reason, BranchSettings settings) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new TurnStartPayload(reason, settings, OWNER),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static Entry compactionResult(UUID entryId, UUID parentId) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new CompactionPayload("summary", null),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static Entry compaction(UUID entryId, UUID parentId, BranchSettings settings) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new CompactionStartPayload(
            CompactionStart.pending(CompactionTrigger.THRESHOLD, id(1L)), settings, OWNER, null),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static Entry turnEnd(UUID entryId, UUID parentId, UUID turnStartId) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new TurnEndPayload(turnStartId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static Entry message(
      UUID entryId, UUID parentId, AgentMessageRole role, boolean toolCall) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new MessagePayload(
            new AgentMessage(
                role,
                List.of(
                    toolCall
                        ? new ToolCallMessageContent("call", "bash", "bash", "{}")
                        : new TextMessageContent("text"))),
            role == AgentMessageRole.ASSISTANT
                ? new AssistantMessageMetadata(GenerationStopReason.COMPLETE, usage())
                : null,
            null),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static Entry settings(UUID entryId, UUID parentId, BranchSettings settings) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new SettingsPayload(settings, OWNER),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static Entry notification(UUID entryId, UUID parentId) {
    return new Entry(
        entryId,
        SESSION,
        parentId,
        new NotificationPayload(
            id(80L),
            NotificationKind.JOB_RESULT,
            OWNER,
            new JobReceipt(
                "job",
                JobKind.SUBAGENT,
                JobStatus.COMPLETED,
                "agent",
                null,
                null,
                null,
                null,
                null),
            null),
        BASE.plusSeconds(entryId.getLeastSignificantBits()));
  }

  private static ModelUsage usage() {
    return new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L);
  }

  private static BranchSettings settings(String agent) {
    return new BranchSettings(
        UUID.nameUUIDFromBytes(agent.getBytes(StandardCharsets.UTF_8)),
        new ExecutionSelection("fake", "{}"));
  }
}
