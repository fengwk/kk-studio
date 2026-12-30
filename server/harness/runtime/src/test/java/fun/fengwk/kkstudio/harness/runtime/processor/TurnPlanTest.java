package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.command;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.path;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.seedCommand;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** TurnPlan 不可变快照校验：非负 cutoff、非空引用与 deferred user demand 推导。 */
class TurnPlanTest {

  @Test
  void validPlanIsAcceptedAndListsAreDefensivelyCopied() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath candidatePath = path(store, baseline.threadId());
    UUID commandId =
        seedCommand(
            store,
            baseline.threadId(),
            new UserMessageCommandPayload(TurnPlanTestSupport.userMessage("hi")));
    ThreadCommand message = command(store, baseline.threadId(), commandId);
    var planned = new ArrayList<>(List.of(message));
    var consumed = new ArrayList<>(planned);
    var applied = new HashMap<>(Map.of(message.sequence(), TestIds.id(100)));
    List<Entry> entries = new ArrayList<>(candidatePath.entries());
    TurnPlan plan =
        new TurnPlan(
            baseline.threadId(),
            baseline.sessionId(),
            1L,
            planned,
            consumed,
            applied,
            entries,
            candidatePath,
            TestIds.id(99),
            TestIds.id(100),
            TurnStartReason.INPUT,
            null);
    planned.clear();
    consumed.clear();
    applied.clear();
    entries.clear();
    assertEquals(baseline.threadId(), plan.threadId());
    assertEquals(TestIds.id(100), plan.candidateHeadEntryId());
    assertEquals(TurnStartReason.INPUT, plan.reason());
    assertEquals(candidatePath.entries(), plan.candidateEntries());
    assertEquals(List.of(message), plan.plannedCommands());
    assertEquals(List.of(message), plan.consumedCommands());
    assertEquals(Map.of(message.sequence(), TestIds.id(100)), plan.appliedEntryIds());
    assertFalse(plan.hasDeferredUserMessages());
  }

  @Test
  void hasDeferredUserMessagesDerivesFromPlannedMinusConsumed() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    UUID messageCommandId =
        seedCommand(
            store,
            baseline.threadId(),
            new UserMessageCommandPayload(TurnPlanTestSupport.userMessage("hi")));
    ThreadCommand message = command(store, baseline.threadId(), messageCommandId);
    EntryPath candidatePath = path(store, baseline.threadId());
    // continuation 保留 message 命令（未消费）-> deferred wake。
    TurnPlan withDeferred =
        new TurnPlan(
            baseline.threadId(),
            baseline.sessionId(),
            1L,
            List.of(message),
            List.of(),
            Map.of(),
            candidatePath.entries(),
            candidatePath,
            TestIds.id(99),
            TestIds.id(100),
            TurnStartReason.CONTINUATION,
            null);
    assertTrue(withDeferred.hasDeferredUserMessages());
    // 同一命令已被消费 -> 不需要 wake。
    TurnPlan consumed =
        new TurnPlan(
            baseline.threadId(),
            baseline.sessionId(),
            1L,
            List.of(message),
            List.of(message),
            Map.of(),
            candidatePath.entries(),
            candidatePath,
            TestIds.id(99),
            TestIds.id(100),
            TurnStartReason.CONTINUATION,
            null);
    assertFalse(consumed.hasDeferredUserMessages());
  }

  /** CONTINUATION 不消费任何排队命令：用户消息、定制消息与通知全部留待下一轮，也不追加对应 Entry。 */
  @Test
  void continuationConsumesNeitherMessagesNorNotifications() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath source = path(store, baseline.threadId());
    ThreadCommand user =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new UserMessageCommandPayload(AgentMessage.user("user later"))));
    ThreadCommand custom =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new CustomMessageCommandPayload(AgentMessage.user("custom later"))));
    ThreadCommand notice = notification(store, baseline.threadId(), 120);
    List<ThreadCommand> queued = List.of(user, custom, notice);

    for (ThreadCommand command : queued) {
      assertFalse(TurnPlanBuilder.isConsumed(TurnStartReason.CONTINUATION, command));
    }

    TurnPlan plan =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                source,
                TurnStartReason.CONTINUATION,
                queued,
                notice.sequence(),
                ids(7300),
                NOW,
                false,
                List.of(),
                null);

    assertEquals(List.of(), plan.consumedCommands());
    assertEquals(Map.of(), plan.appliedEntryIds());
    assertEquals(queued, plan.plannedCommands());
    assertTrue(plan.hasDeferredUserMessages());
    assertEquals(1, plan.candidateEntries().size());
    TurnStartPayload start = (TurnStartPayload) plan.candidateEntries().getFirst().payload();
    assertEquals(TurnStartReason.CONTINUATION, start.reason());
    assertEquals(source.baseSettings(), start.settings());
  }

  /** 本轮分支设置：Start 输入携带的设置生效；未携带时沿用当前分支设置。 */
  @Test
  void inputUsesStartSettingsWhenPresentAndFallsBackToBranchSettings() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath source = path(store, baseline.threadId());
    BranchSettings override =
        new BranchSettings(
            TestIds.id(77), new ExecutionSelection("fake", "{\"model\":\"override\"}"));
    ThreadCommand withSettings =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new UserMessageCommandPayload(
                    AgentMessage.user("switch model"), null, override, null)));
    ThreadCommand plain =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new UserMessageCommandPayload(AgentMessage.user("keep model"))));

    TurnPlan overridden =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                source,
                TurnStartReason.INPUT,
                List.of(withSettings),
                withSettings.sequence(),
                ids(7400),
                NOW,
                false,
                List.of(),
                null);
    assertEquals(
        override,
        ((TurnStartPayload) overridden.candidatePath().openTurnStart().orElseThrow().payload())
            .settings());

    TurnPlan fallback =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                source,
                TurnStartReason.INPUT,
                List.of(plain),
                plain.sequence(),
                ids(7500),
                NOW,
                false,
                List.of(),
                null);
    assertEquals(
        source.baseSettings(),
        ((TurnStartPayload) fallback.candidatePath().openTurnStart().orElseThrow().payload())
            .settings());
  }

  /** 测试意图：INPUT 计划把被消费的 CUSTOM_MESSAGE 冻结为 CustomMessagePayload Entry，且不改写 settings 快照。 */
  @Test
  void consumedCustomMessageIsFrozenAsCoreCustomEntryWithoutChangingSettings() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath sourcePath = path(store, baseline.threadId());
    UUID key =
        seedCommand(
            store,
            baseline.threadId(),
            new CustomMessageCommandPayload(AgentMessage.user("runtime reminder")));
    ThreadCommand custom = command(store, baseline.threadId(), key);

    TurnPlan plan =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                sourcePath,
                TurnStartReason.INPUT,
                List.of(custom),
                1L,
                ids(7_100L),
                NOW,
                false,
                List.of(),
                null);

    assertEquals(List.of(custom), plan.consumedCommands());
    assertEquals(2, plan.candidateEntries().size());
    assertEquals(
        TurnStartReason.INPUT,
        ((TurnStartPayload) plan.candidateEntries().get(0).payload()).reason());
    assertEquals(sourcePath.baseSettings(), plan.candidatePath().baseSettings());
    CustomMessagePayload frozen = (CustomMessagePayload) plan.candidateEntries().get(1).payload();
    assertEquals(AgentMessage.user("runtime reminder"), frozen.message());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void notificationOnlyTurnInheritsHistoryAndConsumesAllNotifications(boolean nativeHistory) {
    var store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    var source = path(store, baseline.threadId());
    var agent = new TurnIdentity.AgentRef(source.baseSettings().agentId(), TestIds.id(102), "fake");
    var original =
        new TurnIdentity(
            TestIds.id(103),
            TestIds.id(104),
            TestIds.id(999L),
            agent,
            new TurnIdentity.Placement(TestIds.id(105), TestIds.id(998L), "/dispatch"),
            List.of(),
            7);
    var history = new ArrayList<>(source.entries());
    var previousStart = TestIds.id(112);
    history.add(
        new Entry(
            previousStart,
            source.root().sessionId(),
            source.head().id(),
            TurnStartPayload.execution(
                TurnStartReason.INPUT, source.baseSettings(), baseline.threadId(), original),
            NOW));
    history.add(
        new Entry(
            TestIds.id(113),
            source.root().sessionId(),
            previousStart,
            new TurnEndPayload(
                previousStart, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
            NOW));
    var expected = original;
    if (nativeHistory) {
      var settings = source.baseSettings();
      var session = source.root().sessionId();
      expected =
          new TurnIdentity(
              TestIds.id(114),
              TestIds.id(104),
              TestIds.id(999L),
              agent,
              original.placement(),
              List.of(),
              7);
      int sequence = 115;
      for (var launch :
          List.of(
              NativeLaunchPayload.execution(expected, settings, baseline.threadId(), List.of()),
              new NativeLaunchPayload(null, settings, baseline.threadId(), List.of()),
              NativeLaunchPayload.execution(original, settings, TestIds.id(121), List.of()))) {
        history.add(
            new Entry(TestIds.id(sequence++), session, history.getLast().id(), launch, NOW));
        var terminal =
            new NativeTerminalPayload(
                launch.identity(), launch.ownerThreadId(), NativeTerminalStatus.CANCELLED, null);
        history.add(
            new Entry(TestIds.id(sequence++), session, history.getLast().id(), terminal, NOW));
      }
    }
    source = new EntryPath(history);
    var first = notification(store, baseline.threadId(), 108);
    var sibling = notification(store, baseline.threadId(), 109);
    var later = notification(store, baseline.threadId(), 110);

    var plan =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                source,
                TurnStartReason.INPUT,
                List.of(first, sibling, later),
                later.sequence(),
                ids(7200),
                NOW,
                false,
                List.of(),
                null);

    assertEquals(List.of(first, sibling, later), plan.consumedCommands());
    assertEquals(later.sequence(), plan.cutoffSequence());
    assertFalse(plan.hasDeferredUserMessages());
    var start = (TurnStartPayload) plan.candidateEntries().getFirst().payload();
    assertEquals(expected, start.identity());
  }

  @Test
  void newUserIdentityTakesPrecedenceOverOlderAppliedNotification() {
    var store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    var source = path(store, baseline.threadId());
    var agent = new TurnIdentity.AgentRef(source.baseSettings().agentId(), TestIds.id(202), "fake");
    var oldIdentity =
        new TurnIdentity(
            TestIds.id(203), TestIds.id(202), TestIds.id(999L), agent, null, List.of(), 1);
    var newIdentity =
        new TurnIdentity(
            TestIds.id(204), TestIds.id(202), TestIds.id(999L), agent, null, List.of(), 1);
    var oldNotification = notification(store, baseline.threadId(), 205);
    var user =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new UserMessageCommandPayload(
                    AgentMessage.user("new execution"), newIdentity, null, null)));

    var plan =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                source,
                TurnStartReason.INPUT,
                List.of(user),
                user.sequence(),
                ids(7300),
                NOW,
                true,
                List.of(oldNotification),
                null);

    assertEquals(
        newIdentity, ((TurnStartPayload) plan.candidateEntries().getFirst().payload()).identity());
    assertEquals(List.of(user), plan.consumedCommands());
  }

  private static ThreadCommand notification(InMemoryHarnessStore store, Long threadId, long id) {
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                TestIds.key(id),
                NotificationKind.JOB_RESULT,
                TestIds.id(111),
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
                null));
    return command(store, threadId, seedCommand(store, threadId, payload));
  }

  /** 确定性 id 分配器：planner 为 TURN_START 与每个冻结 Entry 各取一个新 id。 */
  private static IdGenerator ids(long base) {
    AtomicLong sequence = new AtomicLong();
    return () -> TestIds.id(base + sequence.incrementAndGet());
  }

  @Test
  void rejectsNegativeCutoff() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath candidatePath = path(store, baseline.threadId());
    Long threadId = baseline.threadId();
    Long sessionId = baseline.sessionId();
    assertThrows(
        IllegalArgumentException.class,
        () -> validPlan(threadId, sessionId, -1L, candidatePath, TestIds.id(99), TestIds.id(100)));
  }

  @Test
  void rejectsNullReferences() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath candidatePath = path(store, baseline.threadId());
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnPlan(
                baseline.threadId(),
                baseline.sessionId(),
                0L,
                List.of(),
                List.of(),
                Map.of(),
                List.of(),
                null,
                TestIds.id(99),
                TestIds.id(100),
                TurnStartReason.INPUT,
                null));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnPlan(
                baseline.threadId(),
                baseline.sessionId(),
                0L,
                List.of(),
                List.of(),
                Map.of(),
                List.of(),
                candidatePath,
                TestIds.id(99),
                TestIds.id(100),
                null,
                null));
  }

  private static TurnPlan validPlan(
      Long threadId,
      Long sessionId,
      long cutoffSequence,
      EntryPath candidatePath,
      Long turnStartEntryId,
      Long candidateHeadEntryId) {
    return new TurnPlan(
        threadId,
        sessionId,
        cutoffSequence,
        List.of(),
        List.of(),
        Map.of(),
        candidatePath.entries(),
        candidatePath,
        turnStartEntryId,
        candidateHeadEntryId,
        TurnStartReason.INPUT,
        null);
  }
}
