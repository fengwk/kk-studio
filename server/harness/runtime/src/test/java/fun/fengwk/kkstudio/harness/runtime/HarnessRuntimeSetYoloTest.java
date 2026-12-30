package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.TestClock;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

/**
 * {@link HarnessRuntime#setThreadYolo}：单字段幂等策略，不与完整 Thread version 做 CAS。同值 no-op 不推进
 * version；值变化时精确 +1，且绝不创建 Command / Entry / Work（不唤醒 processors）。
 */
class HarnessRuntimeSetYoloTest {

  private InMemoryHarnessStore store;
  private TestClock clock;
  private HarnessRuntime runtime;

  private static final Long OWNER_ID = TestIds.id(701);
  private static final Long OTHER_ACTOR_ID = TestIds.id(702);

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    clock = new TestClock(T0);
    runtime = HarnessRuntimeTestSupport.runtime(store, clock);
  }

  /** 同值请求按原样返回当前 Thread：时间与 version 零触碰，不创建任何运行副作用。 */
  @Test
  void sameValueIsNoOpWithoutTouchingTimestamps() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    clock.advance(T1);

    ThreadState result = runtime.setThreadYolo(baseline.threadId(), TestIds.id(700), false);

    assertFalse(result.yoloEnabled());
    assertEquals(0L, result.version());
    assertEquals(T0, result.updatedAt());
    assertEquals(T0, result.createdAt());
    ThreadState stored =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(0L, stored.version());
    assertEquals(T0, stored.updatedAt());
    assertNoCommandsEntriesOrWork(baseline.threadId());
  }

  /** 无关的 version 推进（含处理器进行中的 touchVersion）不得拒绝 YOLO：值变化仍成功，且只在最新锁定行上精确 +1。 */
  @Test
  void unrelatedVersionAdvanceDoesNotRejectYoloUpdate() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    store.transaction(
        tx -> {
          ThreadState locked = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().update(locked.touchVersion(T1));
          return null;
        });
    clock.advance(T3);

    ThreadState enabled = runtime.setThreadYolo(baseline.threadId(), TestIds.id(700), true);

    assertTrue(enabled.yoloEnabled());
    assertEquals(2L, enabled.version());
    assertEquals(T3, enabled.updatedAt());
    assertNoCommandsEntriesOrWork(baseline.threadId());
  }

  /** 值变化时更新 YOLO policy 且 version 精确 +1，重复调用逐次推进。 */
  @Test
  void changedValueUpdatesYoloAndBumpsVersionExactlyOncePerCall() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    clock.advance(T1);

    ThreadState enabled = runtime.setThreadYolo(baseline.threadId(), TestIds.id(700), true);
    assertTrue(enabled.yoloEnabled());
    assertEquals(1L, enabled.version());
    assertEquals(T1, enabled.updatedAt());
    assertEquals(T0, enabled.createdAt());

    clock.advance(T3);
    ThreadState disabled = runtime.setThreadYolo(baseline.threadId(), TestIds.id(700), false);
    assertFalse(disabled.yoloEnabled());
    assertEquals(2L, disabled.version());
    assertEquals(T3, disabled.updatedAt());
    assertEquals(T0, disabled.createdAt());

    ThreadState stored =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertFalse(stored.yoloEnabled());
    assertEquals(2L, stored.version());
    assertNoCommandsEntriesOrWork(baseline.threadId());
  }

  /** 子代理跟随执行根、不拥有开关：对子线程 setThreadYolo 必须拒绝且不留任何 mutation。 */
  @Test
  void childThreadToggleIsRejectedWithoutMutation() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    Long childThreadId = seedChildThread(baseline);
    clock.advance(T1);

    assertEquals(
        DomainErrorCode.VALIDATION,
        assertThrows(
                DomainException.class,
                () -> runtime.setThreadYolo(childThreadId, TestIds.id(700), true))
            .code());

    ThreadState child = store.transaction(tx -> tx.threads().find(childThreadId).orElseThrow());
    assertEquals(baseline.threadId(), child.rootThreadId());
    assertEquals(0L, child.version());
    assertEquals(T0, child.updatedAt());
  }

  /** 根开关只写根行：子代理的执行根、version、updatedAt 与 Work 都不被触碰，也不唤醒 processors。 */
  @Test
  void rootToggleLeavesDescendantRowsUntouched() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    Long childThreadId = seedChildThread(baseline);
    clock.advance(T1);

    ThreadState enabled = runtime.setThreadYolo(baseline.threadId(), TestIds.id(700), true);

    assertTrue(enabled.yoloEnabled());
    assertEquals(1L, enabled.version());
    ThreadState child = store.transaction(tx -> tx.threads().find(childThreadId).orElseThrow());
    assertEquals(baseline.threadId(), child.rootThreadId());
    assertEquals(0L, child.version());
    assertEquals(T0, child.updatedAt());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, childThreadId)).isEmpty()));
  }

  /** Idle toggles reject an open turn and do not retroactively approve its pending tool. */
  @Test
  void idleToggleRejectsOpenTurnWithoutApprovingWaitingApproval() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    clock.advance(T1);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> runtime.setThreadYolo(baseline.threadId(), TestIds.id(700), true));
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals("TURN_BUSY", error.reason());
    ThreadState unchanged =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertFalse(unchanged.yoloEnabled());
    assertEquals(1L, unchanged.version());
    ToolInvocation tool = store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool.status());
    assertTrue(tool.approval().required());
    assertTrue(tool.approval().isUndecided());
  }

  @Test
  void idleEnableSurvivesFirstTurnByTheOwner() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadState enabled = runtime.setThreadYolo(baseline.threadId(), OWNER_ID, true);

    runtime.submitTurn(turnCommand(baseline, OWNER_ID), AcceptancePreflight.IDENTITY);

    ThreadState afterAdmission =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(OWNER_ID, enabled.yoloEnabledBy());
    assertEquals(OWNER_ID, afterAdmission.yoloEnabledBy());
    assertTrue(afterAdmission.yoloEnabled());
  }

  @Test
  void idleEnableIsClearedWhenAnotherActorStartsATurn() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    runtime.setThreadYolo(baseline.threadId(), OWNER_ID, true);

    runtime.submitTurn(turnCommand(baseline, OTHER_ACTOR_ID), AcceptancePreflight.IDENTITY);

    ThreadState afterAdmission =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertFalse(afterAdmission.yoloEnabled());
    assertNull(afterAdmission.yoloEnabledBy());
  }

  @Test
  void idleEnableIsRejectedWhenTurnHasBeenAccepted() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    runtime.submitTurn(turnCommand(baseline, OTHER_ACTOR_ID), AcceptancePreflight.IDENTITY);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> runtime.setThreadYolo(baseline.threadId(), OWNER_ID, true));
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals("TURN_BUSY", error.reason());
  }

  @Test
  void activeTurnEnableRecordsItsOwner() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    var receipt = runtime.submitTurn(turnCommand(baseline, OWNER_ID), AcceptancePreflight.IDENTITY);

    ThreadState enabled =
        runtime.setTurnYolo(baseline.threadId(), receipt.controlId(), OWNER_ID, true);

    assertTrue(enabled.yoloEnabled());
    assertEquals(OWNER_ID, enabled.yoloEnabledBy());
  }

  @Test
  void versionedIdleDisableRejectsStaleVersionEvenWhenItWouldBeANoOp() {
    var baseline = seedBaseline(store);
    Long threadId = baseline.threadId();
    var enabled = runtime.setThreadYolo(threadId, OWNER_ID, true);
    var disabled = runtime.setThreadYolo(threadId, OWNER_ID, false, enabled.version());
    assertFalse(disabled.yoloEnabled());
    assertEquals(enabled.version() + 1, disabled.version());
    assertEquals(
        "STALE_VERSION",
        assertThrows(
                DomainException.class,
                () -> runtime.setThreadYolo(threadId, OWNER_ID, false, enabled.version()))
            .reason());
    assertEquals(disabled, runtime.findThreadState(threadId).orElseThrow());
    assertNoCommandsEntriesOrWork(threadId);
  }

  @Test
  void versionedActiveDisableChecksBothControlAndVersion() {
    var baseline = seedBaseline(store);
    Long threadId = baseline.threadId();
    runtime.setThreadYolo(threadId, OWNER_ID, true);
    var receipt = runtime.submitTurn(turnCommand(baseline, OWNER_ID), AcceptancePreflight.IDENTITY);
    var current = runtime.findThreadState(threadId).orElseThrow();
    assertTrue(current.yoloEnabled());
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.setTurnYolo(
                        threadId, TestIds.id(99999), OWNER_ID, false, current.version()))
            .reason());
    assertEquals(
        "STALE_VERSION",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.setTurnYolo(
                        threadId, receipt.controlId(), OWNER_ID, false, current.version() - 1))
            .reason());
    assertEquals(current, runtime.findThreadState(threadId).orElseThrow());
    var disabled =
        runtime.setTurnYolo(threadId, receipt.controlId(), OWNER_ID, false, current.version());
    assertFalse(disabled.yoloEnabled());
    assertEquals(current.version() + 1, disabled.version());
  }

  private TurnCommand.Start turnCommand(HarnessRuntimeTestSupport.Baseline baseline, Long actorId) {
    Long agentId = TestIds.id(703);
    var agent = new TurnIdentity.AgentRef(agentId, actorId, "fake");
    return new TurnCommand.Start(
        baseline.threadId(),
        actorId,
        TestIds.key(705),
        baseline.rootEntryId(),
        null,
        AgentMessage.user("hello"),
        agent,
        new TurnIdentity.Placement(TestIds.id(704), TestIds.id(998L), "/work"),
        TestIds.id(999L));
  }

  private Long seedChildThread(HarnessRuntimeTestSupport.Baseline baseline) {
    return store.transaction(
        tx -> {
          Long childThreadId = tx.nextId();
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      baseline.sessionId(),
                      baseline.threadId(),
                      baseline.rootEntryId(),
                      null,
                      "child",
                      baseline.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return childThreadId;
        });
  }

  private void assertNoCommandsEntriesOrWork(Long threadId) {
    ThreadState thread = store.transaction(tx -> tx.threads().lock(threadId).orElseThrow());
    assertEquals(
        1,
        store
            .transaction(
                tx -> tx.entries().loadPageBySession(thread.sessionId(), null, Integer.MAX_VALUE))
            .size());
    boolean noWork =
        store.transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, threadId)).isEmpty());
    assertTrue(noWork);
    boolean noCommands =
        store.transaction(
            tx -> {
              tx.threads().lock(threadId);
              return tx.commands().loadQueued(threadId).isEmpty();
            });
    assertTrue(noCommands);
  }
}
