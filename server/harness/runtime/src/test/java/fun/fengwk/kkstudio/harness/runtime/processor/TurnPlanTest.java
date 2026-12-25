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
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** TurnPlan 不可变快照校验：positive id、非负 cutoff、非空引用与 deferred user demand 推导。 */
class TurnPlanTest {

  @Test
  void validPlanIsAcceptedAndListsAreDefensivelyCopied() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath candidatePath = path(store, baseline.threadId());
    List<Entry> entries = candidatePath.entries();
    TurnPlan plan =
        new TurnPlan(
            baseline.threadId(),
            baseline.sessionId(),
            1L,
            List.of(),
            List.of(),
            Map.of(),
            entries,
            candidatePath,
            TestIds.id(99),
            TestIds.id(100),
            TurnStartReason.INPUT,
            null,
            null);
    assertEquals(baseline.threadId(), plan.threadId());
    assertEquals(TestIds.id(100), plan.candidateHeadEntryId());
    assertEquals(TurnStartReason.INPUT, plan.reason());
    assertEquals(entries, plan.candidateEntries());
    assertEquals(List.of(), plan.plannedCommands());
    assertEquals(List.of(), plan.consumedCommands());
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
            null,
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
            null,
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
    ThreadCommand notice = notification(store, baseline.threadId(), 120, null);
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
                null,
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
                    AgentMessage.user("switch model"), null, null, override, null)));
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
                null,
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
                null,
                false,
                List.of(),
                null);
    assertEquals(
        source.baseSettings(),
        ((TurnStartPayload) fallback.candidatePath().openTurnStart().orElseThrow().payload())
            .settings());
  }

  /** 测试意图：STOP Turn 只由 StopControl 在其停止事务内完整写入，planner 对 STOP 必须 fail closed，绝不生成模型工作计划。 */
  @Test
  void stopReasonIsNeverPlannedByTheProcessor() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath sourcePath = path(store, baseline.threadId());

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new TurnPlanBuilder()
                    .build(
                        baseline.threadId(),
                        sourcePath,
                        TurnStartReason.STOP,
                        List.of(),
                        0L,
                        ids(7_000L),
                        NOW,
                        null,
                        false,
                        List.of(),
                        null));

    assertEquals("STOP turns are never planned by the processor", error.getMessage());
  }

  /** 测试意图：INPUT 计划把被消费的 CUSTOM_MESSAGE 冻结为 CORE CustomMessagePayload Entry，且不改写 settings 快照。 */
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
                null,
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
    assertEquals(CustomMessagePayload.CORE_CONTRIBUTOR_ID, frozen.contributorId());
    assertEquals(CustomMessagePayload.CORE_CUSTOM_TYPE, frozen.customType());
    assertEquals(AgentMessage.user("runtime reminder"), frozen.message());
  }

  @Test
  void notificationOnlyTurnInheritsHistoryAndConsumesAllNotifications() {
    var store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    var source = path(store, baseline.threadId());
    var agent = new TurnIdentity.AgentRef(source.baseSettings().agentId(), TestIds.id(102), "fake");
    var original =
        new TurnIdentity(
            TestIds.id(103),
            TestIds.id(104),
            new UUID(0L, 999L),
            agent,
            new TurnIdentity.Placement(TestIds.id(105), new UUID(0L, 998L), "/dispatch"),
            List.of(),
            source.head().id(),
            7);
    var other =
        new TurnIdentity(
            TestIds.id(106),
            TestIds.id(107),
            new UUID(0L, 999L),
            agent,
            null,
            List.of(),
            source.head().id(),
            0);
    var history = new ArrayList<>(source.entries());
    var previousStart = TestIds.id(112);
    history.add(
        new Entry(
            previousStart,
            source.root().sessionId(),
            source.head().id(),
            TurnStartPayload.execution(
                TurnStartReason.INPUT, source.baseSettings(), baseline.threadId(), null, original),
            NOW));
    history.add(
        new Entry(
            TestIds.id(113),
            source.root().sessionId(),
            previousStart,
            new TurnEndPayload(
                previousStart, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT, null),
            NOW));
    source = new EntryPath(history);
    var first = notification(store, baseline.threadId(), 108, original);
    var sibling = notification(store, baseline.threadId(), 109, original);
    var later = notification(store, baseline.threadId(), 110, other);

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
                null,
                false,
                List.of(),
                null);

    assertEquals(List.of(first, sibling, later), plan.consumedCommands());
    assertEquals(later.sequence(), plan.cutoffSequence());
    assertFalse(plan.hasDeferredUserMessages());
    var start = (TurnStartPayload) plan.candidateEntries().getFirst().payload();
    assertEquals(original, start.identity());
  }

  @Test
  void newUserIdentityTakesPrecedenceOverOlderAppliedNotification() {
    var store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    var source = path(store, baseline.threadId());
    var agent = new TurnIdentity.AgentRef(source.baseSettings().agentId(), TestIds.id(202), "fake");
    var oldIdentity =
        new TurnIdentity(
            TestIds.id(203),
            TestIds.id(202),
            new UUID(0L, 999L),
            agent,
            null,
            List.of(),
            source.head().id(),
            1);
    var newIdentity =
        new TurnIdentity(
            TestIds.id(204),
            TestIds.id(202),
            new UUID(0L, 999L),
            agent,
            null,
            List.of(),
            source.head().id(),
            1);
    var oldNotification = notification(store, baseline.threadId(), 205, oldIdentity);
    var user =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new UserMessageCommandPayload(
                    AgentMessage.user("new execution"), newIdentity, null, null, null)));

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
                null,
                true,
                List.of(oldNotification),
                null);

    assertEquals(
        newIdentity, ((TurnStartPayload) plan.candidateEntries().getFirst().payload()).identity());
    assertEquals(List.of(user), plan.consumedCommands());
  }

  private static ThreadCommand notification(
      InMemoryHarnessStore store, UUID threadId, long id, TurnIdentity dispatch) {
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                TestIds.id(id),
                NotificationKind.JOB_RESULT,
                TestIds.id(111),
                new JobReceipt(
                    "job", JobKind.SUBAGENT, JobStatus.COMPLETED, "agent", null, null, null, null),
                null));
    return command(store, threadId, seedCommand(store, threadId, payload));
  }

  /** 确定性 id 分配器：planner 为 TURN_START 与每个冻结 Entry 各取一个新 id。 */
  private static Supplier<UUID> ids(long base) {
    AtomicLong sequence = new AtomicLong();
    return () -> TestIds.id(base + sequence.incrementAndGet());
  }

  @Test
  void rejectsNonPositiveIdsAndNegativeCutoff() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath candidatePath = path(store, baseline.threadId());
    UUID threadId = baseline.threadId();
    UUID sessionId = baseline.sessionId();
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
                null,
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
                null,
                null));
  }

  private static TurnPlan validPlan(
      UUID threadId,
      UUID sessionId,
      long cutoffSequence,
      EntryPath candidatePath,
      UUID turnStartEntryId,
      UUID candidateHeadEntryId) {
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
        null,
        null);
  }
}
