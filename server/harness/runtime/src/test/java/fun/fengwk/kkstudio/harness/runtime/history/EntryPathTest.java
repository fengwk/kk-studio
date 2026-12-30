package fun.fengwk.kkstudio.harness.runtime.history;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionBranchContract;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.history.SystemHostedTool;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionBranchPrompts;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** EntryPath 链的不变量：同一 head 的 settings、turn 顺序、tool 前缀与结局。 */
class EntryPathTest {
  private static final Long OWNER_THREAD_ID = TestIds.id(1L);

  private static final Instant BASE = Instant.ofEpochSecond(1000L);

  @ParameterizedTest
  @CsvSource({"local,builtin", "builtin,local"})
  void systemBaselineBelongsToTheFollowingTurnDriver(String owner, String other) {
    var settings = new BranchSettings(TestIds.id(900L), new ExecutionSelection(owner, "{}"));
    Entry root = root(settings);
    Entry baseline =
        new Entry(
            id(900L),
            SESSION_ID,
            root.id(),
            new SystemPayload(
                Map.of("platform", "private local context"), List.of(), List.of(), true),
            time(id(900L)));
    Entry start =
        new Entry(
            id(901L),
            SESSION_ID,
            baseline.id(),
            new TurnStartPayload(
                TurnStartReason.INPUT,
                settings,
                id(100L),
                new TurnIdentity(
                    id(902L),
                    id(903L),
                    TestIds.id(999L),
                    new TurnIdentity.AgentRef(settings.agentId(), id(904L), owner),
                    null,
                    List.of(),
                    0)),
            time(id(901L)));
    var path = new EntryPath(List.of(root, baseline, start));
    assertTrue(path.systemContext(owner).isPresent());
    assertTrue(path.systemContext(other).isEmpty());
  }

