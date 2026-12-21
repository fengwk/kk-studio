package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T6;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.TestClock;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.markApprovalNotRequired;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedThreadAt;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.toolError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** decideToolApproval：allow/deny、精确 replay 幂等性、适用性与 Work 目标。 */
class HarnessRuntimeApprovalTest {

  private InMemoryHarnessStore store;
  private TestClock clock;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    clock = new TestClock(T5);
    runtime = HarnessRuntimeTestSupport.runtime(store, clock);
  }

  private ToolApprovalCommand allow(UUID threadId, UUID toolId) {
    return new ToolApprovalCommand(
        threadId, toolId, ToolApprovalDecision.ALLOWED, TestIds.id(1), "alice", null);
  }

  @Test
  void allowedDecisionResumesAsReadyAndRequestsToolWork() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);

    ToolInvocation decided =
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));

    assertEquals(ToolInvocationStatus.READY, decided.status());
    assertEquals(ToolApprovalDecision.ALLOWED, decided.approval().decision());
    assertEquals(TestIds.id(1), decided.approval().decisionId());
    assertEquals("alice", decided.approval().actor());
    assertEquals(T5, decided.approval().decidedAt());
    assertEquals(0, decided.attempt());

    ToolInvocation stored =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(decided, stored);

    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    // fixture 已推进一次 head（version 1），决定再 +1。
    assertEquals(2L, thread.version());

    Work toolWork =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.TOOL, baseline.toolId()))
                    .orElseThrow());
    assertEquals(1L, toolWork.wakeVersion());
    assertTrue(
        store.<Boolean>transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .isEmpty()));
  }

  @Test
  void deniedDecisionTerminatesAsFailedAndRequestsThreadWork() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);

    ToolInvocation decided =
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(
                runtime,
                new ToolApprovalCommand(
                    baseline.threadId(),
                    baseline.toolId(),
                    ToolApprovalDecision.DENIED,
                    TestIds.id(1),
                    "bob",
                    "not now")));

    assertEquals(ToolInvocationStatus.FAILED, decided.status());
    assertEquals(ToolApprovalDecision.DENIED, decided.approval().decision());
    assertEquals("DENIED", decided.error().kind());
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(2L, thread.version());
    Work threadWork =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .orElseThrow());
    assertEquals(1L, threadWork.wakeVersion());
    assertTrue(
        store.<Boolean>transaction(
            tx ->
                tx.work().find(new WorkTarget(WorkTargetType.TOOL, baseline.toolId())).isEmpty()));
  }

  @Test
  void exactReplayWithFreshNowPreservesDecidedAtWithoutVersionOrWorkBump() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolInvocation first =
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));

    clock.advance(T6);
    ToolInvocation replay =
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));

    assertEquals(first, replay);
    assertEquals(T5, replay.approval().decidedAt());
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    // 一次真实决定（fixture head advance + decision）= 2；replay 不 bump。
    assertEquals(2L, thread.version());
    Work toolWork =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.TOOL, baseline.toolId()))
                    .orElseThrow());
    assertEquals(1L, toolWork.wakeVersion());
  }

  @Test
  void decidedApprovalReplaySurvivesLaterStopLikeStateChanges() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolInvocation first =
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));

    // 模拟 approval 之后才提交的 Stop：tool READY -> CANCELLED（decided approval 保持不变）。
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(baseline.toolId()).orElseThrow();
          tx.tools().update(List.of(tool.cancel(toolError(), T6)));
          return null;
        });
    ToolInvocation replay =
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));
    assertEquals(ToolInvocationStatus.CANCELLED, replay.status());
    assertEquals(first.approval(), replay.approval());
    assertEquals(T5, replay.approval().decidedAt());
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(2L, thread.version());
  }

  @Test
  void mismatchedDecisionPayloadConflicts() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    runtime.decideTurnToolApproval(
        TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));

    DomainException differentDecision =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime,
                        new ToolApprovalCommand(
                            baseline.threadId(),
                            baseline.toolId(),
                            ToolApprovalDecision.DENIED,
                            TestIds.id(1),
                            "alice",
                            null))));
    assertConflict(HarnessConflictReason.APPROVAL_DECISION_MISMATCH, differentDecision);

    DomainException differentId =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime,
                        new ToolApprovalCommand(
                            baseline.threadId(),
                            baseline.toolId(),
                            ToolApprovalDecision.ALLOWED,
                            TestIds.id(2),
                            "alice",
                            null))));
    assertConflict(HarnessConflictReason.APPROVAL_DECISION_MISMATCH, differentId);

    DomainException differentActor =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime,
                        new ToolApprovalCommand(
                            baseline.threadId(),
                            baseline.toolId(),
                            ToolApprovalDecision.ALLOWED,
                            TestIds.id(1),
                            "mallory",
                            null))));
    assertConflict(HarnessConflictReason.APPROVAL_DECISION_MISMATCH, differentActor);

    DomainException differentReason =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime,
                        new ToolApprovalCommand(
                            baseline.threadId(),
                            baseline.toolId(),
                            ToolApprovalDecision.ALLOWED,
                            TestIds.id(1),
                            "alice",
                            "changed my mind"))));
    assertConflict(HarnessConflictReason.APPROVAL_DECISION_MISMATCH, differentReason);
  }

  @Test
  void wrongThreadOrMissingRowsAreApprovalNotApplicable() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    var identity = TurnControlCommands.identity(runtime, baseline.threadId());
    UUID otherThread = seedThreadAt(store, baseline.assistantEntryId());

    DomainException wrongThread =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(identity, allow(otherThread, baseline.toolId()))));
    assertConflict(HarnessConflictReason.APPROVAL_NOT_APPLICABLE, wrongThread);

    DomainException missingThread =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        identity, allow(TestIds.id(999), baseline.toolId()))));
    assertConflict(HarnessConflictReason.APPROVAL_NOT_APPLICABLE, missingThread);

    DomainException missingTool =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        identity, allow(baseline.threadId(), TestIds.id(999)))));
    assertConflict(HarnessConflictReason.APPROVAL_NOT_APPLICABLE, missingTool);
  }

  @Test
  void undecidedApprovalOutsideTheCurrentContextIsNotApplicable() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    var identity = TurnControlCommands.identity(runtime, baseline.threadId());
    // head 移回 ROOT 后 WAITING_APPROVAL 不属于当前 TOOL_ACTIVE 上下文。
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().update(thread.advanceHead(baseline.rootEntryId(), T6));
          return null;
        });
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        identity, allow(baseline.threadId(), baseline.toolId()))));
    assertConflict(HarnessConflictReason.TURN_TARGET_INACTIVE, error);
  }

  @Test
  void undecidedApprovalOnAStoppedToolIsNotApplicable() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    // Stop 风格的 WAITING_APPROVAL -> CANCELLED 保留 exact undecided approval（后续 Stop slice 的真实形状）。
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(baseline.toolId()).orElseThrow();
          tx.tools().update(List.of(tool.cancel(toolError(), T6)));
          return null;
        });
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(baseline.threadId(), baseline.toolId()))));
    assertConflict(HarnessConflictReason.APPROVAL_NOT_APPLICABLE, error);
    // 工具保持 CANCELLED + 未决定 approval，没有任何 mutation。
    ToolInvocation stored =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.CANCELLED, stored.status());
    assertTrue(stored.approval().isUndecided());
  }

  @Test
  void nullOrNonRequiredApprovalIsNotApplicable() {
    HarnessRuntimeTestSupport.ToolBaseline noApproval = seedToolBaseline(store);
    DomainException absent =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(noApproval.threadId(), noApproval.toolId()))));
    assertConflict(HarnessConflictReason.APPROVAL_NOT_APPLICABLE, absent);

    HarnessRuntimeTestSupport.ToolBaseline notRequired = seedToolBaseline(store);
    markApprovalNotRequired(store, notRequired);
    DomainException nonRequired =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(notRequired.threadId(), notRequired.toolId()))));
    assertConflict(HarnessConflictReason.APPROVAL_NOT_APPLICABLE, nonRequired);
  }

  private static void assertConflict(HarnessConflictReason reason, DomainException error) {
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(reason.name(), error.reason());
  }

  @Test
  void concurrentDuplicateApprovalsYieldOneDecidedState() throws Exception {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CyclicBarrier barrier = new CyclicBarrier(2);
    try {
      Future<ToolInvocation> first =
          pool.submit(
              () -> {
                barrier.await();
                return runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(baseline.threadId(), baseline.toolId())));
              });
      Future<ToolInvocation> second =
          pool.submit(
              () -> {
                barrier.await();
                return runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(baseline.threadId(), baseline.toolId())));
              });
      ToolInvocation a = first.get();
      ToolInvocation b = second.get();
      assertEquals(a, b);
      assertEquals(ToolInvocationStatus.READY, a.status());
      assertEquals(ToolApprovalDecision.ALLOWED, a.approval().decision());
    } finally {
      pool.shutdownNow();
    }
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    // 两次调用只有一次真实决定：version 恰好 +1（fixture head advance 1 + 一次决定 1）。
    assertEquals(2L, thread.version());
    Work toolWork =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.TOOL, baseline.toolId()))
                    .orElseThrow());
    assertEquals(1L, toolWork.wakeVersion());
  }

  @Test
  void toolApprovalCommandValidationRejectsBadFields() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolApprovalCommand(
                baseline.threadId(), TestIds.id(1), null, TestIds.id(1), "a", null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolApprovalCommand(
                baseline.threadId(), TestIds.id(1), ToolApprovalDecision.ALLOWED, null, "a", null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolApprovalCommand(
                baseline.threadId(),
                TestIds.id(1),
                ToolApprovalDecision.ALLOWED,
                TestIds.id(1),
                " a ",
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolApprovalCommand(
                baseline.threadId(),
                TestIds.id(1),
                ToolApprovalDecision.ALLOWED,
                TestIds.id(1),
                "a",
                "r".repeat(1025)));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolApprovalCommand(
                null, TestIds.id(1), ToolApprovalDecision.ALLOWED, TestIds.id(1), "a", null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolApprovalCommand(
                TestIds.id(1), null, ToolApprovalDecision.ALLOWED, TestIds.id(1), "a", null));
  }
}
