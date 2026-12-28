package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T2;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.assertReplayed;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.assistantEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.modelInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModelFreeToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedModelWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedQueuedCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.session;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.targetReceipt;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.thread;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Stop 幂等性：durable key 是「由被关闭 TURN_START 的 ownerThreadId 界定的 closeRequestId」，在 Thread 锁内做 Session 级
 * 查找并先于 version 检查严格决定 replay；另一 Thread 的相同 raw id 被忽略而非冲突；同 owner 的非 Stop 关闭或重复 key 必须失败； 未创建 Turn
 * 的 queued 取消以 (threadId, stopRequestId) 作幂等键。
 */
class HarnessRuntimeStopReplayTest {

  private InMemoryBuiltinHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryBuiltinHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
  }

  @Test
  void firstStopThenReplayReturnsTheOriginalStoppedTurnEnd() {
    HarnessRuntimeTestSupport.ModelBaseline baseline =
        seedModel(store, ModelInvocationStatus.RUNNING);
    seedThreadWork(store, baseline.threadId());
    seedModelWork(store, baseline.modelId());
    StopResult first =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.id(1), 0)));
    assertStopped(first);
    UUID turnEndId = targetReceipt(first).stopBoundaryEntryId();

    // 重放先于 version 检查：即使 expectedVersion 已过期也返回 replayed，且不取消任何 Command。
    StopResult replay =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.id(1), 0)));
    assertReplayed(replay);
    assertEquals(turnEndId, targetReceipt(replay).stopBoundaryEntryId());
    assertEquals(0, targetReceipt(replay).cancelledCommandCount());
    assertEquals(first.thread().version(), replay.thread().version());
    assertEquals(first.thread().headEntryId(), replay.thread().headEntryId());
  }

  /** 祖先已被 Stop 的 TURN_END 在 head 推进到新活跃 Turn 后仍精确 replay，且零 mutation。 */
  @Test
  void replayOnAncestorStoppedEndLeavesTheNewActiveTurnUntouched() {
    UUID sessionId = TestIds.id(21);
    UUID rootId = TestIds.id(31);
    UUID turnStart1 = TestIds.id(41);
    UUID user1 = TestIds.id(51);
    UUID assistant1 = TestIds.id(61);
    UUID turnEnd1 = TestIds.id(71);
    UUID turnStart2 = TestIds.id(42);
    UUID user2 = TestIds.id(52);
    UUID threadId = TestIds.id(11);
    UUID modelId = TestIds.id(81);
    UUID key = TestIds.id(1);
    inTransaction(
        store,
        tx -> {
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootId, sessionId));
          tx.entries().insert(turnStartEntry(turnStart1, sessionId, rootId, T1, threadId));
          tx.entries().insert(userMessageEntry(user1, sessionId, turnStart1, T1));
          tx.entries().insert(assistantEntry(assistant1, sessionId, user1, T1));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      assistant1,
                      new TurnEndPayload(
                          turnStart1, TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP),
                      T1));
          tx.entries().insert(turnStartEntry(turnStart2, sessionId, turnEnd1, T1, threadId));
          tx.entries().insert(userMessageEntry(user2, sessionId, turnStart2, T1));
          // 新活跃 open Turn：head 停在 user2，Model 以 head（turned 2）为基础在跑。
          tx.threads().insert(thread(threadId, sessionId, user2));
          ModelInvocation model = modelInvocation(modelId, threadId, turnStart2, user2, T1);
          builtin(store, tx).insertModelInvocation(model);
          builtin(store, tx).updateModelInvocation(model.markRunning(T2));
        });
    // 该 STOP 边界已持久保存回执：replay 完全由 (threadId, stopRequestId) 回执驱动，不读当前 head。
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.stops()
              .insertReceipts(
                  threadId,
                  key,
                  List.of(
                      new StoppedThreadReceipt(
                          threadId,
                          key,
                          turnEnd1,
                          0,
                          List.of(),
                          JobCancelReason.USER,
                          threadId,
                          turnStart1)));
          return null;
        });
    seedThreadWork(store, threadId);
    seedModelWork(store, modelId);

    // replay 先于 version CAS：即使 expectedVersion 已过期，也返回原 STOPPED TURN_END 且零 mutation。
    StopResult replay =
        runtime.stopTurn(new TurnStopCommand(threadId, threadId, turnStart1, key, 9));
    assertReplayed(replay);
    assertEquals(turnEnd1, targetReceipt(replay).stopBoundaryEntryId());
    ThreadState thread = store.transaction(tx -> tx.threads().lock(threadId).orElseThrow());
    assertEquals(user2, thread.headEntryId());
    assertEquals(0L, thread.version());
    ModelInvocation model =
        store.transaction(tx -> builtin(store, tx).findModelInvocation(modelId).orElseThrow());
    assertEquals(ModelInvocationStatus.RUNNING, model.status());
    assertTrue(
        Boolean.TRUE.equals(
            store.transaction(
                tx ->
                    tx.work().find(new WorkTarget(WorkTargetType.THREAD, threadId)).isPresent())));
    assertTrue(
        Boolean.TRUE.equals(
            store.transaction(
                tx -> tx.work().find(new WorkTarget(BuiltinWorkType.MODEL, modelId)).isPresent())));
  }

  /** 同一 raw id 归 owner Thread；共享同一 CONTINUATION 历史的 foreign Thread 的 Stop 被忽略而非冲突/stale。 */
  @Test
  void sameRawIdStopsTwoActorOwnedTurnsIndependently() {
    HarnessRuntimeTestSupport.ModelBaseline chain = seedModel(store, ModelInvocationStatus.READY);
    UUID sibling = seedModel(store, ModelInvocationStatus.READY).threadId();
    StopResult owner =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(chain.threadId(), TestIds.id(1), 0)));
    assertStopped(owner);

    // sibling 的上下文是 foreign CONTINUATION → IDLE_OR_HISTORICAL：同一 raw id 不 replay、不冲突；这次 Stop 也不是
    // 空动作，它在 sibling 上写自己的 STOP barrier Turn（与 owner 的 TURN_END 互不相同）。
    StopResult siblingResult =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(sibling, TestIds.id(1), 0)));
    assertFalse(siblingResult.replayed());
    assertEquals(0, targetReceipt(siblingResult).cancelledCommandCount());
    assertEquals(1L, siblingResult.thread().version());
    assertEquals(
        targetReceipt(siblingResult).stopBoundaryEntryId(), siblingResult.thread().headEntryId());
    assertNotEquals(
        targetReceipt(owner).stopBoundaryEntryId(),
        targetReceipt(siblingResult).stopBoundaryEntryId());

    // owner 自己的 key 仍是精确重放（version 已过期也返回 REPLAYED）。
    StopResult ownerReplay =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(chain.threadId(), TestIds.id(1), 0)));
    assertReplayed(ownerReplay);
    assertEquals(
        targetReceipt(owner).stopBoundaryEntryId(),
        targetReceipt(ownerReplay).stopBoundaryEntryId());
  }

  /**
   * live Stop 首次同时取消 queued commands 后，transport 丢失时同一 stopRequestId 的重试必须以同一 cancelledCommandCount
   * 与同一 sequence-ordered cancelledUserMessages 返回（幂等重试不丢失取消事实）。
   */
  @Test
  void liveStopReplayReturnsSameCancellationFactsWhenTransportLost() {
    HarnessRuntimeTestSupport.ModelBaseline baseline =
        seedModel(store, ModelInvocationStatus.RUNNING);
    seedQueuedCommand(
        store, baseline.threadId(), 1L, userMessagePayload("please stop"), TestIds.id(1));
    seedThreadWork(store, baseline.threadId());
    seedModelWork(store, baseline.modelId());

    StopResult first =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.id(9), 0)));
    assertStopped(first);
    assertNotNull(targetReceipt(first).stopBoundaryEntryId());
    assertEquals(1, targetReceipt(first).cancelledCommandCount());
    assertEquals(1, targetReceipt(first).cancelledInputs().size());

    // transport 丢失：同一 stopRequestId 重试（replay 先于 version CAS，expectedVersion 过期也无碍）。
    StopResult replay =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.id(9), 0)));
    assertReplayed(replay);
    assertEquals(
        targetReceipt(first).stopBoundaryEntryId(), targetReceipt(replay).stopBoundaryEntryId());
    assertEquals(
        targetReceipt(first).cancelledCommandCount(),
        targetReceipt(replay).cancelledCommandCount());
    assertEquals(targetReceipt(first).cancelledInputs(), targetReceipt(replay).cancelledInputs());
    // replay 不写任何新 marker：version 与 head 保持首次 Stop 后的终态。
    ThreadState thread =
        store.transaction(tx -> tx.threads().lock(baseline.threadId()).orElseThrow());
    assertEquals(replay.thread().version(), thread.version());
    assertEquals(targetReceipt(replay).stopBoundaryEntryId(), thread.headEntryId());
    // 取消行仍以该 stopRequestId 持久化（queued-only 维度与 live receipt 一致）。
    assertEquals(
        1,
        store
            .transaction(
                tx -> tx.commands().loadCancelledByRequest(baseline.threadId(), TestIds.id(9)))
            .size());
  }

  /**
   * 历史中的 closeRequestId 不参与 Stop replay：Stop 只按 (threadId, stopRequestId) 的持久回执判定。非 STOPPED 的
   * TURN_END 即使携带相同 raw id 也不构成冲突，新 Stop 正常写入边界并可在其后按 id 重放。
   */
  @Test
  void historyCloseRequestIdDoesNotBlockNewStop() {
    UUID threadId = TestIds.id(11);
    UUID sessionId = TestIds.id(21);
    UUID rootId = TestIds.id(31);
    UUID turnStartId = TestIds.id(41);
    UUID userId = TestIds.id(51);
    UUID assistantId = TestIds.id(61);
    UUID turnEndId = TestIds.id(71);
    inTransaction(
        store,
        tx -> {
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootId, sessionId));
          tx.entries().insert(turnStartEntry(turnStartId, sessionId, rootId, T1, threadId));
          tx.entries().insert(userMessageEntry(userId, sessionId, turnStartId, T1));
          tx.entries().insert(assistantEntry(assistantId, sessionId, userId, T1));
          tx.entries()
              .insert(
                  new Entry(
                      turnEndId,
                      sessionId,
                      assistantId,
                      new TurnEndPayload(
                          turnStartId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T1));
          tx.threads().insert(thread(threadId, sessionId, turnEndId));
        });

    var caller =
        TurnControlCommands.identity(
            turnStartId, threadId, turnEndId, HarnessRuntimeTestSupport.settings());
    runtime.submitTurn(
        new TurnCommand.Start(
            threadId,
            caller.actorId(),
            TestIds.id(2),
            turnEndId,
            null,
            AgentMessage.user("next turn"),
            caller.agent(),
            caller.placement(),
            caller.spaceId()),
        AcceptancePreflight.IDENTITY);

    var stopCommand =
        TurnControlCommands.stop(runtime, new StopCommand(threadId, TestIds.id(1), 1));
    StopResult first = runtime.stopTurn(stopCommand);
    assertStopped(first);
    assertEquals(TestIds.id(1), targetReceipt(first).stopRequestId());
    assertNotNull(targetReceipt(first).stopBoundaryEntryId());

    StopResult replay = runtime.stopTurn(stopCommand);
    assertReplayed(replay);
    assertEquals(
        targetReceipt(first).stopBoundaryEntryId(), targetReceipt(replay).stopBoundaryEntryId());
  }

  /** 回执身份 (threadId, stopRequestId) 不可重用：同键第二次写入被确定性拒绝。 */
  @Test
  void duplicateStopReceiptIdentityIsAnInvariantViolation() {
    UUID threadId = TestIds.id(12);
    UUID sessionId = TestIds.id(22);
    UUID rootId = TestIds.id(32);
    UUID stopRequestId = TestIds.id(1);
    inTransaction(
        store,
        tx -> {
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootId, sessionId));
          tx.threads().insert(thread(threadId, sessionId, rootId));
        });
    StoppedThreadReceipt receipt =
        new StoppedThreadReceipt(
            threadId, stopRequestId, null, 0, List.of(), JobCancelReason.USER, null, null);
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.stops().insertReceipts(threadId, stopRequestId, List.of(receipt));
          return null;
        });
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      tx.stops().insertReceipts(threadId, stopRequestId, List.of(receipt));
                      return null;
                    }));
    assertTrue(error.getMessage().contains("already exists"));
  }

  @Test
  void staleVersionInToolContextFailsWithoutMutatingSiblings() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedModelFreeToolBaseline(store);
    setWaitingApproval(store, baseline);
    // Approval 已把 version 推进到 2；带旧 version 的 Stop 重试必须整体拒绝。
    runtime.decideTurnToolApproval(
        TurnControlCommands.approval(
            runtime,
            new ToolApprovalCommand(
                baseline.threadId(),
                baseline.toolId(),
                ToolApprovalDecision.ALLOWED,
                TestIds.id(3),
                "tester",
                "approve")));
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    TurnControlCommands.stop(
                        runtime, new StopCommand(baseline.threadId(), TestIds.id(1), 1))));
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(HarnessConflictReason.STALE_VERSION.name(), error.reason());
    ToolInvocation tool = store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.READY, tool.status());
    assertEquals(
        2L,
        store.transaction(tx -> tx.threads().lock(baseline.threadId()).orElseThrow()).version());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, baseline.toolId())))
            .isPresent());
  }

  @Test
  void idleCommandRetryReplaysTheStopBarrierTurnAndCancellationFacts() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    seedQueuedCommand(store, baseline.threadId(), 1L, userMessagePayload("hi"), TestIds.id(1));
    seedThreadWork(store, baseline.threadId());
    var frozenInput =
        store.transaction(
            tx -> tx.commands().find(baseline.threadId(), 1L).orElseThrow().payload());
    var active = runtime.findActiveThreadTurn(baseline.threadId()).orElseThrow();
    StopResult first =
        runtime.stopTurn(
            new TurnStopCommand(
                baseline.threadId(), active.actorId(), active.turnId(), TestIds.id(1), 0));
    assertStopped(first);
    assertEquals(1, targetReceipt(first).cancelledCommandCount());
    assertEquals(
        List.of(new CancelledThreadInput(1L, TestIds.id(1), frozenInput)),
        targetReceipt(first).cancelledInputs());
    assertEquals(1L, first.thread().version());
    assertTrue(first.thread().headEntryId().equals(targetReceipt(first).stopBoundaryEntryId()));

    // 同一网络重试命中持久回执（纯 STOP 控制边界）：返回 replayed、同一边界与同一取消事实，不再第二次取消。
    StopResult replay =
        runtime.stopTurn(
            new TurnStopCommand(
                baseline.threadId(), active.actorId(), active.turnId(), TestIds.id(1), 0));
    assertReplayed(replay);
    assertEquals(
        targetReceipt(first).stopBoundaryEntryId(), targetReceipt(replay).stopBoundaryEntryId());
    assertEquals(1, targetReceipt(replay).cancelledCommandCount());
    assertEquals(targetReceipt(first).cancelledInputs(), targetReceipt(replay).cancelledInputs());
    assertEquals(1L, replay.thread().version());
  }

  /** 共享 open Turn 无通知时不写边界，重放保留取消事实且不重复写入。 */
  @Test
  void missingThreadIsNotFound() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    new TurnStopCommand(
                        TestIds.id(999), TestIds.id(111), TestIds.id(112), TestIds.id(1), 0)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("thread", error.resource());
    assertNotNull(error.getMessage());
  }

  @Test
  void pureStopReplayMatchesPersistedRootTargetPairNotHistoricalTurnA() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID threadId = baseline.threadId();
    UUID aTurnId = UUID.randomUUID();
    UUID bTurnId = UUID.randomUUID();
    TurnIdentity identityA =
        TurnControlCommands.identity(aTurnId, threadId, baseline.rootEntryId(), settings());
    TurnIdentity identityB =
        new TurnIdentity(
            bTurnId,
            UUID.randomUUID(),
            identityA.spaceId(),
            identityA.agent(),
            identityA.placement(),
            identityA.delegationPath(),
            baseline.rootEntryId(),
            0);

    // 历史已有 A 的闭合 TURN_START/TURN_END；随后排队启动 B 被纯停止。
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          UUID startA = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startA,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      new TurnStartPayload(
                          TurnStartReason.INPUT, settings(), threadId, null, identityA),
                      T5));
          UUID endA = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endA,
                      baseline.sessionId(),
                      startA,
                      new TurnEndPayload(
                          startA, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T5));
          tx.threads().update(thread.advanceHead(endA, T5));
          return null;
        });
    seedQueuedCommand(
        store,
        threadId,
        1L,
        new UserMessageCommandPayload(AgentMessage.user("start B"), identityB, null, null, null),
        UUID.randomUUID());

    UUID stopRequestId = TestIds.id(77);
    long version = runtime.findThreadState(threadId).orElseThrow().version();
    StopResult first =
        runtime.stopTurn(
            new TurnStopCommand(
                threadId, identityB.actorId(), identityB.turnId(), stopRequestId, version));
    assertFalse(first.replayed());
    StoppedThreadReceipt rootReceipt = targetReceipt(first);
    assertEquals(identityB.actorId(), rootReceipt.actorId());
    assertEquals(bTurnId, rootReceipt.controlId());

    // A 的 turnId（同 actor 或不同 actor）都不能重放 B 的 stopRequestId。
    DomainException errA =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    new TurnStopCommand(
                        threadId, identityA.actorId(), aTurnId, stopRequestId, 0L)));
    assertEquals(HarnessConflictReason.TURN_TARGET_INACTIVE.name(), errA.reason());
    DomainException errCrossPair =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    new TurnStopCommand(
                        threadId, identityB.actorId(), aTurnId, stopRequestId, 0L)));
    assertEquals(HarnessConflictReason.TURN_TARGET_INACTIVE.name(), errCrossPair.reason());

    // 精确 B 目标对精确重放，且 HTTP 前置身份解析也能找回 B 的冻结身份。
    assertEquals(identityB, runtime.requireThreadTurnIdentity(threadId, bTurnId));
    StopResult replay =
        runtime.stopTurn(
            new TurnStopCommand(threadId, identityB.actorId(), bTurnId, stopRequestId, version));
    assertTrue(replay.replayed());
    assertEquals(rootReceipt, targetReceipt(replay));
  }

  @Test
  void systemStopHasNullTargetPairAndCannotBeReplayedByForgedActorAndTurn() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    runtime.stopRoot(baseline.threadId());
    StoppedThreadReceipt receipt =
        store.transaction(tx -> tx.stops().loadByThread(baseline.threadId()).getLast());
    assertNull(receipt.actorId());
    assertNull(receipt.controlId());

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.stopTurn(
                    new TurnStopCommand(
                        baseline.threadId(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        receipt.stopRequestId(),
                        0L)));
    assertEquals(HarnessConflictReason.TURN_TARGET_INACTIVE.name(), error.reason());
  }
}
