package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** 经 {@link HarnessRuntime#stopTurn} 验证未关闭回合的 Stop 收尾形状与重载结果。 */
class HarnessRuntimeStopOpenTurnTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime =
        HarnessRuntimeTestSupport.runtime(
            store, Clock.fixed(HarnessRuntimeTestSupport.T5, ZoneOffset.UTC));
  }

  @Test
  void nativeCompactionResultOpenTurnStopsByReusingResultAndReloads() {
    // 原生压缩结果已在回合内、TURN_END 未写：Stop 复用该结果只补 STOPPED TURN_END，不追加第二个结果。
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    UUID stopRequestId = UUID.randomUUID();
    Long turnStartId =
        store.transaction(
            tx -> {
              ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
              TurnIdentity identity =
                  TurnControlCommands.identity(
                      tx.nextId(),
                      baseline.threadId(),
                      baseline.rootEntryId(),
                      HarnessRuntimeTestSupport.settings());
              Long startId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          startId,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          new CompactionStartPayload(
                              CompactionStart.nativeRequest(),
                              HarnessRuntimeTestSupport.settings(),
                              baseline.threadId(),
                              identity),
                          HarnessRuntimeTestSupport.T5));
              Long nativeId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          nativeId,
                          baseline.sessionId(),
                          startId,
                          new NativeCompactionPayload("manual", 100L, 50L, null, 5L),
                          HarnessRuntimeTestSupport.T5));
              tx.threads().update(thread.advanceHead(nativeId, HarnessRuntimeTestSupport.T5));
              return startId;
            });

    StopResult result = stop(baseline.threadId(), stopRequestId);

    ThreadState stored =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(ThreadExecutionControl.STOPPED, result.thread().executionControl());
    assertTrue(path.openTurnStart().isEmpty());
    assertEquals(0, countPayloads(path, TurnStartPayload.class));
    long results =
        path.entries().stream()
            .filter(
                e ->
                    e.payload() instanceof NativeCompactionPayload
                        || e.payload() instanceof AssistantErrorPayload
                        || e.payload() instanceof MessagePayload message
                            && message.message().role() == AgentMessageRole.ASSISTANT)
            .count();
    assertEquals(1, results);
    assertTrue(path.openCompactionStart().isEmpty());
    assertInstanceOf(StopPayload.class, path.head().payload());
    CompactionEndPayload end =
        assertInstanceOf(
            CompactionEndPayload.class, path.entries().get(path.entries().size() - 2).payload());
    assertEquals(turnStartId, end.compactionStartEntryId());
    assertEquals(TurnEndOutcome.STOPPED, end.outcome());
    assertEquals(TurnEndReason.USER_STOP, end.reason());
    assertEquals(
        path.head().id(), HarnessRuntimeTestSupport.targetReceipt(result).stopBoundaryEntryId());
  }

  @Test
  void notificationOnlyInputOpenTurnStopsWithCancelBarrierNotHistoryCut() {
    // 回合间通知被随后的 INPUT 回合接纳、回合内无 USER 消息：Stop 在该回合内补取消屏障，不 history cut 也不另起 STOP 回合。
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    UUID stopRequestId = UUID.randomUUID();
    Long turnStartId =
        store.transaction(
            tx -> {
              ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
              Long notificationId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          notificationId,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          new NotificationPayload(
                              TestIds.key(tx.nextId()),
                              NotificationKind.JOB_WAIT_REMINDER,
                              baseline.threadId(),
                              null,
                              new JobWaitReminder(
                                  1,
                                  List.of(
                                      new JobWaitReminder.Item(
                                          "job", JobKind.SHELL, 10, "Shell job")))),
                          HarnessRuntimeTestSupport.T5));
              TurnIdentity identity =
                  TurnControlCommands.identity(
                      tx.nextId(),
                      baseline.threadId(),
                      notificationId,
                      HarnessRuntimeTestSupport.settings());
              Long startId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          startId,
                          baseline.sessionId(),
                          notificationId,
                          new TurnStartPayload(
                              TurnStartReason.INPUT,
                              HarnessRuntimeTestSupport.settings(),
                              baseline.threadId(),
                              identity),
                          HarnessRuntimeTestSupport.T5));
              tx.threads().update(thread.advanceHead(startId, HarnessRuntimeTestSupport.T5));
              return startId;
            });

    stop(baseline.threadId(), stopRequestId);

    ThreadState stored =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(stored.headEntryId()));
    assertEquals(ThreadExecutionControl.STOPPED, stored.executionControl());
    assertTrue(path.openTurnStart().isEmpty());
    assertEquals(1, countPayloads(path, TurnStartPayload.class));
    assertEquals(1, countPayloads(path, TurnEndPayload.class));
    Entry barrierEntry = path.entries().get(path.entries().size() - 2);
    AssistantErrorPayload barrier =
        assertInstanceOf(AssistantErrorPayload.class, barrierEntry.payload());
    assertEquals(AssistantError.CANCELLED_CODE, barrier.error().code());
    assertEquals(turnStartId, barrierEntry.parentEntryId());
    TurnEndPayload end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(turnStartId, end.turnStartEntryId());
    assertEquals(TurnEndOutcome.STOPPED, end.outcome());
    assertEquals(TurnEndReason.USER_STOP, end.reason());
    assertEquals(barrierEntry.id(), path.head().parentEntryId());
  }

  private StopResult stop(Long threadId, UUID stopRequestId) {
    long version = store.transaction(tx -> tx.threads().find(threadId).orElseThrow().version());
    return runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(threadId, stopRequestId, version)));
  }

  private static long countPayloads(EntryPath path, Class<?> type) {
    return path.entries().stream().filter(e -> type.isInstance(e.payload())).count();
  }
}
