package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedContinuationChain;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedQueuedCommand;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedThreadWork;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.targetReceipt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextClassifier;
import fun.fengwk.kkstudio.harness.spi.driver.NoDriverState;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Stop 在 CONTINUATION_DUE 上：只追加一条非模型 STOP 控制 Entry 终止续写义务，不伪造 TURN_START/TURN_END， 无
 * ModelInvocation、不应用 queued config、取消排队 Command，并保留冻结的 YOLO 策略与精确重放。
 */
class HarnessRuntimeStopContinuationTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
  }

  @Test
  void stopWithEarlierClockPreservesThreadUpdateTime() {
    var chain = seedContinuationChain(store, true);
    ThreadState thread = store.transaction(tx -> tx.threads().find(chain.threadId()).orElseThrow());
    ThreadState stopped =
        StopTurnWrites.advanceStopped(thread, TestIds.id(700), thread.updatedAt().minusMillis(1));
    assertEquals(thread.updatedAt(), stopped.updatedAt());
    assertEquals(thread.version() + 1, stopped.version());
    assertTrue(stopped.executionControl().isStopped());
  }

  @Test
  void continuationStopAppendsSingleControlBoundaryAndCancelsQueuedCommands() {
    HarnessRuntimeTestSupport.ContinuationBaseline chain = seedContinuationChain(store, true);
    // chain.threadId 是 owner-aware 分类器下该 CONTINUATION obligation 的唯一 owner；直接在其上冻结 YOLO。
    Long threadId = chain.threadId();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads().update(thread.setRootYolo(threadId, T5));
          return null;
        });
    // 排队的用户消息不会被 CONTINUATION 消费；Stop 必须取消它而不是留待后续输入。
    seedQueuedCommand(
        store,
        threadId,
        1L,
        new UserMessageCommandPayload(AgentMessage.user("cancelled while continuing")),
        TestIds.key(1));
    seedThreadWork(store, threadId);

    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(threadId, TestIds.key(1), 2)));
    assertStopped(result);
    assertEquals(1, targetReceipt(result).cancelledCommandCount());
    assertEquals(3L, result.thread().version());
    assertTrue(result.thread().yoloEnabled());

    ThreadState stored = store.transaction(tx -> tx.threads().lock(threadId).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(6, path.entries().size());
    Entry boundary = path.head();
    assertEquals(chain.turnEndEntryId(), boundary.parentEntryId());
    StopPayload stop = (StopPayload) boundary.payload();
    assertEquals(TurnEndReason.USER_STOP, stop.reason());
    assertEquals(boundary, path.headIgnoringTrailingControlEntries());
    assertTrue(path.openTurn().isEmpty());
    assertEquals(boundary.id(), targetReceipt(result).stopBoundaryEntryId());
    assertEquals(boundary.id(), stored.headEntryId());
    assertEquals(
        1, path.entries().stream().filter(e -> e.payload() instanceof TurnStartPayload).count());
    assertEquals(
        1, path.entries().stream().filter(e -> e.payload() instanceof TurnEndPayload).count());

    ThreadCommand command =
        store.transaction(
            tx -> tx.commands().findByIdempotencyKey(threadId, TestIds.key(1)).orElseThrow());
    assertEquals(ThreadCommandState.CANCELLED, command.state());
    assertNull(command.appliedEntryId());
    assertFalse(
        store
            .transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, threadId)))
            .isPresent());
  }

  @Test
  void continuationStopWithoutCommandsStillClosesTheObligation() {
    HarnessRuntimeTestSupport.ContinuationBaseline chain = seedContinuationChain(store, true);
    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(chain.threadId(), TestIds.key(1), 1)));
    assertStopped(result);
    assertEquals(0, targetReceipt(result).cancelledCommandCount());
    ThreadState stored = store.transaction(tx -> tx.threads().lock(chain.threadId()).orElseThrow());
    assertEquals(2L, stored.version());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(6, path.entries().size());
    assertTrue(path.head().payload() instanceof StopPayload);
    assertEquals(path.head(), path.headIgnoringTrailingControlEntries());
    EntryPathMetrics metrics =
        store.transaction(tx -> tx.entries().loadPathMetrics(stored.headEntryId()));
    assertEquals(new EntryPathMetrics(1, 0), metrics);
    var context =
        new ThreadContextClassifier()
            .classify(stored, EntryCurrentState.from(path), NoDriverState.INSTANCE, List.of());
    assertTrue(
        context instanceof ThreadContext.IdleOrHistorical,
        "STOP boundary must terminate continuation obligation");
  }

  @Test
  void stopClosesOwnedHistoryPhaseGapWithExactCompactionBarrier() {
    // HISTORY 成功后的 continueModel obligation 必须可被 Stop durable 关闭，不能只依赖删除 THREAD Work。
    Long[] ids =
        store.transaction(
            tx -> {
              Long sessionId = tx.nextId();
              Long rootId = tx.nextId();
              Long inputStartId = tx.nextId();
              Long userId = tx.nextId();
              Long assistantId = tx.nextId();
              Long inputEndId = tx.nextId();
              Long historyStartId = tx.nextId();
              Long historyResultId = tx.nextId();
              Long historyEndId = tx.nextId();
              Long threadId = tx.nextId();
              tx.sessions().insert(HarnessRuntimeTestSupport.session(sessionId));
              tx.entries().insert(HarnessRuntimeTestSupport.rootEntry(rootId, sessionId));
              tx.entries()
                  .insert(
                      HarnessRuntimeTestSupport.turnStartEntry(
                          inputStartId, sessionId, rootId, T5, threadId));
              tx.entries()
                  .insert(
                      HarnessRuntimeTestSupport.userMessageEntry(
                          userId, sessionId, inputStartId, T5));
              tx.entries()
                  .insert(
                      HarnessRuntimeTestSupport.assistantEntry(assistantId, sessionId, userId, T5));
              tx.entries()
                  .insert(
                      new Entry(
                          inputEndId,
                          sessionId,
                          assistantId,
                          new TurnEndPayload(inputStartId, TurnEndOutcome.COMPLETED, false, null),
                          T5));
              CompactionStart compaction =
                  CompactionStart.pending(CompactionTrigger.THRESHOLD, assistantId);
              tx.entries()
                  .insert(
                      new Entry(
                          historyStartId,
                          sessionId,
                          inputEndId,
                          new CompactionStartPayload(
                              compaction,
                              settings(),
                              threadId,
                              TurnControlCommands.identity(
                                  inputStartId, threadId, rootId, settings())),
                          T5));
              tx.entries()
                  .insert(
                      new Entry(
                          historyResultId,
                          sessionId,
                          historyStartId,
                          new CompactionPayload("history summary", null),
                          T5));
              tx.entries()
                  .insert(
                      new Entry(
                          historyEndId,
                          sessionId,
                          historyResultId,
                          new CompactionEndPayload(
                              historyStartId, TurnEndOutcome.COMPLETED, true, null),
                          T5));
              tx.threads()
                  .insert(HarnessRuntimeTestSupport.thread(threadId, sessionId, historyEndId));
              return new Long[] {threadId, historyEndId, historyResultId, assistantId, userId};
            });

    UUID stopRequestId = TestIds.key(99);
    StopResult first =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(ids[0], stopRequestId, 0)));
    assertStopped(first);
    ThreadState stored = store.transaction(tx -> tx.threads().lock(ids[0]).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(9, path.entries().size());
    StopPayload stopBoundary = (StopPayload) path.head().payload();
    assertEquals(TurnEndReason.USER_STOP, stopBoundary.reason());
    assertEquals(ids[1], path.head().parentEntryId());
    assertEquals(path.head().id(), targetReceipt(first).stopBoundaryEntryId());
    assertEquals(
        1, path.entries().stream().filter(e -> e.payload() instanceof TurnStartPayload).count());

    StopResult replay =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(ids[0], stopRequestId, 0)));
    assertTrue(replay.replayed());
    assertEquals(
        targetReceipt(first).stopBoundaryEntryId(), targetReceipt(replay).stopBoundaryEntryId());
  }
}
