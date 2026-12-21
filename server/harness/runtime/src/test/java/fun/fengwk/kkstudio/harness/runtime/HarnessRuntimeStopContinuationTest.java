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
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Stop 在 CONTINUATION_DUE 上：恰好三条 Entry（TURN_START(CONTINUATION, baseSettings)、
 * ASSISTANT_ERROR(CANCELLED)、带复合 key 的 STOPPED TURN_END），无 ModelInvocation， 不应用 queued config，所有
 * Command 被取消，且冻结的 YOLO 策略被保留。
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
  void continuationStopAppendsExactlyThreeEntriesWithBaseSettingsAndCancelsConfigCommands() {
    HarnessRuntimeTestSupport.ContinuationBaseline chain = seedContinuationChain(store, true);
    // chain.threadId 是 owner-aware 分类器下该 CONTINUATION obligation 的唯一 owner；直接在其上冻结 YOLO。
    UUID threadId = chain.threadId();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads().update(thread.setRootYolo(threadId, T5));
          return null;
        });
    // 配置 Command 本会被 CONTINUATION 计划应用进 TURN_START settings；Stop 必须取消它而不是应用。
    seedQueuedCommand(
        store,
        threadId,
        1L,
        new SetExecutionCommandPayload(new ExecutionSelection("fake", "{}")),
        TestIds.id(1));
    seedThreadWork(store, threadId);

    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(threadId, TestIds.id(1), 2)));
    assertStopped(result);
    assertEquals(1, targetReceipt(result).cancelledCommandCount());
    assertEquals(3L, result.thread().version());
    assertTrue(result.thread().yoloEnabled());

    ThreadState stored = store.transaction(tx -> tx.threads().lock(threadId).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(8, path.entries().size());
    Entry turnStart = path.entries().get(5);
    Entry barrier = path.entries().get(6);
    Entry turnEnd = path.entries().get(7);
    assertTrue(turnStart.payload() instanceof TurnStartPayload);
    TurnStartPayload startPayload = (TurnStartPayload) turnStart.payload();
    assertEquals(TurnStartReason.CONTINUATION, startPayload.reason());
    // baseSettings 原样进入新的 TURN_START：queued config 未被应用。
    assertEquals(settings(), startPayload.settings());
    assertEquals(chain.turnEndEntryId(), turnStart.parentEntryId());
    assertTrue(barrier.payload() instanceof AssistantErrorPayload);
    AssistantError barrierError = ((AssistantErrorPayload) barrier.payload()).error();
    assertEquals("CANCELLED", barrierError.code());
    assertEquals(turnStart.id(), barrier.parentEntryId());
    assertTrue(turnEnd.payload() instanceof TurnEndPayload);
    TurnEndPayload endPayload = (TurnEndPayload) turnEnd.payload();
    assertEquals(TurnEndOutcome.STOPPED, endPayload.outcome());
    assertEquals(TurnEndReason.USER_STOP, endPayload.reason());
    assertEquals(TestIds.id(1), endPayload.closeRequestId());
    assertEquals(turnStart.id(), endPayload.turnStartEntryId());
    assertEquals(barrier.id(), turnEnd.parentEntryId());
    assertEquals(turnEnd.id(), stored.headEntryId());

    ThreadCommand command =
        store.transaction(
            tx -> tx.commands().findByIdempotencyKey(threadId, TestIds.id(1)).orElseThrow());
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
            TurnControlCommands.stop(runtime, new StopCommand(chain.threadId(), TestIds.id(1), 1)));
    assertStopped(result);
    assertEquals(0, targetReceipt(result).cancelledCommandCount());
    ThreadState stored = store.transaction(tx -> tx.threads().lock(chain.threadId()).orElseThrow());
    assertEquals(2L, stored.version());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(8, path.entries().size());
  }

  @Test
  void stopClosesOwnedHistoryPhaseGapWithExactCompactionBarrier() {
    // HISTORY 成功后的 continueModel obligation 必须可被 Stop durable 关闭，不能只依赖删除 THREAD Work。
    UUID[] ids =
        store.transaction(
            tx -> {
              UUID sessionId = tx.nextId();
              UUID rootId = tx.nextId();
              UUID inputStartId = tx.nextId();
              UUID userId = tx.nextId();
              UUID assistantId = tx.nextId();
              UUID inputEndId = tx.nextId();
              UUID historyStartId = tx.nextId();
              UUID historyResultId = tx.nextId();
              UUID historyEndId = tx.nextId();
              UUID threadId = tx.nextId();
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
                          new TurnEndPayload(
                              inputStartId, TurnEndOutcome.COMPLETED, false, null, null),
                          T5));
              CompactionStart compaction =
                  CompactionStart.pending(CompactionTrigger.THRESHOLD, assistantId);
              tx.entries()
                  .insert(
                      new Entry(
                          historyStartId,
                          sessionId,
                          inputEndId,
                          new TurnStartPayload(
                              TurnStartReason.COMPACTION,
                              settings(),
                              threadId,
                              100_000,
                              16_384,
                              compaction,
                              null,
                              null,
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
                          new TurnEndPayload(
                              historyStartId, TurnEndOutcome.COMPLETED, true, null, null),
                          T5));
              tx.threads()
                  .insert(HarnessRuntimeTestSupport.thread(threadId, sessionId, historyEndId));
              return new UUID[] {threadId, historyEndId, historyResultId, assistantId, userId};
            });

    UUID stopRequestId = TestIds.id(99);
    StopResult first =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(ids[0], stopRequestId, 0)));
    assertStopped(first);
    ThreadState stored = store.transaction(tx -> tx.threads().lock(ids[0]).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(11, path.entries().size());
    TurnStartPayload barrierStart = (TurnStartPayload) path.entries().get(8).payload();
    assertEquals(TurnStartReason.CONTINUATION, barrierStart.reason());
    assertNull(barrierStart.compaction());
    TurnEndPayload barrierEnd = (TurnEndPayload) path.head().payload();
    assertEquals(TurnEndOutcome.STOPPED, barrierEnd.outcome());
    assertEquals(stopRequestId, barrierEnd.closeRequestId());

    StopResult replay =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(ids[0], stopRequestId, 0)));
    assertTrue(replay.replayed());
    assertEquals(
        targetReceipt(first).stoppedTurnEndEntryId(),
        targetReceipt(replay).stoppedTurnEndEntryId());
  }
}
