package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.cancelTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedContinuationChain;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedRunningModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedTerminalModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedThreadAt;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.submitUserTurn;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe.wrap;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** getThreadSnapshot：每个分类器上下文中事务内一致的投影。 */
class HarnessRuntimeSnapshotTest {

  private InMemoryBuiltinHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryBuiltinHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T5, ZoneOffset.UTC));
  }

  @Test
  void narrowThreadReadsReturnStateAndCompletePath() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);

    ThreadState state = runtime.findThreadState(baseline.threadId()).orElseThrow();
    var history = runtime.getThreadHistory(baseline.threadId());

    assertEquals(baseline.threadId(), state.id());
    assertEquals(state, history.thread());
    assertEquals(baseline.rootEntryId(), history.path().head().id());
    assertEquals(
        List.of(baseline.rootEntryId()),
        history.path().entries().stream().map(entry -> entry.id()).toList());
    assertTrue(runtime.findThreadState(TestIds.id(999)).isEmpty());
  }

  @Test
  void missingThreadHistoryIsNotFound() {
    DomainException error =
        assertThrows(DomainException.class, () -> runtime.getThreadHistory(TestIds.id(999)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("thread", error.resource());
  }

  @Test
  void rootBaselineSnapshotExposesNoModelOrTools() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(baseline.threadId(), snapshot.thread().id());
    assertEquals(baseline.rootEntryId(), snapshot.thread().headEntryId());
    assertEquals(1, snapshot.entrySlice().entries().size());
    assertEquals(baseline.rootEntryId(), snapshot.entryState().head().id());
    assertTrue(snapshot.queuedCommands().isEmpty());
    assertNull(snapshot.generation());
    assertTrue(snapshot.toolSiblings().isEmpty());
  }

  @Test
  void modelActiveSnapshotExposesModelWithoutTools() {
    HarnessRuntimeTestSupport.ModelBaseline baseline = seedRunningModel(store);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(GenerationStatus.RUNNING, snapshot.generation().status());
    assertEquals(baseline.modelId(), snapshot.generation().generationId());
    assertTrue(snapshot.toolSiblings().isEmpty());
  }

  @Test
  void modelTerminalPendingSnapshotExposesModelWithoutTools() {
    HarnessRuntimeTestSupport.ModelBaseline baseline = seedTerminalModel(store);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(GenerationStatus.CANCELLED, snapshot.generation().status());
    assertEquals(baseline.modelId(), snapshot.generation().generationId());
    assertTrue(snapshot.toolSiblings().isEmpty());
  }

  @Test
  void toolActiveSnapshotsExposeSiblingsWithoutGeneration() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertNull(snapshot.generation());
    assertEquals(1, snapshot.toolSiblings().size());
    assertEquals(baseline.toolId(), snapshot.toolSiblings().get(0).id());
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, snapshot.toolSiblings().get(0).status());
    // 树快照使用只读探针，也必须保留公共工具状态而不解引用缺失的 Driver 状态。
    var treeSnapshot = runtime.getThreadTree(baseline.threadId()).getFirst();
    assertEquals(ThreadRuntimeStatus.RUNNING, treeSnapshot.status());
  }

  @Test
  void toolTerminalPendingSnapshotsExposeSiblingsWithoutGeneration() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    cancelTool(store, baseline);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertNull(snapshot.generation());
    assertEquals(1, snapshot.toolSiblings().size());
    assertTrue(snapshot.toolSiblings().get(0).status().isTerminal());
    var treeSnapshot = runtime.getThreadTree(baseline.threadId()).getFirst();
    assertEquals(ThreadRuntimeStatus.RUNNING, treeSnapshot.status());
  }

  @Test
  void historicalHeadExposesNoModelOrTools() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    // head 移到 ROOT 后模型/工具仍存在但不 applicable：快照按分类器投影为空。
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().update(thread.advanceHead(baseline.rootEntryId(), T5));
          return null;
        });
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertNull(snapshot.generation());
    assertTrue(snapshot.toolSiblings().isEmpty());
  }

  @Test
  void continuationDueExposesNoModelOrTools() {
    HarnessRuntimeTestSupport.ContinuationBaseline continuation =
        seedContinuationChain(store, true);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(continuation.threadId());
    assertNull(snapshot.generation());
    assertTrue(snapshot.toolSiblings().isEmpty());
    assertEquals(continuation.turnEndEntryId(), snapshot.thread().headEntryId());
  }

  @Test
  void anotherThreadOwningTheAssistantExposesNoModelOrTools() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    Long otherThread = seedThreadAt(store, baseline.assistantEntryId());
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(otherThread);
    assertNull(snapshot.generation());
    assertTrue(snapshot.toolSiblings().isEmpty());
    // 原 Thread 的快照不受影响。
    assertEquals(
        baseline.toolId(),
        runtime.getThreadSnapshot(baseline.threadId()).toolSiblings().get(0).id());
  }

  @Test
  void queuedCommandsAreReturnedImmutableAndInSequence() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    submitUserTurn(runtime, baseline.threadId(), baseline.rootEntryId(), TestIds.key(1), "a");
    var active = runtime.findActiveTurn(baseline.threadId()).orElseThrow();
    runtime.submitTurn(
        new TurnCommand.Append(
            baseline.threadId(),
            active.actorId(),
            TestIds.key(2),
            active.controlId(),
            AgentMessage.user("b")),
        AcceptancePreflight.IDENTITY);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertEquals(
        List.of(1L, 2L), snapshot.queuedCommands().stream().map(c -> c.sequence()).toList());
    assertEquals(ThreadCommandState.QUEUED, snapshot.queuedCommands().get(0).state());
    assertThrows(UnsupportedOperationException.class, () -> snapshot.queuedCommands().add(null));
  }

  @Test
  void toolSiblingsAreReturnedImmutable() {
    HarnessRuntimeTestSupport.ToolBaseline baseline = seedToolBaseline(store);
    setWaitingApproval(store, baseline);
    ThreadSnapshot snapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertThrows(UnsupportedOperationException.class, () -> snapshot.toolSiblings().add(null));
  }

  @Test
  void missingThreadIsNotFound() {
    DomainException error =
        assertThrows(DomainException.class, () -> runtime.getThreadSnapshot(TestIds.id(999)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("thread", error.resource());
    assertNull(error.reason());
    assertEquals("thread " + TestIds.id(999) + " does not exist", error.getMessage());
  }

  @Test
  void snapshotDoesNotBumpVersion() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    runtime.getThreadSnapshot(baseline.threadId());
    runtime.getThreadSnapshot(baseline.threadId());
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(0L, thread.version());
  }

  @Test
  void concurrentSnapshotAndEnqueueStayConsistent() throws Exception {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    ThreadSnapshot before = runtime.getThreadSnapshot(baseline.threadId());
    ThreadSnapshot concurrent;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CyclicBarrier barrier = new CyclicBarrier(2);
    try {
      Future<ThreadSnapshot> snapshotFuture =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return runtime.getThreadSnapshot(baseline.threadId());
              });
      Future<Long> enqueueFuture =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return submitUserTurn(
                        runtime, baseline.threadId(), baseline.rootEntryId(), TestIds.key(1), "a")
                    .commandSequence();
              });
      concurrent = snapshotFuture.get(10, TimeUnit.SECONDS);
      assertEquals(1L, enqueueFuture.get(10, TimeUnit.SECONDS).longValue());
    } finally {
      pool.shutdownNow();
    }
    // 终态快照必然看到已入队命令（InMemory monitor 串行化保证线性一致）。
    ThreadSnapshot finalSnapshot = runtime.getThreadSnapshot(baseline.threadId());
    assertTrue(before.queuedCommands().isEmpty());
    assertEquals(before.thread().version() + 1, finalSnapshot.thread().version());
    assertEquals(1, finalSnapshot.queuedCommands().size());
    assertEquals(1L, finalSnapshot.queuedCommands().getFirst().sequence());
    assertEquals(key(1), finalSnapshot.queuedCommands().get(0).idempotencyKey());
    ThreadSnapshot expected =
        concurrent.thread().version() == before.thread().version() ? before : finalSnapshot;
    assertEquals(expected.thread(), concurrent.thread());
    assertEquals(expected.queuedCommands(), concurrent.queuedCommands());
  }

  /**
   * 共享锁定上下文辅助的不变量：按 (threadId, open TURN_START) 查到的 Model 必须可锁，锁不到是持久化不变量破坏， 以 ISE
   * 表达而不是降级为业务上下文（测试用反射代理制造该状态）。
   */
  @Test
  void snapshotDoesNotNeedModelLockButStopRequiresIt() {
    InMemoryBuiltinHarnessStore delegate = new InMemoryBuiltinHarnessStore();
    HarnessRuntimeTestSupport.ModelBaseline baseline = seedRunningModel(delegate);
    HarnessRuntime sabotagedRuntime =
        HarnessRuntimeTestSupport.runtime(
            sabotagedStoreLockingNoModel(delegate), Clock.fixed(T5, ZoneOffset.UTC));
    var current = sabotagedRuntime.getCurrentThreadSnapshot(baseline.threadId());
    assertTrue(current.entrySlice().entries().isEmpty());
    assertEquals(baseline.modelId(), current.generation().generationId());
    var attempt = sabotagedRuntime.generationAttempt(baseline.threadId()).orElseThrow();
    assertEquals(current.generation().generationId(), attempt.generationId());
    assertEquals(current.generation().attempt(), attempt.attempt());
    assertEquals(current.generation().status(), attempt.status());
    var stop =
        TurnControlCommands.stop(
            sabotagedRuntime, new StopCommand(baseline.threadId(), TestIds.key(1), 0));
    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> sabotagedRuntime.stopTurn(stop));
    assertTrue(error.getMessage().contains("could not be locked"));
  }

  @Test
  void incrementalSnapshotReturnsDeltaSliceAndHandlesBase() {
    HarnessRuntimeTestSupport.ContinuationBaseline baseline = seedContinuationChain(store, true);
    // 1. afterEntryId == null 返回完整切片
    ThreadSnapshot full = runtime.getThreadSnapshot(baseline.threadId(), null);
    assertNull(full.entrySlice().baseEntryId());
    assertEquals(baseline.turnEndEntryId(), full.entrySlice().entries().getLast().id());
    assertTrue(full.entrySlice().entries().size() > 1);

    // 2. afterEntryId == rootEntryId 返回游标之后的切片，baseEntryId 即游标
    ThreadSnapshot delta = runtime.getThreadSnapshot(baseline.threadId(), baseline.rootEntryId());
    assertEquals(baseline.rootEntryId(), delta.entrySlice().baseEntryId());
    assertEquals(full.entrySlice().entries().size() - 1, delta.entrySlice().entries().size());
    assertEquals(baseline.turnEndEntryId(), delta.entrySlice().entries().getLast().id());

    // 3. afterEntryId == headEntryId 返回空切片，baseEntryId 为 head
    ThreadSnapshot emptyDelta =
        runtime.getThreadSnapshot(baseline.threadId(), baseline.turnEndEntryId());
    assertEquals(baseline.turnEndEntryId(), emptyDelta.entrySlice().baseEntryId());
    assertTrue(emptyDelta.entrySlice().entries().isEmpty());

    // 4. afterEntryId 为未知 Long 返回完整历史且 baseEntryId 为 null
    Long unknownId = id(1001);
    ThreadSnapshot fallback = runtime.getThreadSnapshot(baseline.threadId(), unknownId);
    assertNull(fallback.entrySlice().baseEntryId());
    assertEquals(full.entrySlice().entries().size(), fallback.entrySlice().entries().size());
  }

  private static BuiltinStore withoutModelLock(BuiltinStore models) {
    return (BuiltinStore)
        Proxy.newProxyInstance(
            BuiltinStore.class.getClassLoader(),
            new Class<?>[] {BuiltinStore.class},
            (proxy, method, args) -> {
              if (method.getName().equals("lockModelInvocation")) {
                return Optional.empty();
              }
              try {
                return method.invoke(models, args);
              } catch (InvocationTargetException error) {
                throw error.getCause();
              }
            });
  }

  /** 仅测试用的委托 store：其 Driver 私有视图拒绝锁定 Model 行。 */
  private static HarnessStore sabotagedStoreLockingNoModel(InMemoryBuiltinHarnessStore delegate) {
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
                                if (call.operation().equals("driverStorage")) {
                                  var models = (BuiltinStore) next.invoke();
                                  return withoutModelLock(models);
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