  @Test
  void validPathWithOpenTurnDerivesHeadSettingsAndOpenTurnStart() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));

    EntryPath path = new EntryPath(List.of(root, start, user));

    assertEquals(root, path.root());
    assertEquals(user, path.head());
    assertEquals(settings(905L), path.baseSettings());
    assertEquals(start, path.openTurnStart().orElseThrow());
    assertEquals(List.of(root, start, user), path.entries());
  }

  @Test
  void compactionBranchAllowsItsInstructionAndOnlyFixedFailedToolResults() {
    Entry root = root(settings(904L));
    Entry instructionStart =
        turnStart(id(2L), id(1L), TurnStartReason.COMPACTION_BRANCH_INPUT, settings(906L));
    Entry instruction = compactionInstruction(id(3L), id(2L));
    Entry toolAssistant = assistantMessage(id(4L), id(3L), "call-1:bash");
    Entry toolError = compactionToolError(id(5L), id(4L), id(4L), "call-1", "bash", 0);
    Entry toolTurnEnd = turnEnd(id(6L), id(5L), id(2L), TurnEndOutcome.COMPLETED, true, null);
    Entry continuationStart =
        turnStart(id(7L), id(6L), TurnStartReason.COMPACTION_BRANCH_CONTINUATION, settings(906L));
    Entry finalAnswer = assistantMessage(id(8L), id(7L));
    Entry continuationEnd = turnEnd(id(9L), id(8L), id(7L), TurnEndOutcome.COMPLETED, false, null);

    EntryPath path =
        new EntryPath(
            List.of(
                root,
                instructionStart,
                instruction,
                toolAssistant,
                toolError,
                toolTurnEnd,
                continuationStart,
                finalAnswer,
                continuationEnd));

    assertEquals(continuationEnd, path.head());
  }

  @Test
  void compactionBranchRejectsExternalUserInputAndExecutedToolResults() {
    Entry root = root(settings(904L));
    Entry branchStart =
        turnStart(id(2L), id(1L), TurnStartReason.COMPACTION_BRANCH_INPUT, settings(906L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, branchStart, userMessage(id(3L), id(2L)))));

    Entry instruction = compactionInstruction(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L), "call-1:bash");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    branchStart,
                    instruction,
                    assistant,
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "bash"))));
  }

  @Test
  void compactionBranchContinuationRequiresTheInstructionFirst() {
    Entry root = root(settings(904L));
    Entry continuation =
        turnStart(id(2L), id(1L), TurnStartReason.COMPACTION_BRANCH_CONTINUATION, settings(906L));

    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, continuation)));
  }

  @Test
  void systemEntriesAreAllowedOnlyBetweenTurns() {
    Entry root = root(settings(904L));
    Entry baseline =
        new Entry(
            id(2L),
            SESSION_ID,
            id(1L),
            new SystemPayload(Map.of("agent", "<agent>x</agent>"), List.of(), List.of(), true),
            time(id(2L)));
    Entry start = turnStart(id(3L), id(2L), TurnStartReason.INPUT, settings(905L));

    assertEquals(baseline, new EntryPath(List.of(root, baseline)).head());
    Entry change =
        new Entry(
            id(4L),
            SESSION_ID,
            id(3L),
            new SystemPayload(Map.of("agent", "<agent>y</agent>"), List.of(), List.of(), false),
            time(id(4L)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, baseline, start, change)));
  }

  @Test
  void reducesSystemBaselineAndOnlyChangedSections() {
    Entry root = root(settings(904L));
    Entry baseline =
        new Entry(
            id(2L),
            SESSION_ID,
            id(1L),
            new SystemPayload(
                Map.of("agent", "<agent>old</agent>", "harness", "<harness>stable</harness>"),
                List.of(),
                List.of(),
                true),
            time(id(2L)));
    SystemContext current = SystemContext.reduce(List.of(root, baseline));
    SystemContext next =
        new SystemContext(Map.of("agent", "<agent>new</agent>"), List.of(), List.of());
    SystemPayload change = current.changesTo(next).orElseThrow();
    assertTrue(current.changesTo(current).isEmpty());
    Entry delta = new Entry(id(3L), SESSION_ID, id(2L), change, time(id(3L)));

    SystemContext effective =
        new EntryPath(List.of(root, baseline, delta)).systemContext().orElseThrow();

    assertEquals(Map.of("agent", "<agent>new</agent>"), effective.sections());
    assertEquals("<agent>new</agent>", effective.systemInstruction());
    assertEquals(List.of("harness"), change.removedSections());
  }

  @Test
  void hostedToolDefinitionReplacementIsAnAppendOnlyRemoveThenAddDelta() {
    SystemHostedTool oldTool =
        new SystemHostedTool(
            "web_search", "{\"type\":\"web_search_20250305\",\"name\":\"web_search\"}");
    SystemHostedTool replacement =
        new SystemHostedTool(
            "web_search", "{\"type\":\"web_search_202510\",\"name\":\"web_search\"}");
    SystemContext current =
        new SystemContext(Map.of("agent", "[agent]"), List.of(), List.of(oldTool));

    SystemPayload change =
        current
            .changesTo(
                new SystemContext(Map.of("agent", "[agent]"), List.of(), List.of(replacement)))
            .orElseThrow();

    assertEquals(List.of("web_search"), change.removedHostedTools());
    assertEquals(List.of(replacement), change.addedHostedTools());
    Entry baseline =
        new Entry(
            id(2L),
            SESSION_ID,
            id(1L),
            new SystemPayload(
                Map.of("agent", "[agent]"),
                List.of(),
                List.of(),
                List.of(),
                List.of(oldTool),
                List.of(),
                true),
            time(id(2L)));
    Entry delta = new Entry(id(3L), SESSION_ID, baseline.id(), change, time(id(3L)));

    assertEquals(
        List.of(replacement),
        SystemContext.reduce(List.of(root(settings(904L)), baseline, delta)).hostedTools());
  }

  @Test
  void acceptsMediaResourceUserMessageInInputTurn() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry videoUser =
        new Entry(
            id(3L),
            SESSION_ID,
            id(2L),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        new TextMessageContent("animate this"),
                        ResourceMessageContent.media(TestIds.key(9L), "reference.mp4"))),
                null,
                null),
            time(id(3L)));

    EntryPath path = new EntryPath(List.of(root, start, videoUser));

    assertEquals(videoUser, path.head());
    assertEquals(start, path.openTurnStart().orElseThrow());
  }

  @Test
  void closedTurnThenSecondOpenTurnDerivesLatestSnapshot() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(907L));
    Entry user = userMessage(id(3L), id(2L));
    Entry end =
        turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT);
    Entry secondStart = turnStart(id(5L), id(4L), TurnStartReason.INPUT, settings(908L));
    Entry secondUser = userMessage(id(6L), id(5L));

    EntryPath path = new EntryPath(List.of(root, start, user, end, secondStart, secondUser));

    assertEquals(settings(908L), path.baseSettings());
    assertEquals(secondStart, path.openTurnStart().orElseThrow());
  }

  @Test
  void baseSettingsReturnsExactLatestSnapshotWhenEnvironmentAndAgentChanged() {
    // 多个关闭 Turn 之间 environment/agent 都变化过，最新快照的 environment 为 null：
    // baseSettings() 必须返回最新 ROOT/TURN_START 的完整快照，不回看更早的非 null environment/agent。
    BranchSettings rootSettings = settings(909L);
    BranchSettings firstTurn =
        new BranchSettings(
            settings(910L).agentId(), new ExecutionSelection("fake", "{\"model\":\"custom\"}"));
    BranchSettings latestTurn = settings(911L);
    Entry root = root(rootSettings);
    Entry start1 = turnStart(id(2L), id(1L), TurnStartReason.INPUT, firstTurn);
    Entry user1 = userMessage(id(3L), id(2L));
    Entry end1 =
        turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT);
    Entry start2 = turnStart(id(5L), id(4L), TurnStartReason.INPUT, latestTurn);
    Entry user2 = userMessage(id(6L), id(5L));
    Entry end2 =
        turnEnd(id(7L), id(6L), id(5L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT);

    EntryPath path = new EntryPath(List.of(root, start1, user1, end1, start2, user2, end2));

    BranchSettings base = path.baseSettings();
    assertEquals(latestTurn, base);
    assertEquals(settings(911L).agentId(), base.agentId());
    assertEquals(new ExecutionSelection("fake", "{}"), base.execution());
    assertNotEquals(firstTurn, base);
    assertNotEquals(rootSettings, base);
  }

  @Test
  void compactionTurnSettingsNeverChangeBranchProjection() {
    BranchSettings live = settings(912L);
    BranchSettings compactionOnly =
        new BranchSettings(settings(913L).agentId(), new ExecutionSelection("summary", "{}"));
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, live);
    Entry user = userMessage(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L));
    Entry end = turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null);
    Entry compaction = compactionStart(id(6L), id(5L), compactionOnly);

    EntryPath path = new EntryPath(List.of(root, start, user, assistant, end, compaction));

    assertEquals(live, path.baseSettings());
    assertNotEquals(compactionOnly, path.baseSettings());
  }

  @Test
  void baseSettingsFallsBackToRootAndRelocationHead() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));

    EntryPath relocationPath = new EntryPath(List.of(root, start, user));
    EntryPath rootOnlyPath = new EntryPath(List.of(root));

    assertEquals(settings(905L), relocationPath.baseSettings());
    assertEquals(settings(904L), rootOnlyPath.baseSettings());
    assertEquals(user, relocationPath.head());
    assertFalse(relocationPath.openTurnStart().isEmpty());
    assertTrue(rootOnlyPath.openTurnStart().isEmpty());
    assertEquals(root, rootOnlyPath.head());
  }

  @Test
  void relocationPathMayEndAtAnyHistoryHead() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry end =
        turnEnd(id(3L), id(2L), id(2L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT);

    assertEquals(start, new EntryPath(List.of(root, start)).head());
    assertEquals(end, new EntryPath(List.of(root, start, end)).head());
    assertTrue(new EntryPath(List.of(root, start, end)).openTurnStart().isEmpty());
    assertEquals(settings(905L), new EntryPath(List.of(root, start, end)).baseSettings());
  }

  @Test
  void sameHeadPathsDeriveIdenticalSettings() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));
    List<Entry> entries = List.of(root, start, user);

    EntryPath first = new EntryPath(entries);
    EntryPath second = new EntryPath(new ArrayList<>(entries));

    assertEquals(first.baseSettings(), second.baseSettings());
    assertEquals(first.head(), second.head());
  }

  @Test
  void entriesAreDefensivelyCopiedAndUnmodifiable() {
    Entry root = root(settings(904L));
    ArrayList<Entry> source = new ArrayList<>(List.of(root));
    EntryPath path = new EntryPath(source);
    source.clear();

    assertEquals(root, path.head());
    assertThrows(UnsupportedOperationException.class, () -> path.entries().add(root));
  }

  @Test
  void acceptsCompleteInputTurnWithOrderedToolLoop() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L), "call-1:read", "call-2:grep");
    Entry tool0 = toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read");
    Entry tool1 = toolResult(id(6L), id(5L), 1, id(4L), "call-2", "grep");
    Entry end = turnEnd(id(7L), id(6L), id(2L), TurnEndOutcome.COMPLETED, null);

    EntryPath path = new EntryPath(List.of(root, start, user, assistant, tool0, tool1, end));

    assertEquals(end, path.head());
    assertTrue(path.openTurnStart().isEmpty());
  }

  @Test
  void acceptsCustomInputAndCompletedTurnWithoutToolCalls() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry custom = customMessage(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L));
    Entry end = turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null);

    new EntryPath(List.of(root, start, custom, assistant, end));
  }

  @Test
  void acceptsContinuationTurnWithoutInput() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.CONTINUATION, settings(905L));
    Entry assistant = assistantMessage(id(3L), id(2L));
    Entry end = turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.COMPLETED, null);

    new EntryPath(List.of(root, start, assistant, end));
  }

  // 只有用户发起的摘要维护不会续跑；自动压缩仍必须续跑。
  @ParameterizedTest
  @CsvSource({"THRESHOLD, true", "OVERFLOW, true", "USER_REQUEST, false"})
  void completedCompactionMustMatchTriggerContinuation(
      CompactionTrigger trigger, boolean continueModel) {
    Entry root = root(settings(904L));
    Entry start = compactionStart(id(2L), id(1L), settings(905L), trigger);
    Entry result = compactionResult(id(3L), id(2L));
    Entry end =
        new Entry(
            id(4L),
            SESSION_ID,
            id(3L),
            new CompactionEndPayload(id(2L), TurnEndOutcome.COMPLETED, continueModel, null),
            time(id(4L)));
    Entry invalidEnd =
        new Entry(
            id(4L),
            SESSION_ID,
            id(3L),
            new CompactionEndPayload(id(2L), TurnEndOutcome.COMPLETED, !continueModel, null),
            time(id(4L)));

    EntryPath path = new EntryPath(List.of(root, start, result, end));
    assertEquals(end, path.head());
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, result, invalidEnd)));
  }

  @Test
  void rejectsCompactionPayloadInNormalTurnsAndNormalResultsInCompactionTurns() {
    Entry root = root(settings(904L));
    // 普通 turn 绝不包含 COMPACTION payload。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L)),
                    userMessage(id(3L), id(2L)),
                    compactionResult(id(4L), id(3L)),
                    turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null))));
    // COMPACTION turn 绝不消费 USER / CUSTOM / 普通 ASSISTANT 结果。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    compactionStart(id(2L), id(1L), settings(905L)),
                    userMessage(id(3L), id(2L)),
                    compactionResult(id(4L), id(3L)),
                    turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    compactionStart(id(2L), id(1L), settings(905L)),
                    customMessage(id(3L), id(2L)),
                    compactionResult(id(4L), id(3L)),
                    turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    compactionStart(id(2L), id(1L), settings(905L)),
                    assistantMessage(id(3L), id(2L)),
                    turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.COMPLETED, null))));
  }

  @Test
  void rejectsASecondCompactionResultAfterAnError() {
    Entry root = root(settings(904L));
    Entry start = compactionStart(id(2L), id(1L), settings(905L));
    Entry error = assistantError(id(3L), id(2L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, error, assistantError(id(4L), id(3L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, error, compactionResult(id(4L), id(3L)))));
  }

  @Test
  void acceptsFailedAndStoppedCompactionBarriers() {
    Entry root = root(settings(904L));
    // 失败压缩协调：ASSISTANT_ERROR + FAILED COMPACTION_END（非 Turn）。
    new EntryPath(
        List.of(
            root,
            compactionStart(id(2L), id(1L), settings(905L)),
            assistantError(id(3L), id(2L)),
            new Entry(
                id(4L),
                SESSION_ID,
                id(3L),
                new CompactionEndPayload(
                    id(2L), TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED),
                time(id(4L)))));
    // 停止压缩协调：无结果 + STOPPED COMPACTION_END（非 Turn）。
    new EntryPath(
        List.of(
            root,
            compactionStart(id(2L), id(1L), settings(905L)),
            new Entry(
                id(4L),
                SESSION_ID,
                id(2L),
                new CompactionEndPayload(
                    id(2L), TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP),
                time(id(4L)))));
  }

  @Test
  void acceptsFailedStoppedAndCancelledOutcomes() {
    Entry root = root(settings(904L));

    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L)),
            userMessage(id(3L), id(2L)),
            assistantError(id(4L), id(3L)),
            turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.FAILED, TurnEndReason.TURN_FAILED)));

    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L)),
            userMessage(id(3L), id(2L)),
            assistantAborted(id(4L), id(3L)),
            turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.STOPPED, TurnEndReason.USER_STOP)));

    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L)),
            turnEnd(id(3L), id(2L), id(2L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT)));

    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L)),
            userMessage(id(3L), id(2L)),
            turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT)));

    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L)),
            userMessage(id(3L), id(2L)),
            assistantMessage(id(4L), id(3L), "call-1:read"),
            toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"),
            turnEnd(id(6L), id(5L), id(2L), TurnEndOutcome.STOPPED, TurnEndReason.USER_STOP)));
  }

  @Test
  void nativeLaunchAndTerminalFactsOnlyAppearBetweenModelTurns() {
    Entry root = root(settings(904L));
    var launchSettings = settings(53L);
    var identity =
        new TurnIdentity(
            id(50L),
            id(51L),
            id(52L),
            new TurnIdentity.AgentRef(launchSettings.agentId(), id(51L), "local"),
            null,
            List.of(),
            1L);
    var launch =
        new NativeLaunchPayload(
            identity, launchSettings, OWNER_THREAD_ID, List.of(AgentMessage.user("input")));
    Entry launchEntry = new Entry(id(2L), SESSION_ID, root.id(), launch, time(id(2L)));
    var terminal =
        new NativeTerminalPayload(
            identity,
            OWNER_THREAD_ID,
            NativeTerminalStatus.FAILED,
            new AssistantError("LOCAL_EXECUTION_FAILED", "failed"));
    Entry terminalEntry = new Entry(id(3L), SESSION_ID, id(2L), terminal, time(id(3L)));

    EntryPath path = new EntryPath(List.of(root, launchEntry, terminalEntry));
    assertTrue(path.openTurnStart().isEmpty());
    assertEquals(terminalEntry, path.headIgnoringTrailingControlEntries());
    assertEquals(launchSettings, path.baseSettings());
    assertEquals(0, EntryPathMetrics.increment(launchEntry).turnCount());
    assertEquals(0, EntryPathMetrics.increment(terminalEntry).turnCount());

    // 启动失败后换 Agent：平台基线属于那次原生启动，不得算到下一个 Agent 名下。
    var owner = identity.agent().driverId();
    Entry baseline =
        new Entry(
            id(7L),
            SESSION_ID,
            root.id(),
            new SystemPayload(Map.of("platform", "native"), List.of(), List.of(), true),
            time(id(7L)));
    Entry launched = new Entry(id(8L), SESSION_ID, id(7L), launch, time(id(8L)));
    Entry failed = new Entry(id(9L), SESSION_ID, id(8L), terminal, time(id(9L)));
    Entry switched = turnStart(id(10L), id(9L), TurnStartReason.INPUT, settings(914L));
    EntryPath switchedPath = new EntryPath(List.of(root, baseline, launched, failed, switched));
    assertTrue(switchedPath.systemContext(owner).isPresent());
    assertTrue(switchedPath.systemContext(owner + "-other").isEmpty());

    Entry nextStart = turnStart(id(4L), id(3L), TurnStartReason.INPUT, settings(914L));
    assertEquals(
        nextStart,
        new EntryPath(List.of(root, launchEntry, terminalEntry, nextStart))
            .openTurnStart()
            .orElseThrow());

    Entry userInLaunch =
        new Entry(
            id(5L),
            SESSION_ID,
            id(2L),
            new MessagePayload(AgentMessage.user("x"), null, null),
            time(id(5L)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, launchEntry, userInLaunch)));
    Entry userBeforeTerminal =
        new Entry(
            id(6L),
            SESSION_ID,
            id(2L),
            new TurnStartPayload(TurnStartReason.INPUT, settings(914L), OWNER_THREAD_ID),
            time(id(6L)));
    Entry terminalInTurn = new Entry(id(7L), SESSION_ID, id(6L), terminal, time(id(7L)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, launchEntry, userBeforeTerminal, terminalInTurn)));
  }

  /** STOP 是纯控制停止边界：只允许位于回合之间，不开启/关闭 Turn、不携带取消屏障 TURN，也不改变 settings 与后续 INPUT 约束。 */
  @Test
  void acceptsStopControlBoundaryBetweenTurnsAndKeepsNextTurnRules() {
    Entry root = root(settings(904L));
    Entry inputStart = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(914L));
    Entry user = userMessage(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L));
    Entry completed = turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null);
    Entry stop =
        new Entry(
            id(6L),
            SESSION_ID,
            id(5L),
            new StopPayload(TurnEndReason.USER_STOP, id(9L)),
            time(id(6L)));

    EntryPath stoppedPath =
        new EntryPath(List.of(root, inputStart, user, assistant, completed, stop));
    assertEquals(stop, stoppedPath.head());
    assertEquals(stop, stoppedPath.headIgnoringTrailingControlEntries());
    assertTrue(stoppedPath.openTurn().isEmpty());
    assertEquals(settings(914L), stoppedPath.baseSettings());
    assertEquals(0, EntryPathMetrics.increment(stop).turnCount());

    Entry nextStart = turnStart(id(7L), stop.id(), TurnStartReason.INPUT, settings(915L));
    Entry nextUser = userMessage(id(8L), nextStart.id());
    Entry nextAssistant = assistantMessage(id(9L), nextUser.id());
    Entry nextEnd =
        turnEnd(id(10L), nextAssistant.id(), nextStart.id(), TurnEndOutcome.COMPLETED, null);
    EntryPath next =
        new EntryPath(
            List.of(
                root,
                inputStart,
                user,
                assistant,
                completed,
                stop,
                nextStart,
                nextUser,
                nextAssistant,
                nextEnd));
    assertEquals(nextEnd, next.head());
  }

  @Test
  void rejectsStopControlBoundaryInsideOpenTurnOrWithNonStopReason() {
    Entry root = root(settings(904L));
    Entry inputStart = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(914L));
    Entry user = userMessage(id(3L), id(2L));
    Entry stopInTurn =
        new Entry(
            id(4L),
            SESSION_ID,
            user.id(),
            new StopPayload(TurnEndReason.USER_STOP, id(9L)),
            time(id(4L)));
    assertRejectsEntryPath(List.of(root, inputStart, user, stopInTurn));
    assertRejectsEntryPath(List.of(root, stopInTurn));
    assertThrows(
        IllegalArgumentException.class, () -> new StopPayload(TurnEndReason.CANCELLED, id(9L)));
    assertThrows(
        IllegalArgumentException.class, () -> new StopPayload(TurnEndReason.HISTORY_CUT, id(9L)));
  }

  private static void assertRejectsEntryPath(List<Entry> entries) {
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(entries));
  }

  @Test
  void acceptsPartialToolPrefixesAtAnyHead() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L), "call-1:read", "call-2:grep");
    Entry tool0 = toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read");

    new EntryPath(List.of(root, start));
    new EntryPath(List.of(root, start, user));
    new EntryPath(List.of(root, start, user, assistant));
    new EntryPath(List.of(root, start, user, assistant, tool0));
  }

  @Test
  void rejectsEntriesOutsideOpenTurn() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry end =
        turnEnd(id(3L), id(2L), id(2L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT);

    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, userMessage(id(2L), id(1L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, customMessage(id(2L), id(1L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, end, userMessage(id(4L), id(3L)))));
  }

  @Test
  void rejectsInputPhaseViolations() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(root, start, toolResult(id(3L), id(2L), 0, id(99L), "call-1", "read"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, assistantError(id(3L), id(2L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, assistantAborted(id(3L), id(2L)))));
  }

  @Test
  void rejectsInputTurnWithoutInputBeforeAssistantResult() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));

    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, assistantMessage(id(3L), id(2L)))));
  }

  @Test
  void rejectsRepeatedOrLateAssistantResults() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));
    Entry assistant = assistantMessage(id(4L), id(3L));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(List.of(root, start, user, assistant, assistantMessage(id(5L), id(4L)))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(List.of(root, start, user, assistant, assistantAborted(id(5L), id(4L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, user, assistant, assistantError(id(5L), id(4L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, user, assistant, userMessage(id(5L), id(4L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, user, assistant, customMessage(id(5L), id(4L)))));
  }

  @Test
  void rejectsMessagesInContinuationTurns() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.CONTINUATION, settings(905L));

    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, userMessage(id(3L), id(2L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, customMessage(id(3L), id(2L)))));

    // Continuation 无需 input 即偿还上一条 TURN_END.continueModel 的义务。
    new EntryPath(
        List.of(
            root,
            start,
            assistantMessage(id(3L), id(2L)),
            turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.COMPLETED, null)));
    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.CONTINUATION, settings(905L)),
            assistantError(id(3L), id(2L)),
            turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.FAILED, TurnEndReason.TURN_FAILED)));
    new EntryPath(
        List.of(
            root,
            turnStart(id(2L), id(1L), TurnStartReason.CONTINUATION, settings(905L)),
            assistantAborted(id(3L), id(2L)),
            turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.STOPPED, TurnEndReason.USER_STOP)));
  }

  /** 测试意图：CONTINUATION 的设置仅在 TURN_START 快照中，任何 USER/CUSTOM 消息都不能搭车。 */
  @Test
  void continuationRejectsAllMessagesIncludingCoreReminders() {
    Entry root = root(settings(904L));
    Long threadId = id(9L);
    Entry start =
        new Entry(
            id(2L),
            SESSION_ID,
            id(1L),
            new TurnStartPayload(TurnStartReason.CONTINUATION, settings(905L), threadId),
            time(id(2L)));
    Entry assistant = assistantMessage(id(3L), id(2L));
    Entry end = turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.COMPLETED, null);
    EntryPath accepted = new EntryPath(List.of(root, start, assistant, end));
    assertEquals(end, accepted.head());

    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, customMessage(id(3L), id(2L)))));
    Entry coreReminder = runtimeReminder(id(3L), id(2L), "Runtime context.");
    assertThrows(
        IllegalArgumentException.class, () -> new EntryPath(List.of(root, start, coreReminder)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, userMessage(id(3L), id(2L)))));
  }

  @Test
  void rejectsToolResultsWithoutMatchingAssistantMessage() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L)),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantAborted(id(4L), id(3L)),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantError(id(4L), id(3L)),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"))));
  }

  @Test
  void rejectsNonPrefixOrMismatchedToolResults() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read"),
                    toolResult(id(5L), id(4L), 1, id(4L), "call-1", "read"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read", "call-2:grep"),
                    toolResult(id(5L), id(4L), 1, id(4L), "call-2", "grep"))));
    IllegalArgumentException mismatch =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new EntryPath(
                    List.of(
                        root,
                        start,
                        user,
                        assistantMessage(id(4L), id(3L), "call-1:read"),
                        toolResult(id(5L), id(4L), 0, id(4L), "call-9", "read"))));
    assertEquals(
        "tool result toolCallId must match the assistant tool call", mismatch.getMessage());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read"),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "grep"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read"),
                    toolResult(id(5L), id(4L), 0, id(99L), "call-1", "read"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read"),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"),
                    toolResult(id(6L), id(5L), 0, id(4L), "call-1", "read"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read"),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"),
                    toolResult(id(6L), id(5L), 1, id(4L), "call-1", "read"))));
  }

  @Test
  void rejectsTurnEndOutcomeViolations() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    turnEnd(id(4L), id(3L), id(2L), TurnEndOutcome.COMPLETED, null))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantAborted(id(4L), id(3L)),
                    turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantError(id(4L), id(3L)),
                    turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read", "call-2:grep"),
                    toolResult(id(5L), id(4L), 0, id(4L), "call-1", "read"),
                    turnEnd(id(6L), id(5L), id(2L), TurnEndOutcome.COMPLETED, null))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    turnEnd(
                        id(4L), id(3L), id(2L), TurnEndOutcome.STOPPED, TurnEndReason.USER_STOP))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L), "call-1:read"),
                    turnEnd(
                        id(5L), id(4L), id(2L), TurnEndOutcome.STOPPED, TurnEndReason.USER_STOP))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantAborted(id(4L), id(3L)),
                    turnEnd(
                        id(5L),
                        id(4L),
                        id(2L),
                        TurnEndOutcome.FAILED,
                        TurnEndReason.TURN_FAILED))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    user,
                    assistantMessage(id(4L), id(3L)),
                    turnEnd(
                        id(5L),
                        id(4L),
                        id(2L),
                        TurnEndOutcome.FAILED,
                        TurnEndReason.TURN_FAILED))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    turnStart(id(2L), id(1L), TurnStartReason.CONTINUATION, settings(905L)),
                    turnEnd(
                        id(3L),
                        id(2L),
                        id(2L),
                        TurnEndOutcome.FAILED,
                        TurnEndReason.TURN_FAILED))));
  }

  @Test
  void rejectsEmptyPath() {
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of()));
  }

  @Test
  void rejectsMixedSessions() {
    Entry root = root(settings(904L));
    Entry other =
        new Entry(
            id(2L),
            id(2L),
            id(1L),
            new TurnStartPayload(TurnStartReason.INPUT, settings(905L), OWNER_THREAD_ID),
            time(id(2L)));
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, other)));
  }

  @Test
  void rejectsRootNotFirstAndMultipleRoots() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry secondRoot =
        new Entry(id(3L), SESSION_ID, null, new RootPayload(settings(916L)), time(id(3L)));

    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(start, root)));
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, secondRoot)));
  }

  @Test
  void rejectsBrokenParentChainAndDuplicateIds() {
    Entry root = root(settings(904L));
    Entry broken =
        new Entry(
            id(3L),
            SESSION_ID,
            id(5L),
            new TurnStartPayload(TurnStartReason.INPUT, settings(917L), OWNER_THREAD_ID),
            time(id(3L)));
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, broken)));

    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry duplicate =
        new Entry(
            id(2L),
            SESSION_ID,
            id(2L),
            new TurnStartPayload(TurnStartReason.INPUT, settings(917L), OWNER_THREAD_ID),
            time(id(3L)));
    assertThrows(
        IllegalArgumentException.class, () -> new EntryPath(List.of(root, start, duplicate)));
  }

  @Test
  void rejectsSecondOpenTurnStart() {
    Entry root = root(settings(904L));
    Entry first = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(907L));
    Entry second = turnStart(id(3L), id(2L), TurnStartReason.INPUT, settings(908L));
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, first, second)));
  }

  @Test
  void rejectsTurnEndWithoutOpenTurnStart() {
    Entry root = root(settings(904L));
    Entry user = userMessage(id(2L), id(1L));
    Entry end = turnEnd(id(3L), id(2L), id(2L), TurnEndOutcome.COMPLETED, null);
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, user, end)));
  }

  @Test
  void rejectsTurnEndWithWrongTurnStartReference() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry end =
        turnEnd(id(3L), id(2L), id(99L), TurnEndOutcome.CANCELLED, TurnEndReason.HISTORY_CUT);
    assertThrows(IllegalArgumentException.class, () -> new EntryPath(List.of(root, start, end)));
  }

  @Test
  void modelAttemptFailuresAreConsecutiveAndPrecedeTheAssistantResult() {
    Entry root = root(settings(904L));
    Entry turn = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));
    Entry failure1 = modelAttemptFailure(id(4L), id(3L), 1);
    Entry failure2 = modelAttemptFailure(id(5L), id(4L), 2);
    Entry assistant = assistantMessage(id(6L), id(5L));
    Entry end = turnEnd(id(7L), id(6L), id(2L), TurnEndOutcome.COMPLETED, null);

    EntryPath path = new EntryPath(List.of(root, turn, user, failure1, failure2, assistant, end));
    assertEquals(end, path.head());
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, turn, user, modelAttemptFailure(id(4L), id(3L), 2))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    turn,
                    user,
                    assistantMessage(id(4L), id(3L)),
                    modelAttemptFailure(id(5L), id(4L), 1))));
  }

  @Test
  void modelAttemptFailureIsRejectedWithoutInputOrInsideCompaction() {
    Entry root = root(settings(904L));
    Entry inputTurn = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, inputTurn, modelAttemptFailure(id(3L), id(2L), 1))));

    Entry compaction = compactionStart(id(2L), id(1L), settings(905L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, compaction, modelAttemptFailure(id(3L), id(2L), 1))));
  }

  private static final Long SESSION_ID = id(1L);

  /**
   * N1：回合之间的系统通知是「待下一 INPUT 接纳」的输入来源，因此 notification-only 的 INPUT 无需再写 USER 消息即可规划；该 pending
   * 输入只被紧随的 INPUT 消费一次。
   */
  @Test
  void notificationOnlyInputTurnIsValidBetweenTurns() {
    Entry root = root(settings(904L));
    Entry notification = notification(id(2L), id(1L));
    Entry start = turnStart(id(3L), id(2L), TurnStartReason.INPUT, settings(905L));
    Entry reply = assistantMessage(id(4L), id(3L));
    Entry end = turnEnd(id(5L), id(4L), id(3L), TurnEndOutcome.COMPLETED, null);

    EntryPath path = new EntryPath(List.of(root, notification, start, reply, end));

    assertEquals(end, path.head());
  }

  /** N1：pending 通知只被紧随的 INPUT 消费一次；下一个 INPUT 仍需自己的 USER/CUSTOM 输入。 */
  @Test
  void pendingNotificationIsConsumedByExactlyOneFollowingInput() {
    Entry root = root(settings(904L));
    Entry notification = notification(id(2L), id(1L));
    Entry first = turnStart(id(3L), id(2L), TurnStartReason.INPUT, settings(905L));
    Entry firstReply = assistantMessage(id(4L), id(3L));
    Entry firstEnd = turnEnd(id(5L), id(4L), id(3L), TurnEndOutcome.COMPLETED, null);
    Entry second = turnStart(id(6L), id(5L), TurnStartReason.INPUT, settings(905L));
    Entry secondReply = assistantMessage(id(7L), id(6L));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(root, notification, first, firstReply, firstEnd, second, secondReply)));
  }

  /** N1：COMPACTION turn 不消费 pending 通知，紧随其后的 INPUT 仍可用该通知满足输入前置。 */
  @Test
  void compactionPreservesPendingNotificationForFollowingInput() {
    Entry root = root(settings(904L));
    Entry notification = notification(id(2L), id(1L));
    Entry compaction = compactionStart(id(3L), id(2L), settings(905L));
    Entry summary = compactionResult(id(4L), id(3L));
    Entry compactionEnd =
        new Entry(
            id(5L),
            SESSION_ID,
            id(4L),
            new CompactionEndPayload(id(3L), TurnEndOutcome.COMPLETED, true, null),
            time(id(5L)));
    Entry start = turnStart(id(6L), id(5L), TurnStartReason.INPUT, settings(905L));
    Entry reply = assistantMessage(id(7L), id(6L));
    Entry end = turnEnd(id(8L), id(7L), id(6L), TurnEndOutcome.COMPLETED, null);

    EntryPath path =
        new EntryPath(
            List.of(root, notification, compaction, summary, compactionEnd, start, reply, end));

    assertEquals(end, path.head());
  }

  /** N1：INPUT 输入段内的通知合法（assistant 结果之前），但绝不晚于 assistant 结果。 */
  @Test
  void notificationInsideInputTurnMustPrecedeAssistantResult() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry notification = notification(id(3L), id(2L));
    Entry reply = assistantMessage(id(4L), id(3L));
    Entry end = turnEnd(id(5L), id(4L), id(2L), TurnEndOutcome.COMPLETED, null);
    assertEquals(end, new EntryPath(List.of(root, start, notification, reply, end)).head());

    Entry user = userMessage(id(3L), id(2L));
    Entry afterAssistant = notification(id(5L), id(4L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, user, reply, afterAssistant)));
  }

  private static Entry notification(Long id, Long parentId) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new NotificationPayload(
            key(900L),
            NotificationKind.JOB_RESULT,
            id(901L),
            new JobReceipt(
                "job",
                JobKind.SUBAGENT,
                JobStatus.COMPLETED,
                "agent",
                null,
                null,
                null,
                null,
                null,
                JobSource.NATIVE),
            null),
        time(id));
  }

  private static Entry root(BranchSettings settings) {
    return new Entry(id(1L), SESSION_ID, null, new RootPayload(settings), BASE);
  }

  private static Entry compactionInstruction(Long entryId, Long parentId) {
    return new Entry(
        entryId,
        SESSION_ID,
        parentId,
        new CustomMessagePayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(new TextMessageContent(CompactionBranchPrompts.instruction(128))))),
        time(entryId));
  }

  private static Entry compactionToolError(
      Long entryId,
      Long parentId,
      Long assistantEntryId,
      String callId,
      String toolName,
      int callIndex) {
    return new Entry(
        entryId,
        SESSION_ID,
        parentId,
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        callId,
                        toolName,
                        toolName,
                        List.of(new TextMessageContent(CompactionBranchContract.TOOL_ERROR)),
                        true,
                        "{}"))),
            null,
            new ToolResultMetadata(
                id(900L + callIndex),
                assistantEntryId,
                callIndex,
                ToolResultStatus.FAILED,
                null,
                null)),
        time(entryId));
  }

  private static Entry turnStart(
      Long id, Long parentId, TurnStartReason reason, BranchSettings settings) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new TurnStartPayload(reason, settings, OWNER_THREAD_ID),
        time(id));
  }

  private static Entry turnEnd(
      Long id, Long parentId, Long turnStartEntryId, TurnEndOutcome outcome, TurnEndReason reason) {
    return turnEnd(id, parentId, turnStartEntryId, outcome, false, reason);
  }

  private static Entry turnEnd(
      Long id,
      Long parentId,
      Long turnStartEntryId,
      TurnEndOutcome outcome,
      boolean continueModel,
      TurnEndReason reason) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new TurnEndPayload(turnStartEntryId, outcome, continueModel, reason),
        time(id));
  }

  private static Entry userMessage(Long id, Long parentId) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hi"))),
            null,
            null),
        time(id));
  }

  private static Entry customMessage(Long id, Long parentId) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new CustomMessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("custom")))),
        time(id));
  }

  /** 形状合法的 core {@code <system-reminder>} CUSTOM_MESSAGE。 */
  private static Entry runtimeReminder(Long id, Long parentId, String text) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new CustomMessagePayload(AgentMessage.user(SystemReminder.wrap(text))),
        time(id));
  }

  private static Entry assistantMessage(Long id, Long parentId, String... toolCalls) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (String toolCall : toolCalls) {
      int separator = toolCall.indexOf(':');
      contents.add(
          new ToolCallMessageContent(
              toolCall.substring(0, separator),
              toolCall.substring(separator + 1),
              toolCall.substring(separator + 1),
              "{}"));
    }
    if (contents.isEmpty()) {
      contents.add(new TextMessageContent("answer"));
    }
    GenerationStopReason stopReason =
        toolCalls.length == 0 ? GenerationStopReason.COMPLETE : GenerationStopReason.COMPLETE;
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, contents), metadata(stopReason), null),
        time(id));
  }

  private static Entry toolResult(
      Long id,
      Long parentId,
      int callIndex,
      Long assistantEntryId,
      String toolCallId,
      String toolName) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        toolCallId,
                        toolName,
                        toolName,
                        List.of(new TextMessageContent("ok")),
                        false,
                        "{}"))),
            null,
            new ToolResultMetadata(
                id(9001L), assistantEntryId, callIndex, ToolResultStatus.SUCCEEDED, null, null)),
        time(id));
  }

  private static Entry compactionStart(Long id, Long parentId, BranchSettings settings) {
    return compactionStart(id, parentId, settings, CompactionTrigger.THRESHOLD);
  }

  private static Entry compactionStart(
      Long id, Long parentId, BranchSettings settings, CompactionTrigger trigger) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new CompactionStartPayload(
            CompactionStart.pending(trigger, id(1L)), settings, OWNER_THREAD_ID, null),
        time(id));
  }

  private static Entry compactionResult(Long id, Long parentId) {
    return new Entry(id, SESSION_ID, parentId, new CompactionPayload("summary", null), time(id));
  }

  private static Entry assistantError(Long id, Long parentId) {
    return assistantErrorWithMessage(id, parentId, "MODEL_FAILED", "down");
  }

  private static Entry assistantErrorWithMessage(
      Long id, Long parentId, String code, String message) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new AssistantErrorPayload(new AssistantError(code, message), null),
        time(id));
  }

  /** STOP barrier：稳定 CANCELLED code 的 ASSISTANT_ERROR。 */
  private static Entry cancelBarrier(Long id, Long parentId) {
    return assistantErrorWithMessage(
        id, parentId, AssistantError.CANCELLED_CODE, "Cancelled by user");
  }

  private static Entry modelAttemptFailure(Long id, Long parentId, int attempt) {
    Instant failedAt = time(id);
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new ModelAttemptFailurePayload(
            new ModelAttemptSnapshot(attempt, attempt, "partial-" + attempt, ""),
            ModelSelection.model(21L, "v1"),
            null,
            new AssistantError("TRANSIENT", "down-" + attempt),
            failedAt.plusSeconds(1)),
        failedAt);
  }

  private static Entry assistantAborted(Long id, Long parentId) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new AssistantAbortedPayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("partial")))),
        time(id));
  }

  @Test
  void nativeCompactionIsTransparentToTurnGrammarAndIgnoredInTrailingControl() {
    Entry root = root(settings(904L));
    Entry start = turnStart(id(2L), id(1L), TurnStartReason.INPUT, settings(905L));
    Entry user = userMessage(id(3L), id(2L));
    Entry nativeAuditInTurn = nativeCompaction(id(4L), id(3L));
    Entry assistant = assistantMessage(id(5L), id(4L));
    Entry end = turnEnd(id(6L), id(5L), id(2L), TurnEndOutcome.COMPLETED, null);
    Entry nativeAuditOutside = nativeCompaction(id(7L), id(6L));

    EntryPath path =
        new EntryPath(
            List.of(root, start, user, nativeAuditInTurn, assistant, end, nativeAuditOutside));
    assertEquals(end, path.headIgnoringTrailingControlEntries());
    assertEquals(settings(905L), path.baseSettings());
    assertFalse(path.openTurnStart().isPresent());
  }

  @Test
  void nativeCompactionSpanRequiresAuditAndCannotContinueOrUseSummary() {
    Entry root = root(settings(904L));
    Entry start = nativeCompactionStart(id(2L), id(1L));
    Entry audit = nativeCompaction(id(3L), id(2L));
    Entry end =
        new Entry(
            id(4L),
            SESSION_ID,
            id(3L),
            new CompactionEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null),
            time(id(4L)));

    assertEquals(end, new EntryPath(List.of(root, start, audit, end)).head());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    new Entry(
                        id(4L),
                        SESSION_ID,
                        id(2L),
                        new CompactionEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null),
                        time(id(4L))))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EntryPath(
                List.of(
                    root,
                    start,
                    audit,
                    new Entry(
                        id(4L),
                        SESSION_ID,
                        id(3L),
                        new CompactionEndPayload(id(2L), TurnEndOutcome.COMPLETED, true, null),
                        time(id(4L))))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EntryPath(List.of(root, start, compactionResult(id(3L), id(2L)))));
  }

  private static Entry nativeCompactionStart(Long id, Long parentId) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new CompactionStartPayload(
            CompactionStart.nativeRequest(), settings(918L), OWNER_THREAD_ID, null),
        time(id));
  }

  private static Entry nativeCompaction(Long id, Long parentId) {
    return new Entry(
        id,
        SESSION_ID,
        parentId,
        new NativeCompactionPayload("auto", 100L, 50L, 50L, 10L),
        time(id));
  }

  private static AssistantMessageMetadata metadata(GenerationStopReason reason) {
    ModelUsage usage = new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L);
    return new AssistantMessageMetadata(reason, usage);
  }

  private static Instant time(Long id) {
    return BASE.plusSeconds(id);
  }

  private static BranchSettings settings(long agentId) {
    return new BranchSettings(id(agentId), new ExecutionSelection("fake", "{}"));
  }
}
