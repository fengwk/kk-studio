package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinProjector;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link OwnerTurnSettlement} 的压缩回合结算分支：只有任务内（非 USER_REQUEST）的成功压缩机械续作 owner 模型，失败与取消都不自我唤醒。
 *
 * <p>直接调用 {@code settle}：一次真实事务内锁定 owner Thread、消费已匹配的 SETTLE_OWNER_TURN Join，并观察 durable
 * 结果——TURN_END payload 与结算后的 THREAD Work 行。
 */
class OwnerTurnSettlementTest {

  private static final BranchSettings SETTINGS =
      new BranchSettings(TestIds.id(900L), new ExecutionSelection("fake", "{}"));
  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final String HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String SUMMARY = "summary of the compacted history";
  private static final Long PARENT_THREAD_ID = TestIds.id(1L);
  private static final int OUTPUT_BUDGET = 4_096;
  private static final AssistantMessageMetadata SUMMARY_METADATA =
      new AssistantMessageMetadata(
          GenerationStopReason.COMPLETE, new ModelUsage(7L, 5L, 0L, 0L, Map.of(), 0L, 12L));

  /** 测试意图：自动压缩成功后，owner 的模型回合被机械续作（同一 THREAD Work 行推进 wake 后保留）。 */
  @Test
  void compactionContinuationRequestsTheNextModelWake() {
    Fixture fixture = fixture(CompactionTrigger.THRESHOLD, ChildTerminal.COMPLETED);

    settle(fixture);

    EntryPath path = settledPath(fixture);
    CompactionEndPayload end = (CompactionEndPayload) path.head().payload();
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertEquals(true, end.continueModel());
    assertNull(end.reason());
    assertEquals(SUMMARY, compactionPayload(path).summaryText());
    assertEquals(SUMMARY_METADATA, compactionPayload(path).assistantMetadata());
    Work wake = threadWork(fixture);
    assertNotNull(wake);
    assertEquals(2L, wake.wakeVersion());
    assertNull(wake.leaseToken());
  }

  /** 测试意图：用户显式发起的摘要维护不产生模型续作义务，成功结算后不再留下 THREAD Work。 */
  @Test
  void userRequestedCompactionCompletesWithoutContinuation() {
    Fixture fixture = fixture(CompactionTrigger.USER_REQUEST, ChildTerminal.COMPLETED);

    settle(fixture);

    EntryPath path = settledPath(fixture);
    CompactionEndPayload end = (CompactionEndPayload) path.head().payload();
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertEquals(false, end.continueModel());
    assertNull(end.reason());
    assertNull(threadWork(fixture));
  }

  /** 测试意图：子执行失败的不完整摘要落 ASSISTANT_ERROR，回合 FAILED 且绝不机械唤醒 owner。 */
  @Test
  void failedCompactionChildSettlesWithoutMechanicalWake() {
    Fixture fixture = fixture(CompactionTrigger.THRESHOLD, ChildTerminal.FAILED);

    settle(fixture);

    EntryPath path = settledPath(fixture);
    CompactionEndPayload end = (CompactionEndPayload) path.head().payload();
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(TurnEndReason.TURN_FAILED, end.reason());
    assertEquals(false, end.continueModel());
    assertEquals("COMPACTION_FAILED", errorPayload(path).error().code());
    assertNull(threadWork(fixture));
  }

  /** 子 Agent 自身的压缩失败是它的最终失败，必须交给等待中的上级，不能让上级一直等待。 */
  @Test
  void failedCompactionOfASubagentIsReportedToItsWaitingParent() {
    Fixture fixture = subagentFixture(ChildTerminal.FAILED);

    settle(fixture);

    ThreadJoin parentJoin =
        fixture.store().transaction(tx -> tx.joins().find(id(5_011L)).orElseThrow());
    assertEquals(settledPath(fixture).head().id(), parentJoin.terminalEntryId());
    var receipt =
        fixture
            .store()
            .transaction(tx -> ThreadJoinProjector.INSTANCE.project(tx, parentJoin).orElseThrow());
    assertEquals(ThreadJoinOutcome.ERROR, receipt.outcome());
    assertEquals("compaction model failed", receipt.error());
    var queued =
        fixture
            .store()
            .transaction(
                tx -> {
                  tx.threads().lock(PARENT_THREAD_ID).orElseThrow();
                  return tx.commands().loadQueued(PARENT_THREAD_ID);
                });
    assertEquals(1, queued.size());
    assertInstanceOf(NotificationCommandPayload.class, queued.getFirst().payload());
  }

