package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe.wrap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicyTestFixture;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelExecution;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelStreamConfig;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolExecution;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 验证 ModelExecution 与 ToolExecution 的业务回写事务只锁本 Thread 的 Thread/Model 或 Tool/Work， 不获取执行树锁；同时验证
 * checkpoint 只锁 Model 与 Work。退出确认单独获取树与祖先锁，以便原子推进 Join。
 */
class ExecutionTreeLockRegressionTest {

  private static final Instant NOW = Instant.parse("2026-09-28T10:00:00Z");
  private static final ProcessorLeaseConfig LEASE_CONFIG =
      new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10));
  private static final Duration FALLBACK_DELAY = Duration.ofSeconds(5);

  /** 逐事件即时推送、1ms 后 checkpoint 的测试配置。 */
  private static final ModelStreamConfig IMMEDIATE_STREAM =
      new ModelStreamConfig(Duration.ofMillis(1), 1, 1, Duration.ofMillis(1));

  private static final InvocationRetryPolicy NO_RETRY =
      new InvocationRetryPolicy(
          0, InvocationRetryBackoffStrategy.FIXED, Duration.ofSeconds(5), Duration.ofSeconds(5));

  private final List<ScheduledExecutorService> schedulersToClose = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() throws InterruptedException {
    for (ScheduledExecutorService scheduler : schedulersToClose) {
      scheduler.shutdownNow();
    }
    for (ScheduledExecutorService scheduler : schedulersToClose) {
      assertTrue(
          scheduler.awaitTermination(5, TimeUnit.SECONDS),
          "scheduler must terminate during cleanup");
    }
  }

  /**
   * 测试意图：ModelExecution 的 markRunning 与终态回写只按 Thread -> Model -> Work 锁定本 Thread 的事实行， 事务中不出现执行树锁。
   */
  @Test
  void modelExecutionTerminalPathTakesNoTreeLock() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    RecordingStore recordingStore = new RecordingStore(store);
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    schedulersToClose.add(scheduler);

    ThreadProcessorTestSupport.OpenTurnBaseline openTurn =
        ThreadProcessorTestSupport.seedOpenInputTurn(store);
    Long invocationId =
        ThreadProcessorTestSupport.seedModelInvocation(
            store,
            openTurn.threadId(),
            openTurn.turnStartEntryId(),
            openTurn.userEntryId(),
            ModelInvocationStatus.READY,
            ThreadProcessorTestSupport.plainRequest(),
            null,
            null);

    // 请求 MODEL work（READY 状态由 execution.markRunning 推进）
    store.transaction(
        tx -> {
          tx.threads().lock(openTurn.threadId());
          tx.work().request(new WorkTarget(BuiltinWorkType.MODEL, invocationId));
          return null;
        });

    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();

    ModelExecution execution =
        new ModelExecution(
            recordingStore,
            SingleModelGateway.of(
                ignored -> {
                  throw new AssertionError("unused admission");
                }),
            event -> {},
            claim,
            openTurn.threadId(),
            openTurn.turnStartEntryId(),
            1,
            false,
            List.of(),
            new ModelProcessorConfig(
                ignoredTurn -> false,
                () -> LEASE_CONFIG,
                () -> NO_RETRY,
                () -> FALLBACK_DELAY,
                IMMEDIATE_STREAM,
                null,
                providerName -> ModelHttpErrorPolicyTestFixture.DEFAULT),
            "test-provider",
            false,
            Clock.fixed(NOW, ZoneOffset.UTC),
            scheduler,
            Runnable::run,
            Runnable::run,
            ignored -> {},
            System::nanoTime,
            ToolProcessorTestSupport.testLifecycle(
                recordingStore, Clock.fixed(NOW, ZoneOffset.UTC)));

    assertTrue(execution.markRunning());

    // markRunning 事务：本 Thread -> Model -> Work，无树锁
    assertFalse(recordingStore.recordedOperations().isEmpty());
    assertEquals(
        List.of(
            "threads.lock",
            "lockModelInvocation",
            "work.lockClaimed",
            "updateModelInvocation",
            "threads.update"),
        recordingStore.recordedOperations().get(0));

    recordingStore.clearLogs();

    // 触发失败终态
    execution.finish(
        new ModelGateway.Failed(
            new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, "invalid input")));

    ModelInvocation terminalModel =
        store.transaction(tx -> builtin(store, tx).findModelInvocation(invocationId)).orElseThrow();
    assertEquals(ModelInvocationStatus.FAILED, terminalModel.status());

    // commitTerminal 事务只锁本 Thread 的 Thread/Model/Work 并完成 Work
    List<List<String>> txLogs = recordingStore.recordedOperations();
    assertFalse(txLogs.isEmpty(), "must record commitTerminal transaction");
    List<String> terminalTx = txLogs.get(txLogs.size() - 1);
    assertEquals(
        List.of(
            "threads.lock",
            "lockModelInvocation",
            "work.request",
            "work.lockClaimed",
            "updateModelInvocation",
            "threads.update",
            "work.complete"),
        terminalTx);
    assertTrue(
        txLogs.stream().flatMap(List::stream).noneMatch("threads.lockTree"::equals),
        "single-thread execution state commits must not take the tree lock");
  }

  /** 测试意图：验证 ModelExecution 的 checkpoint 事务不取执行树锁，只按 Model -> Work 顺序锁定自己的行。 */
  @Test
  void modelExecutionCheckpointTakesNoTreeLock() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    RecordingStore recordingStore = new RecordingStore(store);
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    schedulersToClose.add(scheduler);

    ThreadProcessorTestSupport.OpenTurnBaseline openTurn =
        ThreadProcessorTestSupport.seedOpenInputTurn(store);
    Long invocationId =
        ThreadProcessorTestSupport.seedModelInvocation(
            store,
            openTurn.threadId(),
            openTurn.turnStartEntryId(),
            openTurn.userEntryId(),
            ModelInvocationStatus.READY,
            ThreadProcessorTestSupport.plainRequest(),
            null,
            null);

    store.transaction(
        tx -> {
          tx.threads().lock(openTurn.threadId());
          tx.work().request(new WorkTarget(BuiltinWorkType.MODEL, invocationId));
          return null;
        });

    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();

    ModelStreamConfig flushConfig =
        new ModelStreamConfig(Duration.ofMinutes(1), 1024, 1024 * 1024, Duration.ofMinutes(1));
    ModelExecution execution =
        new ModelExecution(
            recordingStore,
            SingleModelGateway.of(
                ignored -> {
                  throw new AssertionError("unused admission");
                }),
            event -> {},
            claim,
            openTurn.threadId(),
            openTurn.turnStartEntryId(),
            1,
            false,
            List.of(),
            new ModelProcessorConfig(
                ignoredTurn -> false,
                () -> LEASE_CONFIG,
                () -> NO_RETRY,
                () -> FALLBACK_DELAY,
                flushConfig,
                null,
                providerName -> ModelHttpErrorPolicyTestFixture.DEFAULT),
            "test-provider",
            false,
            Clock.fixed(NOW, ZoneOffset.UTC),
            scheduler,
            Runnable::run,
            Runnable::run,
            ignored -> {},
            System::nanoTime,
            ToolProcessorTestSupport.testLifecycle(
                recordingStore, Clock.fixed(NOW, ZoneOffset.UTC)));

    assertTrue(execution.markRunning());
    recordingStore.clearLogs();

    execution.onEvent(new ProviderStreamEvent.TextDelta("hello "));
    execution.onEvent(new ProviderStreamEvent.TextDelta("world"));
    assertTrue(
        recordingStore.recordedOperations().isEmpty(), "deltas alone must not touch the store");

    execution.requestCheckpoint(1);

    List<List<String>> txLogs = recordingStore.recordedOperations();
    assertEquals(1, txLogs.size(), "exactly one checkpoint transaction");
    List<String> checkpointTx = txLogs.get(0);
    assertEquals(
        List.of("lockModelInvocation", "work.lockClaimed", "updateModelInvocation"),
        checkpointTx,
        "checkpoint must lock Model then Work only, with no tree lock");
  }

  /** 测试意图：Tool 终态回写保持本地锁序；finally 退出确认另开树锁事务，不将跨 Thread 结算混进终态回写。 */
  @Test
  void toolExecutionKeepsTerminalWritesLocalAndConfirmsExitInSeparateTreeTransaction()
      throws InterruptedException {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    schedulersToClose.add(fixture.scheduler);

    RecordingStore recordingStore = new RecordingStore(fixture.store);
    ClaimedWork claim =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.toApproved(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);

    ToolExecution execution =
        new ToolExecution(
            recordingStore,
            fixture.sink,
            claim,
            fixture.baseline.threadId(),
            1,
            fixture.baseline.turnStartEntryId(),
            fixture.request,
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW),
            fixture.clock,
            fixture.scheduler,
            Runnable::run,
            ignored -> {},
            ToolProcessorTestSupport.testLifecycle(recordingStore, fixture.clock),
            TestExecutionExitConfirmer.create(recordingStore, fixture.clock),
            ToolProcessorTestSupport.STABLE_MATERIALIZER);

    ToolProcessorTestSupport.FakeRun run =
        new ToolProcessorTestSupport.FakeRun(
            progress ->
                new ToolGateway.Unknown(new ToolInvocationError("REMOTE_UNCERTAIN", "uncertain")));

    recordingStore.clearLogs();
    try {
      assertEquals(ProcessResult.STARTED, execution.start(run));
      assertTrue(run.awaitExited());
      assertTrue(
          run.executionThread.join(Duration.ofSeconds(5)),
          "inspect all transactions only after real execution finally exits");

      ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
      assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());

      List<List<String>> txLogs = recordingStore.recordedOperations();
      assertFalse(txLogs.isEmpty(), "must record transactions");
      assertEquals(
          List.of(
              List.of(
                  "threads.lock",
                  "tools.lock",
                  "work.lockClaimed",
                  "tools.update",
                  "threads.update"),
              List.of(
                  "threads.lock",
                  "tools.lock",
                  "work.request",
                  "work.lockClaimed",
                  "tools.update",
                  "threads.update",
                  "work.complete"),
              List.of("threads.lock", "threads.update")),
          txLogs);
      assertTrue(
          txLogs.stream().flatMap(List::stream).noneMatch("threads.lockTree"::equals),
          "a RUNNABLE execution without incomplete joins must confirm without tree locks");
    } finally {
      try {
        execution.abandon();
      } finally {
        if (run.executionThread != null) {
          assertTrue(
              run.executionThread.join(Duration.ofSeconds(5)),
              "tool execution must exit during cleanup");
        }
      }
    }
  }

  // --- 记录 Store 装饰器 ---

  static final class RecordingStore implements HarnessStore {
    private final InMemoryBuiltinHarnessStore delegate;
    private final List<List<String>> recordedOperations = new CopyOnWriteArrayList<>();

    RecordingStore(InMemoryBuiltinHarnessStore delegate) {
      this.delegate = delegate;
    }

    List<List<String>> recordedOperations() {
      return recordedOperations;
    }

    void clearLogs() {
      recordedOperations.clear();
    }

    @Override
    public void afterCommit(Runnable action) {
      delegate.afterCommit(action);
    }

    @Override
    public long nextId() {
      return delegate.nextId();
    }

    @Override
    public <T> T transaction(Function<HarnessStore.Transaction, T> callback) {
      return delegate.transaction(
          tx -> {
            List<String> ops = new ArrayList<>();
            recordedOperations.add(ops);
            HarnessStore.Transaction proxy =
                wrap(
                    tx,
                    (call, next) -> {
                      String name = call.operation();
                      if (name.contains(".lock")
                          || name.equals("threads.findAncestorChain")
                          || name.equals("work.request")
                          || name.equals("work.complete")
                          || name.equals("work.reschedule")
                          || name.equals("lockModelInvocation")
                          || name.startsWith("update")
                          || name.endsWith(".update")) {
                        ops.add(name);
                      }
                      return next.invoke();
                    });
            return callback.apply(proxy);
          });
    }
  }
}
