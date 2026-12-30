package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T6;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.TestClock;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.markApprovalNotRequired;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.toolError;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe.wrap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** decideToolApproval 加锁：规范加锁顺序、锁定的行基准与锁漂移不变量。 */
class HarnessRuntimeApprovalLockingTest {

  private InMemoryBuiltinHarnessStore store;
  private TestClock clock;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryBuiltinHarnessStore();
    clock = new TestClock(T5);
    runtime = HarnessRuntimeTestSupport.runtime(store, clock);
  }

  private ToolApprovalCommand allow(Long threadId, Long toolId) {
    return new ToolApprovalCommand(
        threadId, toolId, ToolApprovalDecision.ALLOWED, TestIds.key(1), null);
  }

  /**
   * 已决定 approval 的 replay 只按 canonical Thread -&gt; Tool 顺序锁定目标 Tool，并返回锁定后的当前行：find
   * 的过期探针（updatedAt=T5） 被忽略，ToolProcessor 推进后的 RUNNING/T6 行原样返回。
   */
  @Test
  void decidedReplayLocksThreadThenToolAndReturnsTheLockedCurrentRow() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    runtime.decideTurnToolApproval(
        TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));
    // ToolProcessor 风格的后续推进：READY -> RUNNING（decided approval 保持不变）。
    store.transaction(
        tx -> {
          ToolInvocation tool = tx.tools().lock(baseline.toolId()).orElseThrow();
          tx.tools().update(List.of(tool.markRunning(T6)));
          return null;
        });
    ToolInvocation current =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    ToolInvocation staleProbe =
        new ToolInvocation(
            current.id(),
            current.threadId(),
            current.turnStartEntryId(),
            current.assistantEntryId(),
            current.callIndex(),
            current.call(),
            current.binding(),
            current.status(),
            current.attempt(),
            current.approval(),
            current.result(),
            current.error(),
            current.createdAt(),
            T5,
            null);
    List<String> locks = new ArrayList<>();
    HarnessRuntime lockedRuntime =
        HarnessRuntimeTestSupport.runtime(
            recordingProbeStore(
                store, locks, probeOverride(staleProbe, locks), () -> locks.add("threads.lock")),
            clock);
    ToolInvocation replay =
        lockedRuntime.decideTurnToolApproval(
            TurnControlCommands.approval(
                lockedRuntime, allow(baseline.threadId(), baseline.toolId())));
    assertEquals(List.of("threads.lock", "tools.find", "tools.lock:" + baseline.toolId()), locks);
    // 返回锁定后的当前行，而不是未加锁读取的过期探针。
    assertEquals(ToolInvocationStatus.RUNNING, replay.status());
    assertEquals(T6, replay.updatedAt());
    assertEquals(T5, replay.approval().decidedAt());
  }

  /**
   * 未决定 approval 的转换必须基于锁定 siblings 中的当前行：find 返回的 CANCELLED 伪探针被忽略，决策基于 WAITING_APPROVAL 的锁定
   * sibling 成功；且不单独 lockToolInvocation（siblings 统一按 callIndex 锁定）。
   */
  @Test
  void undecidedDecisionTransitionsTheLockedSiblingNotTheProbe() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolInvocation current =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    ToolInvocation cancelledProbe =
        new ToolInvocation(
            current.id(),
            current.threadId(),
            current.turnStartEntryId(),
            current.assistantEntryId(),
            current.callIndex(),
            current.call(),
            current.binding(),
            ToolInvocationStatus.CANCELLED,
            current.attempt(),
            current.approval(),
            null,
            toolError(),
            current.createdAt(),
            T5,
            null);
    List<String> locks = new ArrayList<>();
    HarnessRuntime lockedRuntime =
        HarnessRuntimeTestSupport.runtime(
            recordingProbeStore(
                store,
                locks,
                probeOverride(cancelledProbe, locks),
                () -> locks.add("threads.lock")),
            clock);
    ToolInvocation decided =
        lockedRuntime.decideTurnToolApproval(
            TurnControlCommands.approval(
                lockedRuntime, allow(baseline.threadId(), baseline.toolId())));
    assertEquals(ToolInvocationStatus.READY, decided.status());
    // siblings 统一锁定（callIndex 序），绝不对目标单独加锁。
    assertEquals(
        List.of(
            "threads.lock",
            "tools.find",
            "tools.lockByAssistantEntry:" + baseline.assistantEntryId()),
        locks);
    assertFalse(locks.contains("tools.lock:" + baseline.toolId()));
    ToolInvocation stored =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(decided, stored);
  }

  /**
   * 未决定路径对锁定 sibling 的状态检查以锁定行为准：即使 find 探针声称 WAITING_APPROVAL，锁定 siblings 中的 READY 行仍按业务冲突
   * APPROVAL_NOT_APPLICABLE 拒绝。
   */
  @Test
  void undecidedDecisionChecksTheLockedSiblingStatus() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolInvocation current =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    ToolInvocation readySibling =
        new ToolInvocation(
            current.id(),
            current.threadId(),
            current.turnStartEntryId(),
            current.assistantEntryId(),
            current.callIndex(),
            current.call(),
            current.binding(),
            ToolInvocationStatus.READY,
            current.attempt(),
            new ToolApproval(
                true,
                ToolApprovalDecision.ALLOWED,
                TestIds.key(1),
                TestIds.id(1),
                null,
                current.approval().requestedAt(),
                T5),
            null,
            null,
            current.createdAt(),
            T5,
            null);
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                HarnessRuntimeTestSupport.runtime(
                        recordingProbeStore(
                            store,
                            new ArrayList<>(),
                            Map.of("tools.lockByAssistantEntry", args -> List.of(readySibling))),
                        clock)
                    .decideTurnToolApproval(
                        TurnControlCommands.approval(
                            runtime, allow(baseline.threadId(), baseline.toolId()))));
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), error.reason());
  }

  /**
   * 未决定路径要求目标必须位于锁定 siblings 内：find 命中的工具不在当前 TOOL_ACTIVE 上下文（等价于另一 turn 的工具）时按业务冲突
   * APPROVAL_NOT_APPLICABLE 拒绝。
   */
  @Test
  void undecidedDecisionForAToolOutsideTheLockedSiblingsIsNotApplicable() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolInvocation current =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    // 伪造当前 assistant 的 siblings 为另一把工具（满足分类器序/归属不变量）：目标工具不在其中。
    ToolInvocation otherSibling =
        new ToolInvocation(
            TestIds.id(987),
            current.threadId(),
            current.turnStartEntryId(),
            current.assistantEntryId(),
            current.callIndex(),
            current.call(),
            current.binding(),
            ToolInvocationStatus.READY,
            current.attempt(),
            null,
            null,
            null,
            current.createdAt(),
            T5,
            null);
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                HarnessRuntimeTestSupport.runtime(
                        recordingProbeStore(
                            store,
                            new ArrayList<>(),
                            Map.of("tools.lockByAssistantEntry", args -> List.of(otherSibling))),
                        clock)
                    .decideTurnToolApproval(
                        TurnControlCommands.approval(
                            runtime, allow(baseline.threadId(), baseline.toolId()))));
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), error.reason());
  }

  /** find 之后锁不到行属于持久化不变量破坏：tool vanish、ownership 改变或 approval 丢失都以 ISE 表达， 而不是降级为业务冲突。 */
  @Test
  void decidedReplayLockDriftIsAnInvariantIse() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    runtime.decideTurnToolApproval(
        TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));
    ToolInvocation current =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());

    IllegalStateException vanishedTool =
        assertThrows(
            IllegalStateException.class,
            () ->
                HarnessRuntimeTestSupport.runtime(
                        recordingProbeStore(
                            store,
                            new ArrayList<>(),
                            Map.of("tools.lock", args -> Optional.empty())),
                        clock)
                    .decideTurnToolApproval(
                        TurnControlCommands.approval(
                            runtime, allow(baseline.threadId(), baseline.toolId()))));
    assertTrue(vanishedTool.getMessage().contains("could not be locked"));

    ToolInvocation detachedTool =
        new ToolInvocation(
            current.id(),
            TestIds.id(999), // 伪造：同 id 但公共 Thread 归属改变。
            current.turnStartEntryId(),
            current.assistantEntryId(),
            current.callIndex(),
            current.call(),
            current.binding(),
            current.status(),
            current.attempt(),
            current.approval(),
            current.result(),
            current.error(),
            current.createdAt(),
            current.updatedAt(),
            null);
    IllegalStateException detached =
        assertThrows(
            IllegalStateException.class,
            () ->
                HarnessRuntimeTestSupport.runtime(
                        recordingProbeStore(
                            store,
                            new ArrayList<>(),
                            Map.of("tools.lock", args -> Optional.of(detachedTool))),
                        clock)
                    .decideTurnToolApproval(
                        TurnControlCommands.approval(
                            runtime, allow(baseline.threadId(), baseline.toolId()))));
    assertTrue(detached.getMessage().contains("changed its ownership"));

    ToolInvocation lostApproval =
        new ToolInvocation(
            current.id(),
            current.threadId(),
            current.turnStartEntryId(),
            current.assistantEntryId(),
            current.callIndex(),
            current.call(),
            current.binding(),
            current.status(),
            current.attempt(),
            ToolApproval.notRequired(),
            current.result(),
            current.error(),
            current.createdAt(),
            current.updatedAt(),
            null);
    IllegalStateException approvalDrift =
        assertThrows(
            IllegalStateException.class,
            () ->
                HarnessRuntimeTestSupport.runtime(
                        recordingProbeStore(
                            store,
                            new ArrayList<>(),
                            Map.of("tools.lock", args -> Optional.of(lostApproval))),
                        clock)
                    .decideTurnToolApproval(
                        TurnControlCommands.approval(
                            runtime, allow(baseline.threadId(), baseline.toolId()))));
    assertTrue(approvalDrift.getMessage().contains("lost its required decided approval"));
  }

  /** 锁定后的公共 Tool 归属是唯一事实源；任何陈旧 Model 快照都不参与审批 replay，也不会被查询或锁定。 */
  @Test
  void decidedReplayDoesNotConsultModel() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    runtime.decideTurnToolApproval(
        TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));
    ModelInvocation model =
        store.transaction(
            tx -> builtin(store, tx).findModelInvocation(baseline.modelId()).orElseThrow());
    ModelInvocation foreignModel =
        new ModelInvocation(
            model.id(),
            TestIds.id(999), // 伪造：同 id 但 threadId 属于另一线程。
            model.turnStartEntryId(),
            model.requestHeadEntryId(),
            model.requestSpec(),
            model.status(),
            model.attempt(),
            model.streamCheckpoint(),
            model.result(),
            model.error(),
            model.resultEntryId(),
            model.failedAttempts(),
            model.createdAt(),
            model.updatedAt(),
            null,
            null);
    List<String> locks = new ArrayList<>();
    ToolInvocation replay =
        HarnessRuntimeTestSupport.runtime(
                recordingProbeStore(
                    store, locks, Map.of("lockModelInvocation", args -> Optional.of(foreignModel))),
                clock)
            .decideTurnToolApproval(
                TurnControlCommands.approval(
                    runtime, allow(baseline.threadId(), baseline.toolId())));
    assertEquals(ToolInvocationStatus.READY, replay.status());
    assertFalse(locks.contains("lockModelInvocation:" + baseline.modelId()));
  }

  /** A decided approval accepts only an exact replay of its identity and decision facts. */
  @Test
  void decidedApprovalRejectsDifferentReplayIdentity() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    runtime.decideTurnToolApproval(
        TurnControlCommands.approval(runtime, allow(baseline.threadId(), baseline.toolId())));
    ToolApprovalCommand differentDecisionId =
        new ToolApprovalCommand(
            baseline.threadId(),
            baseline.toolId(),
            ToolApprovalDecision.ALLOWED,
            TestIds.key(999),
            null);

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(runtime, differentDecisionId)));

    assertEquals(HarnessConflictReason.APPROVAL_DECISION_MISMATCH.name(), error.reason());
  }

  /** Rejection wakes the owning thread instead of scheduling execution for a denied tool. */
  @Test
  void deniedApprovalWakesThreadWithoutSchedulingToolWork() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolApprovalCommand deny =
        new ToolApprovalCommand(
            baseline.threadId(),
            baseline.toolId(),
            ToolApprovalDecision.DENIED,
            TestIds.key(2),
            "not permitted");

    ToolInvocation denied =
        runtime.decideTurnToolApproval(TurnControlCommands.approval(runtime, deny));

    assertEquals(ToolInvocationStatus.FAILED, denied.status());
    assertEquals(ToolApprovalDecision.DENIED, denied.approval().decision());
    boolean threadWorkScheduled =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .isPresent());
    assertTrue(threadWorkScheduled);
  }

  /** Required-approval admission rejects nonexistent, foreign-thread, and non-required targets. */
  @Test
  void approvalRejectsMissingForeignAndNonRequiredTargets() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ToolApprovalCommand missingThread = allow(TestIds.id(90), baseline.toolId());
    DomainException missing =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        TurnControlCommands.identity(runtime, baseline.threadId()),
                        missingThread)));
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), missing.reason());

    HarnessRuntimeTestSupport.ToolBaseline other = seedToolBaseline(store);
    DomainException foreign =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(other.threadId(), baseline.toolId()))));
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), foreign.reason());

    HarnessRuntimeTestSupport.ToolBaseline notRequired = seedToolBaseline(store);
    markApprovalNotRequired(store, notRequired);
    DomainException noApproval =
        assertThrows(
            DomainException.class,
            () ->
                runtime.decideTurnToolApproval(
                    TurnControlCommands.approval(
                        runtime, allow(notRequired.threadId(), notRequired.toolId()))));
    assertEquals(HarnessConflictReason.APPROVAL_NOT_APPLICABLE.name(), noApproval.reason());
  }

  /**
   * 决策时间戳在 Thread 锁获取之后读取：store 代理在 lockThread 时把可变时钟从 T5 推进到 T6，决定与 version bump
   * 必须使用推进后的时间（锁前捕获会留下 decidedAt/updatedAt=T5）。
   */
  @Test
  void approvalTimestampIsCapturedAfterTheThreadLock() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    HarnessRuntime lockedRuntime =
        HarnessRuntimeTestSupport.runtime(
            recordingProbeStore(store, new ArrayList<>(), Map.of(), () -> clock.advance(T6)),
            clock);
    ToolInvocation decided =
        lockedRuntime.decideTurnToolApproval(
            TurnControlCommands.approval(
                lockedRuntime, allow(baseline.threadId(), baseline.toolId())));
    assertEquals(T6, decided.approval().decidedAt());
    assertEquals(T6, decided.updatedAt());
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(T6, thread.updatedAt());
  }

  private static Map<String, Function<Object[], Object>> probeOverride(
      ToolInvocation probe, List<String> calls) {
    return Map.of(
        "tools.find",
        args -> {
          assertEquals(probe.id(), args[0]);
          calls.add("tools.find");
          return Optional.of(probe);
        });
  }

  /**
   * Test-only delegating store proxy（与 snapshot ISE 测试同模式）：记录每次 lockModelInvocation /
   * lockToolInvocation / lockToolInvocationsByAssistantEntryId 调用，并可选覆盖单个事务方法（例如伪造的 tools.find 行或返回
   * empty 的锁），从而证明控制面锁定当前行而不是信任未加锁探针。
   */
  private static HarnessStore recordingProbeStore(
      InMemoryBuiltinHarnessStore delegate,
      List<String> lockCalls,
      Map<String, Function<Object[], Object>> overrides) {
    return recordingProbeStore(delegate, lockCalls, overrides, () -> {});
  }

  private static HarnessStore recordingProbeStore(
      InMemoryBuiltinHarnessStore delegate,
      List<String> lockCalls,
      Map<String, Function<Object[], Object>> overrides,
      Runnable onThreadLock) {
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(),
            new Class<?>[] {HarnessStore.class},
            (proxy, method, args) -> {
              if (method.getName().equals("transaction")) {
                @SuppressWarnings("unchecked")
                Function<HarnessStore.Transaction, Object> callback =
                    (Function<HarnessStore.Transaction, Object>) args[0];
                return delegate.transaction(
                    tx -> {
                      HarnessStore.Transaction wrapped =
                          wrap(
                              tx,
                              (call, next) -> {
                                String name = call.operation();
                                if (name.equals("threads.lock")) {
                                  onThreadLock.run();
                                }
                                if (name.equals("lockModelInvocation")
                                    || name.equals("tools.lock")
                                    || name.equals("tools.lockByAssistantEntry")) {
                                  lockCalls.add(name + ":" + call.argument(0));
                                }
                                Function<Object[], Object> override = overrides.get(name);
                                if (override != null) {
                                  return override.apply(call.arguments());
                                }
                                return next.invoke();
                              });
                      return callback.apply(wrapped);
                    });
              }
              return method.invoke(delegate, args);
            });
  }
}