  /** 测试意图：子执行被停止的压缩回合以 STOPPED 结算，Join 回执冻结边界，且不机械唤醒。 */
  @Test
  void cancelledCompactionChildSettlesWithoutMechanicalWake() {
    Fixture fixture = fixture(CompactionTrigger.THRESHOLD, ChildTerminal.CANCELLED);

    settle(fixture);

    EntryPath path = settledPath(fixture);
    CompactionEndPayload end = (CompactionEndPayload) path.head().payload();
    assertEquals(TurnEndOutcome.STOPPED, end.outcome());
    assertEquals(TurnEndReason.USER_STOP, end.reason());
    assertEquals(TurnEndReason.USER_STOP, end.reason());
    assertEquals(false, end.continueModel());
    assertEquals(AssistantError.CANCELLED_CODE, errorPayload(path).error().code());
    assertNull(threadWork(fixture));
  }

  /** 测试意图：Join 尚未匹配时结算只完成 claim 继续等待，不写任何回合结果。 */
  @Test
  void unmatchedJoinCompletesTheClaimWithoutSettlingTheTurn() {
    Fixture fixture = pendingFixture(CompactionTrigger.THRESHOLD);
    EntryPath before = settledPath(fixture);
    Entry anchor = before.openCompactionStart().orElseThrow();
    assertEquals(anchor, before.head());

    settle(fixture);

    EntryPath path = settledPath(fixture);
    assertEquals(before.entries(), path.entries());
    assertEquals(anchor, path.openCompactionStart().orElseThrow());
    assertNull(threadWork(fixture));
  }

  /** 测试意图：只有 owner 自己的开放摘要压缩区间等待子执行；其它模式、非 owner 历史与原生压缩都返回 null。 */
  @Test
  void onlyTheOwnerSummaryTurnAwaitsAChild() {
    Fixture fixture = fixture(CompactionTrigger.THRESHOLD, ChildTerminal.COMPLETED);
    CompactionStart compaction =
        new CompactionStart(
            CompactionMode.SUMMARY,
            CompactionTrigger.THRESHOLD,
            id(1L),
            id(5_000L),
            fixture.joinId());

    assertNull(
        OwnerTurnSettlement.awaitedSummary(
            ownerThread(fixture),
            new CompactionStartPayload(
                CompactionStart.nativeRequest(), SETTINGS, fixture.ownerThreadId(), null)));
    assertNull(
        OwnerTurnSettlement.awaitedSummary(
            ownerThread(fixture),
            new CompactionStartPayload(compaction, SETTINGS, id(9_000L), null)));
    assertNull(
        OwnerTurnSettlement.awaitedSummary(
            ownerThread(fixture),
            new CompactionStartPayload(
                CompactionStart.nativeRequest(), SETTINGS, fixture.ownerThreadId(), null)));
    assertEquals(
        compaction,
        OwnerTurnSettlement.awaitedSummary(
            ownerThread(fixture),
            new CompactionStartPayload(compaction, SETTINGS, fixture.ownerThreadId(), null)));
  }

