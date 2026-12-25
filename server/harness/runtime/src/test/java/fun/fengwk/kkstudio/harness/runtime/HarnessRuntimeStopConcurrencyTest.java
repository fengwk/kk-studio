package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedModelFreeToolBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Stop 控制面竞态：Thread 加锁与 version CAS 在 Approval 和 branch mutation 之间只允许一种线性化，而确定性的赢家顺序测试保留 Approval
 * 的 replay 语义。
 */
class HarnessRuntimeStopConcurrencyTest {

  @Test
  void stopRootUsesTheAdvancedVersionAndCancelsAfterCommit() {
    // 停止使用推进后的版本，取消回调读取到的必须是已提交的 STOPPED 状态。
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedModelFreeToolBaseline(store);
    UUID threadId = baseline.threadId();
    List<UUID> cancelled = new ArrayList<>();
    List<ThreadState> observedByCanceller = new ArrayList<>();
    HarnessRuntime runtime =
        HarnessRuntimeTestSupport.runtime(
            store,
            Clock.fixed(T5, ZoneOffset.UTC),
            ignored -> {},
            toolId -> {
              cancelled.add(toolId);
              observedByCanceller.add(
                  store.transaction(tx -> tx.threads().find(threadId).orElseThrow()));
            });
    long earlierVersion = runtime.findThreadState(threadId).orElseThrow().version();
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads().update(thread.touchVersion(tx.now()));
          return null;
        });

    runtime.stopRoot(threadId);

    assertEquals(List.of(baseline.toolId()), cancelled);
    assertEquals(1, observedByCanceller.size());
    ThreadState stopped = observedByCanceller.getFirst();
    assertEquals(earlierVersion + 2, stopped.version());
    assertEquals(ThreadExecutionControl.STOPPED, stopped.executionControl());
  }

  @Test
  void stopRootIgnoresMissingThread() {
    // 不存在的根不创建 Thread，也不抛出 NOT_FOUND。
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime = runtime(store);
    UUID missing = TestIds.id(99);

    runtime.stopRoot(missing);

    assertTrue(runtime.findThreadState(missing).isEmpty());
  }

  @Test
  void stopRootRejectsChildThread() {
    // 子线程不能通过仅限执行根的入口停止。
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var root = seedBaseline(store);
    UUID childId =
        store.transaction(
            tx -> {
              UUID id = tx.nextId();
              tx.threads()
                  .insert(
                      new ThreadState(
                          id,
                          root.sessionId(),
                          root.threadId(),
                          root.rootEntryId(),
                          CREATION_REQUEST_HASH,
                          "child-branch",
                          root.threadId(),
                          null,
                          ThreadKind.SUBAGENT,
                          ThreadConstraints.NONE,
                          ThreadExecutionControl.RUNNABLE,
                          0L,
                          1L,
                          0L,
                          tx.now(),
                          tx.now()));
              return id;
            });

    assertThrows(IllegalArgumentException.class, () -> runtime(store).stopRoot(childId));
    ThreadState child = store.transaction(tx -> tx.threads().find(childId).orElseThrow());
    assertEquals(ThreadExecutionControl.RUNNABLE, child.executionControl());
  }

  @Test
  void approvalThenStopDeletesTheToolRowSoFurtherReplayIsNotApplicable() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime = runtime(store);
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedModelFreeToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolApprovalCommand approval = allow(baseline);
    runtime.decideTurnToolApproval(TurnControlCommands.approval(runtime, approval));

    StopResult stopped =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), TestIds.id(1), 2)));

    assertStopped(stopped);
    // stopTools 在同一事务删除 tool 行；后续 decision replay 因找不到 durable row 而业务冲突拒绝。
    assertTrue(store.transaction(tx -> tx.tools().find(baseline.toolId())).isEmpty());
    DomainException replayError =
        assertThrows(
            DomainException.class,
            () -> runtime.decideTurnToolApproval(TurnControlCommands.approval(runtime, approval)));
    assertEquals(DomainErrorCode.CONFLICT, replayError.code());
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), replayError.reason());
  }

  @Test
  void stopThenApprovalCannotReopenAnUndecidedTool() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime = runtime(store);
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedModelFreeToolBaseline(store);
    setWaitingApproval(store, baseline);

    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(baseline.threadId(), TestIds.id(1), 1)));
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(runtime, allow(baseline))));

    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), error.reason());
    // Stop 已删除 tool 行；decision 不再能 undecided WAITING_APPROVAL → READY 转换。
    assertTrue(store.transaction(tx -> tx.tools().find(baseline.toolId())).isEmpty());
  }

  @Test
  void concurrentStopAndApprovalHaveExactlyOneBusinessWinner() throws Exception {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime = runtime(store);
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedModelFreeToolBaseline(store);
    setWaitingApproval(store, baseline);
    CyclicBarrier barrier = new CyclicBarrier(2);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Attempt> stop =
          pool.submit(
              attempt(
                  barrier,
                  () ->
                      runtime.stopTurn(
                          TurnControlCommands.stop(
                              runtime, new StopCommand(baseline.threadId(), TestIds.id(1), 1)))));
      Future<Attempt> approval =
          pool.submit(
              attempt(
                  barrier,
                  () ->
                      runtime.decideTurnToolApproval(
                          TurnControlCommands.approval(runtime, allow(baseline)))));
      Attempt stopAttempt = stop.get();
      Attempt approvalAttempt = approval.get();
      assertEquals(1, successCount(stopAttempt, approvalAttempt));

      if (stopAttempt.error() == null) {
        // Stop 胜出：tool 行在同一事务被 stopTools 物理删除，approval 因 TOOL_ACTIVE 不再属于当前
        // 上下文而被业务冲突拒绝。
        assertTrue(store.transaction(tx -> tx.tools().find(baseline.toolId())).isEmpty());
        assertTrue(approvalAttempt.error() instanceof DomainException);
        DomainException conflict = (DomainException) approvalAttempt.error();
        assertEquals(DomainErrorCode.CONFLICT, conflict.code());
        assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), conflict.reason());
      } else {
        assertTrue(stopAttempt.error() instanceof DomainException);
        DomainException conflict = (DomainException) stopAttempt.error();
        assertEquals(DomainErrorCode.CONFLICT, conflict.code());
        assertEquals(HarnessConflictReason.STALE_VERSION.name(), conflict.reason());
        ToolInvocation tool =
            store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
        assertEquals(ToolInvocationStatus.READY, tool.status());
        assertEquals(ToolApprovalDecision.ALLOWED, tool.approval().decision());
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * 同 Thread 上的两个并发纯 USER_MESSAGE（不同 client id）：Thread 行锁串行化后两者都按当前尾部写入一次，最终 nextCommandSequence
   * 精确推进两次，不依赖 cursor。
   */
  @Test
  void concurrentPureUserMessagesAreBothAppendedOnce() throws Exception {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime = runtime(store);
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    CyclicBarrier barrier = new CyclicBarrier(2);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Attempt> first =
          pool.submit(
              attempt(
                  barrier,
                  () ->
                      runtime.acceptCommands(
                          new AcceptCommandsCommand(
                              new AcceptCommandsTarget.Thread(baseline.threadId()),
                              List.of(userMessageCommand(TestIds.id(1), "a"))),
                          AcceptancePreflight.IDENTITY)));
      Future<Attempt> second =
          pool.submit(
              attempt(
                  barrier,
                  () ->
                      runtime.acceptCommands(
                          new AcceptCommandsCommand(
                              new AcceptCommandsTarget.Thread(baseline.threadId()),
                              List.of(userMessageCommand(TestIds.id(2), "b"))),
                          AcceptancePreflight.IDENTITY)));
      Attempt one = first.get();
      Attempt two = second.get();
      assertEquals(2, successCount(one, two));
      ThreadState thread =
          store.transaction(tx -> tx.threads().lock(baseline.threadId()).orElseThrow());
      assertEquals(3L, thread.nextCommandSequence());
      assertEquals(2L, thread.version());
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * 同 Thread 上两个 cursor-bound 批次（相同 cursor、不同 client id）仍由 Thread 行锁串行化：恰好一个赢得 cursor admission，败者
   * STALE_COMMAND_CURSOR，最终 nextCommandSequence 精确推进一次。
   */
  @Test
  void concurrentCursorBoundBatchesHaveExactlyOneCursorWinner() throws Exception {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntime runtime = runtime(store);
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    CyclicBarrier barrier = new CyclicBarrier(2);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Attempt> first =
          pool.submit(
              attempt(
                  barrier,
                  () ->
                      runtime.acceptCommands(
                          new AcceptCommandsCommand(
                              new AcceptCommandsTarget.Thread(
                                  baseline.threadId(), baseline.rootEntryId(), 1),
                              List.of(
                                  setExecutionCommand(TestIds.id(10)),
                                  userMessageCommand(TestIds.id(1), "a"))),
                          AcceptancePreflight.IDENTITY)));
      Future<Attempt> second =
          pool.submit(
              attempt(
                  barrier,
                  () ->
                      runtime.acceptCommands(
                          new AcceptCommandsCommand(
                              new AcceptCommandsTarget.Thread(
                                  baseline.threadId(), baseline.rootEntryId(), 1),
                              List.of(
                                  setExecutionCommand(TestIds.id(11)),
                                  userMessageCommand(TestIds.id(2), "b"))),
                          AcceptancePreflight.IDENTITY)));
      Attempt one = first.get();
      Attempt two = second.get();
      assertEquals(1, successCount(one, two));
      Attempt loser = one.error() == null ? two : one;
      assertConflict(loser, HarnessConflictReason.STALE_COMMAND_CURSOR);
      ThreadState thread =
          store.transaction(tx -> tx.threads().lock(baseline.threadId()).orElseThrow());
      assertEquals(3L, thread.nextCommandSequence());
      assertEquals(1L, thread.version());
    } finally {
      pool.shutdownNow();
    }
  }

  private static NewThreadCommand setExecutionCommand(UUID idempotencyKey) {
    return new NewThreadCommand(
        new SetExecutionCommandPayload(new ExecutionSelection("fake", "{}")),
        idempotencyKey,
        ThreadCommandPayloadJsonCodec.requestHash(
            new SetExecutionCommandPayload(new ExecutionSelection("fake", "{}"))));
  }

  private static HarnessRuntime runtime(InMemoryHarnessStore store) {
    return HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
  }

  private static ToolApprovalCommand allow(HarnessRuntimeTestSupport.ToolBaseline baseline) {
    return new ToolApprovalCommand(
        baseline.threadId(),
        baseline.toolId(),
        ToolApprovalDecision.ALLOWED,
        TestIds.id(1),
        "alice",
        null);
  }

  private static Callable<Attempt> attempt(CyclicBarrier barrier, Callable<?> action) {
    return () -> {
      barrier.await();
      try {
        return new Attempt(action.call(), null);
      } catch (Throwable error) {
        return new Attempt(null, error);
      }
    };
  }

  private static int successCount(Attempt first, Attempt second) {
    return (first.error() == null ? 1 : 0) + (second.error() == null ? 1 : 0);
  }

  private static void assertConflict(Attempt attempt, HarnessConflictReason reason) {
    assertTrue(attempt.error() instanceof DomainException);
    DomainException error = (DomainException) attempt.error();
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(reason.name(), error.reason());
  }

  private record Attempt(Object value, Throwable error) {}
}