  private static void settle(Fixture fixture) {
    InMemoryHarnessStore store = fixture.store();
    store.transaction(
        tx -> {
          ThreadState owner =
              ThreadLifecycleCoordinator.lockThreadWithParent(tx, fixture.ownerThreadId());
          EntryPath path = tx.entries().loadPath(owner.headEntryId());
          Entry openCompaction = path.openCompactionStart().orElseThrow();
          CompactionStartPayload start = (CompactionStartPayload) openCompaction.payload();
          new OwnerTurnSettlement(
                  new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")))
              .settle(
                  tx, fixture.claim(), owner, path, start.compaction(), openCompaction, tx.now());
          return null;
        });
  }

  @Test
  void missingFrozenAnswerDoesNotReuseEarlierMetadata() {
    Fixture fixture = fixture(CompactionTrigger.THRESHOLD, ChildTerminal.NO_ANSWER);

    settle(fixture);

    EntryPath path = settledPath(fixture);
    assertEquals(TurnEndOutcome.FAILED, ((CompactionEndPayload) path.head().payload()).outcome());
    assertEquals("COMPACTION_INVALID_RESPONSE", errorPayload(path).error().code());
  }

  private static ThreadState ownerThread(Fixture fixture) {
    return fixture
        .store()
        .transaction(tx -> tx.threads().find(fixture.ownerThreadId()).orElseThrow());
  }

  private static EntryPath settledPath(Fixture fixture) {
    return fixture
        .store()
        .transaction(
            tx ->
                tx.entries()
                    .loadPath(
                        tx.threads().find(fixture.ownerThreadId()).orElseThrow().headEntryId()));
  }

  /** 测试意图：摘要预算上限以 Join 子 Thread 冻结的 maxOutputTokens 为准。 */
  @Test
  void settlementEvaluatesSummaryAgainstChildMaxOutputTokens() {
    Fixture fixture = fixture(CompactionTrigger.THRESHOLD, ChildTerminal.COMPLETED, 1);

    settle(fixture);

    EntryPath path = settledPath(fixture);
    assertEquals(TurnEndOutcome.FAILED, ((CompactionEndPayload) path.head().payload()).outcome());
    assertEquals("COMPACTION_BUDGET_EXCEEDED", errorPayload(path).error().code());
  }

  private static Work threadWork(Fixture fixture) {
    return fixture
        .store()
        .transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, fixture.ownerThreadId()))
                    .orElse(null));
  }

  private static AssistantErrorPayload errorPayload(EntryPath path) {
    return assertInstanceOf(
        AssistantErrorPayload.class, path.entries().get(path.entries().size() - 2).payload());
  }

  private static CompactionPayload compactionPayload(EntryPath path) {
    return assertInstanceOf(
        CompactionPayload.class, path.entries().get(path.entries().size() - 2).payload());
  }

  private record Fixture(
      InMemoryHarnessStore store, Long ownerThreadId, Long joinId, ClaimedWork claim) {}

  private enum ChildTerminal {
    COMPLETED,
    NO_ANSWER,
    FAILED,
    CANCELLED
  }

  private static Fixture fixture(CompactionTrigger trigger, ChildTerminal terminal) {
    return fixture(trigger, terminal, OUTPUT_BUDGET);
  }

  private static Fixture fixture(
      CompactionTrigger trigger, ChildTerminal terminal, int childMaxOutputTokens) {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    store.setNow(NOW);
    Long childThreadId = id(5_000L);
    Long joinId = id(5_001L);
    Long ownerThreadId = store.transaction(tx -> seedOwner(tx, trigger, childThreadId, joinId));
    store.transaction(
        tx -> {
          seedChild(tx, childThreadId, joinId, ownerThreadId, terminal, childMaxOutputTokens);
          return null;
        });
    return claimOwner(store, ownerThreadId, joinId);
  }

  /** owner 是子 Agent：上级 Thread 用 NOTIFY_PARENT Join 等待它的首个回合。 */
  private static Fixture subagentFixture(ChildTerminal terminal) {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    store.setNow(NOW);
    Long parentThreadId = PARENT_THREAD_ID;
    Long childThreadId = id(5_000L);
    Long joinId = id(5_001L);
    Long ownerThreadId =
        store.transaction(
            tx -> {
              Long sessionId = tx.nextId();
              Long rootEntryId = tx.nextId();
              tx.sessions().insert(new Session(sessionId, "parent-session", NOW));
              tx.entries()
                  .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), NOW));
              tx.threads()
                  .insert(
                      new ThreadState(
                          parentThreadId,
                          sessionId,
                          null,
                          rootEntryId,
                          HASH,
                          "parent",
                          parentThreadId,
                          null,
                          ThreadKind.USER,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0L,
                          1L,
                          0L,
                          NOW,
                          NOW));
              return seedOwner(
                  tx, CompactionTrigger.THRESHOLD, childThreadId, joinId, parentThreadId);
            });
    store.transaction(
        tx -> {
          seedChild(tx, childThreadId, joinId, ownerThreadId, terminal, OUTPUT_BUDGET);
          return null;
        });
    store.transaction(
        tx -> {
          tx.threads().lock(ownerThreadId).orElseThrow();
          Long appliedStart =
              tx.entries()
                  .loadPath(tx.threads().find(ownerThreadId).orElseThrow().headEntryId())
                  .entries()
                  .get(1)
                  .id();
          ThreadCommand source =
              queuedSource(
                  ownerThreadId,
                  new UserMessageCommandPayload(AgentMessage.user("start the task")));
          tx.commands().insert(List.of(source));
          tx.commands().update(List.of(source.markApplied(appliedStart)));
          tx.joins()
              .insert(
                  new ThreadJoin(
                      id(5_011L),
                      parentThreadId,
                      ownerThreadId,
                      1L,
                      null,
                      null,
                      null,
                      NOW,
                      NOW,
                      JoinDelivery.NOTIFY_PARENT,
                      "Agent task",
                      null));
          return null;
        });
    return claimOwner(store, ownerThreadId, joinId);
  }

  /** Join 仍未匹配的 fixture：压缩子执行尚未产出终态，owner 的 claim 被唤醒一次。 */
  private static Fixture pendingFixture(CompactionTrigger trigger) {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    store.setNow(NOW);
    Long childThreadId = id(5_000L);
    Long joinId = id(5_001L);
    Long ownerThreadId = store.transaction(tx -> seedOwner(tx, trigger, childThreadId, joinId));
    store.transaction(
        tx -> {
          seedPendingChild(tx, childThreadId, joinId, ownerThreadId);
          return null;
        });
    return claimOwner(store, ownerThreadId, joinId);
  }

  private static Fixture claimOwner(InMemoryHarnessStore store, Long ownerThreadId, Long joinId) {
    store.transaction(
        tx -> {
          tx.threads().lock(ownerThreadId).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, ownerThreadId));
          return null;
        });
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    assertEquals(ownerThreadId, claim.target().id());
    return new Fixture(store, ownerThreadId, joinId, claim);
  }

  /** 一个已关闭 INPUT turn 之后打开 COMPACTION turn；压缩子执行的 Join 身份在 TURN_START 上冻结。 */
  private static Long seedOwner(
      HarnessStore.Transaction tx, CompactionTrigger trigger, Long childThreadId, Long joinId) {
    return seedOwner(tx, trigger, childThreadId, joinId, null);
  }

  private static Long seedOwner(
      HarnessStore.Transaction tx,
      CompactionTrigger trigger,
      Long childThreadId,
      Long joinId,
      Long parentThreadId) {
    Long sessionId = tx.nextId();
    Long rootEntryId = tx.nextId();
    Long turnStartId = tx.nextId();
    Long ownerThreadId = tx.nextId();
    tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
    tx.entries().insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), NOW));
    tx.entries()
        .insert(new Entry(turnStartId, sessionId, rootEntryId, turnStart(ownerThreadId), NOW));
    ThreadState owner =
        new ThreadState(
            ownerThreadId,
            sessionId,
            parentThreadId,
            turnStartId,
            parentThreadId == null ? HASH : null,
            "main",
            parentThreadId == null ? ownerThreadId : parentThreadId,
            null,
            parentThreadId == null ? ThreadKind.USER : ThreadKind.SUBAGENT,
            null,
            ThreadExecutionControl.RUNNABLE,
            parentThreadId == null ? 0L : 1L,
            parentThreadId == null ? 1L : 2L,
            0L,
            NOW,
            NOW);
    tx.threads().insert(owner);
    Long userEntryId = tx.nextId();
    tx.entries()
        .insert(new Entry(userEntryId, sessionId, turnStartId, userMessage("start the task"), NOW));
    Long answerEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                answerEntryId, sessionId, userEntryId, assistantMessage("task answered"), NOW));
    Long turnEndId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                turnEndId,
                sessionId,
                answerEntryId,
                new TurnEndPayload(turnStartId, TurnEndOutcome.COMPLETED, false, null),
                NOW));
    ThreadState afterTurn = owner.advanceHead(turnEndId, NOW);
    tx.threads().update(afterTurn);
    Long compactionStartId = tx.nextId();
    CompactionStart compaction =
        new CompactionStart(CompactionMode.SUMMARY, trigger, rootEntryId, childThreadId, joinId);
    tx.entries()
        .insert(
            new Entry(
                compactionStartId,
                sessionId,
                turnEndId,
                new CompactionStartPayload(compaction, SETTINGS, ownerThreadId, null),
                NOW));
    tx.threads().update(afterTurn.advanceHead(compactionStartId, NOW));
    return ownerThreadId;
  }

  /** 压缩子执行：一条已应用的源命令与一个已匹配的 SETTLE_OWNER_TURN Join。 */
  private static void seedChild(
      HarnessStore.Transaction tx,
      Long childThreadId,
      Long joinId,
      Long ownerThreadId,
      ChildTerminal terminal,
      int childMaxOutputTokens) {
    Long sessionId = tx.nextId();
    Long rootEntryId = tx.nextId();
    tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
    tx.entries().insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), NOW));
    Long previousStart = tx.nextId();
    Long previousInput = tx.nextId();
    Long previousAnswer = tx.nextId();
    Long previousEnd = tx.nextId();
    tx.entries()
        .insert(new Entry(previousStart, sessionId, rootEntryId, turnStart(childThreadId), NOW));
    tx.entries()
        .insert(new Entry(previousInput, sessionId, previousStart, userMessage("prepare"), NOW));
    tx.entries()
        .insert(
            new Entry(previousAnswer, sessionId, previousInput, assistantMessage("draft"), NOW));
    tx.entries()
        .insert(
            new Entry(
                previousEnd,
                sessionId,
                previousAnswer,
                new TurnEndPayload(previousStart, TurnEndOutcome.COMPLETED, false, null),
                NOW));
    Long turnStartId = tx.nextId();
    tx.entries()
        .insert(new Entry(turnStartId, sessionId, previousEnd, turnStart(childThreadId), NOW));
    Long userEntryId = tx.nextId();
    tx.entries()
        .insert(new Entry(userEntryId, sessionId, turnStartId, userMessage("compact"), NOW));
    Long resultEntryId = tx.nextId();
    Long finalAnswerEntryId;
    switch (terminal) {
      case COMPLETED, NO_ANSWER -> {
        MessagePayload answer = assistantMessage(SUMMARY, SUMMARY_METADATA);
        tx.entries().insert(new Entry(resultEntryId, sessionId, userEntryId, answer, NOW));
        finalAnswerEntryId = terminal == ChildTerminal.COMPLETED ? resultEntryId : null;
      }
      case FAILED -> {
        tx.entries()
            .insert(
                new Entry(
                    resultEntryId,
                    sessionId,
                    userEntryId,
                    assistantError("CHILD_FAILED", "compaction model failed"),
                    NOW));
        finalAnswerEntryId = null;
      }
      default -> {
        tx.entries()
            .insert(
                new Entry(
                    resultEntryId,
                    sessionId,
                    userEntryId,
                    assistantError(AssistantError.CANCELLED_CODE, "compaction child stopped"),
                    NOW));
        finalAnswerEntryId = null;
      }
    }
    Long turnEndId = tx.nextId();
    TurnEndPayload end =
        switch (terminal) {
          case COMPLETED, NO_ANSWER -> new TurnEndPayload(
              turnStartId, TurnEndOutcome.COMPLETED, false, null);
          case FAILED -> new TurnEndPayload(
              turnStartId, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED);
          case CANCELLED -> new TurnEndPayload(
              turnStartId, TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP);
        };
    tx.entries().insert(new Entry(turnEndId, sessionId, resultEntryId, end, NOW));
    ThreadState child =
        new ThreadState(
            childThreadId,
            sessionId,
            ownerThreadId,
            turnEndId,
            null,
            "compaction-child",
            tx.threads().find(ownerThreadId).orElseThrow().rootThreadId(),
            null,
            ThreadKind.COMPACTION,
            childMaxOutputTokens,
            ThreadExecutionControl.RUNNABLE,
            1L,
            2L,
            0L,
            NOW,
            NOW);
    tx.threads().insert(child);
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(AgentMessage.user("compact this conversation"));
    ThreadCommand source = queuedSource(childThreadId, payload);
    tx.commands().insert(List.of(source));
    tx.commands().update(List.of(source.markApplied(turnStartId)));
    ThreadJoin join = ownerJoin(joinId, ownerThreadId, childThreadId);
    tx.joins().insert(join);
    tx.joins().update(join.match(turnEndId, finalAnswerEntryId, NOW));
  }

  /** 尚未产出终态的子执行：只有已排队的源命令与未匹配的 SETTLE_OWNER_TURN Join。 */
  private static void seedPendingChild(
      HarnessStore.Transaction tx, Long childThreadId, Long joinId, Long ownerThreadId) {
    Long sessionId = tx.nextId();
    Long rootEntryId = tx.nextId();
    tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
    tx.entries().insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), NOW));
    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(AgentMessage.user("compact this conversation"));
    ThreadState idle =
        new ThreadState(
            childThreadId,
            sessionId,
            ownerThreadId,
            rootEntryId,
            null,
            "compaction-child",
            tx.threads().find(ownerThreadId).orElseThrow().rootThreadId(),
            null,
            ThreadKind.COMPACTION,
            100,
            ThreadExecutionControl.RUNNABLE,
            0L,
            2L,
            0L,
            NOW,
            NOW);
    tx.threads().insert(idle);
    tx.commands().insert(List.of(queuedSource(childThreadId, payload)));
    tx.joins().insert(ownerJoin(joinId, ownerThreadId, childThreadId));
  }

  private static ThreadCommand queuedSource(Long childThreadId, UserMessageCommandPayload payload) {
    return new ThreadCommand(
        childThreadId,
        1L,
        payload,
        key(5_003L),
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        null,
        null,
        null,
        NOW);
  }

  private static ThreadJoin ownerJoin(Long joinId, Long ownerThreadId, Long childThreadId) {
    return new ThreadJoin(
        joinId,
        ownerThreadId,
        childThreadId,
        1L,
        null,
        null,
        null,
        NOW,
        NOW,
        JoinDelivery.SETTLE_OWNER_TURN,
        "Agent task",
        null);
  }

  private static TurnStartPayload turnStart(Long ownerThreadId) {
    return new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, ownerThreadId, null);
  }

  private static MessagePayload userMessage(String text) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))), null, null);
  }

  private static MessagePayload assistantMessage(String text) {
    return assistantMessage(
        text,
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)));
  }

  private static MessagePayload assistantMessage(String text, AssistantMessageMetadata metadata) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text))),
        metadata,
        null);
  }

  private static AssistantErrorPayload assistantError(String code, String message) {
    return new AssistantErrorPayload(new AssistantError(code, message), null);
  }
}
