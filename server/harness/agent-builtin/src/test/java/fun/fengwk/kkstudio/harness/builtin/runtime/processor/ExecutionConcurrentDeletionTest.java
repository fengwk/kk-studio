package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreCallProbe.wrap;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicyTestFixture;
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
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolExecution;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 持根树锁的合法并发深删除在 Model/Tool 执行取得本 Thread 行锁之前提交时，进程内执行必须映射 {@link
 * ProcessResult#LOST_OWNERSHIP}——不把合法缺失当作结构漂移抛出，不留下 durable 写入或实时事件，并释放本地执行资源。单 Thread
 * 状态提交不取执行树锁，因此删除点收敛到 own Thread 行锁。
 */
class ExecutionConcurrentDeletionTest {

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

  @Test
  void toolStartLosesOwnershipWhenThreadDeletedBeforeOwnThreadLock() {
    ToolExecutionFixture fixture = toolExecutionFixture();
    long versionBefore = threadVersion(fixture.rawStore, fixture.threadId);

    fixture.store.armDeletionBeforeNextThreadLock();
    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.execution.start(fixture.run));

    fixture.assertLostWithStatus(ToolInvocationStatus.READY, versionBefore);
    assertEquals(0, fixture.run.executes.get(), "the tool must never execute");
    assertEquals(1, fixture.run.closes.get(), "the run must still be released");
  }

  @Test
  void toolTerminalLosesOwnershipWhenThreadDeletedBeforeOwnThreadLock() throws Exception {
    ToolExecutionFixture fixture = toolExecutionFixture(true, null);
    long versionBefore = threadVersion(fixture.rawStore, fixture.threadId) + 1;

    // 资源逆序关闭：先 abandon，再独立有界 join；清理失败不覆盖主体失败。
    try (AutoCloseable awaitExit =
            () -> {
              if (fixture.run.executionThread != null) {
                assertTrue(
                    fixture.run.executionThread.join(Duration.ofSeconds(5)),
                    "tool execution must exit during cleanup");
              }
            };
        AutoCloseable abandon = fixture.execution::abandon) {
      assertEquals(ProcessResult.STARTED, fixture.execution.start(fixture.run));
      assertTrue(fixture.run.awaitExited());
      assertTrue(
          fixture.run.executionThread.join(Duration.ofSeconds(5)),
          "must include the actual close and exit-confirmation transaction");

      fixture.assertLostWithStatus(ToolInvocationStatus.RUNNING, versionBefore);
      assertEquals(1, fixture.run.closes.get());
      assertEquals(
          List.of(ExecutionExitState.UNCONFIRMED),
          fixture.rawStore.transaction(
              tx ->
                  tx.exits().loadUnconfirmed(fixture.threadId).stream()
                      .map(fact -> fact.state())
                      .toList()),
          "a missing Thread must not manufacture an exit confirmation");
    }
  }

  @Test
  void lateRemoteAcknowledgementAfterThreadDeletionNeitherFailsNorConfirms() throws Exception {
    // 测试意图：远端 ACK 晚于合法深删时与本地退出确认一致：事务不失败、不回写，缺失的 Thread 也不能伪造远端确认。
    Long remoteId = id(1001);
    ToolExecutionFixture fixture = toolExecutionFixture(false, remoteId);
    try (AutoCloseable awaitExit =
            () -> {
              if (fixture.run.executionThread != null) {
                assertTrue(
                    fixture.run.executionThread.join(Duration.ofSeconds(5)),
                    "tool execution must exit during cleanup");
              }
            };
        AutoCloseable abandon = fixture.execution::abandon) {
      assertEquals(ProcessResult.STARTED, fixture.execution.start(fixture.run));
      assertTrue(fixture.run.awaitExited());
      assertTrue(
          fixture.run.executionThread.join(Duration.ofSeconds(5)),
          "must include the actual close and exit-confirmation transaction");
      assertEquals(ExecutionExitState.UNCONFIRMED, executionState(fixture.rawStore, remoteId));

      fixture.store.armDeletionBeforeNextThreadLock();
      fixture.execution.remoteExecutions().confirmExit(remoteId);

      fixture.store.assertNoTransactionFailure();
      assertEquals(
          ExecutionExitState.UNCONFIRMED,
          executionState(fixture.rawStore, remoteId),
          "a missing Thread must not manufacture a remote acknowledgement");
    }
  }

  @Test
  void modelMarkRunningLosesOwnershipWhenThreadDeletedBeforeOwnThreadLock() {
    ModelExecutionFixture fixture = modelExecutionFixture(false);
    long versionBefore = threadVersion(fixture.rawStore, fixture.threadId);

    fixture.store.armDeletionBeforeNextThreadLock();
    assertFalse(fixture.execution.markRunning());
    fixture.execution.abandon();

    fixture.assertLostWithStatus(ModelInvocationStatus.READY, versionBefore);
    assertNull(modelResult(fixture.rawStore, fixture.invocationId));
  }

  @Test
  void modelSuccessCallbackLosesOwnershipWhenThreadDeletedBeforeOwnThreadLock() {
    ModelExecutionFixture fixture = modelExecutionFixture(true);
    long versionBefore = threadVersion(fixture.rawStore, fixture.threadId);

    fixture.store.armDeletionBeforeNextThreadLock();
    assertEquals(
        ProcessResult.LOST_OWNERSHIP,
        fixture.execution.finish(
            new ModelGateway.Succeeded(new ProviderCompletion(response("answer")))));

    // 该夹具只登记 RUNNING、没有进入 body；并发删除后，确定未启动的本代也不能再回写退出确认。
    fixture.execution.confirmNotStarted();
    fixture.assertLostWithStatus(ModelInvocationStatus.RUNNING, versionBefore);
    assertNull(modelResult(fixture.rawStore, fixture.invocationId));
    assertEquals(
        List.of(ExecutionExitState.UNCONFIRMED),
        fixture.rawStore.transaction(
            tx ->
                tx.exits().loadUnconfirmed(fixture.threadId).stream()
                    .map(fact -> fact.state())
                    .toList()));
  }

  private ToolExecutionFixture toolExecutionFixture() {
    return toolExecutionFixture(false, null);
  }

  /**
   * 已审批的 READY Tool 链 + 进程内 execution；{@code armInBody} 决定是否在执行体内布置「终态事务前删除 Thread」，{@code
   * remoteInBody} 非空时执行体先登记这一次远端调用。
   */
  private ToolExecutionFixture toolExecutionFixture(boolean armInBody, Long remoteInBody) {
    ToolProcessorTestSupport.Fixture support = ToolProcessorTestSupport.fixture();
    schedulersToClose.add(support.scheduler);
    ClaimedWork claim =
        ToolProcessorTestSupport.claim(
            support.store, support.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.toApproved(
        support.store, support.toolInvocationId, ToolProcessorTestSupport.NOW);
    DeletionBeforeThreadLockStore store =
        new DeletionBeforeThreadLockStore(support.store, support.baseline.threadId());
    AtomicInteger releases = new AtomicInteger();
    ToolExecution execution =
        new ToolExecution(
            store,
            support.sink,
            claim,
            support.baseline.threadId(),
            1,
            support.baseline.turnStartEntryId(),
            support.request,
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW),
            support.clock,
            support.scheduler,
            Runnable::run,
            ignored -> releases.incrementAndGet(),
            ToolProcessorTestSupport.testLifecycle(store, support.clock),
            TestExecutionExitConfirmer.create(store, support.clock),
            ToolProcessorTestSupport.STABLE_MATERIALIZER);
    ToolProcessorTestSupport.FakeRun run =
        new ToolProcessorTestSupport.FakeRun(
            progress -> {
              if (remoteInBody != null
                  && !execution
                      .remoteExecutions()
                      .tryStart(remoteInBody, EnvironmentId.of(id(1002)), "fs.read")) {
                throw new IllegalStateException("remote registration must succeed");
              }
              if (armInBody) {
                store.armDeletionBeforeNextThreadLock();
              }
              return ToolProcessorTestSupport.succeeded("call-1");
            });
    return new ToolExecutionFixture(
        support.store,
        support.sink,
        support.toolInvocationId,
        support.baseline.threadId(),
        store,
        execution,
        run,
        releases);
  }

  private record ToolExecutionFixture(
      InMemoryBuiltinHarnessStore rawStore,
      ToolProcessorTestSupport.RecordingSink sink,
      Long toolInvocationId,
      Long threadId,
      DeletionBeforeThreadLockStore store,
      ToolExecution execution,
      ToolProcessorTestSupport.FakeRun run,
      AtomicInteger releases) {

    /** LOST 语义：本地槽位释放、无实时事件、durable 状态与 Thread version 不变。 */
    void assertLostWithStatus(ToolInvocationStatus expectedStatus, long versionBefore) {
      store.assertNoTransactionFailure();
      assertEquals(1, releases.get(), "lost ownership must release the local execution slot");
      assertTrue(sink.events.isEmpty(), "no realtime event may leak");
      assertEquals(
          expectedStatus,
          ToolProcessorTestSupport.tool(rawStore, toolInvocationId).status(),
          "no durable state may be persisted");
      assertEquals(
          versionBefore, threadVersion(rawStore, threadId), "thread version must not advance");
    }
  }

  /** 一条 READY 的 Model 链 + 进程内 execution；{@code activated} 决定是否先持久化到 RUNNING。 */
  private ModelExecutionFixture modelExecutionFixture(boolean activated) {
    InMemoryBuiltinHarnessStore rawStore = new InMemoryBuiltinHarnessStore();
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    schedulersToClose.add(scheduler);
    ThreadProcessorTestSupport.OpenTurnBaseline turn =
        ThreadProcessorTestSupport.seedOpenInputTurn(rawStore);
    Long threadId = turn.threadId();
    Long invocationId =
        rawStore.transaction(
            tx -> {
              tx.threads().lock(threadId);
              Long id = tx.nextId();
              builtin(rawStore, tx)
                  .insertModelInvocation(
                      new ModelInvocation(
                          id,
                          threadId,
                          turn.turnStartEntryId(),
                          turn.userEntryId(),
                          ThreadProcessorTestSupport.plainRequest(),
                          ModelInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          null,
                          List.of(),
                          ThreadProcessorTestSupport.NOW,
                          ThreadProcessorTestSupport.NOW,
                          null,
                          null));
              tx.work().request(new WorkTarget(BuiltinWorkType.MODEL, id));
              return id;
            });
    ClaimedWork claim =
        rawStore
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();
    ModelExecutionFixture fixture =
        new ModelExecutionFixture(
            rawStore,
            new DeletionBeforeThreadLockStore(rawStore, threadId),
            threadId,
            invocationId,
            claim,
            scheduler);
    if (activated) {
      assertTrue(fixture.execution.markRunning());
    }
    return fixture;
  }

  private final class ModelExecutionFixture {

    final InMemoryBuiltinHarnessStore rawStore;
    final Long threadId;
    final Long invocationId;
    final AtomicInteger releases = new AtomicInteger();
    final List<Object> events = new CopyOnWriteArrayList<>();
    final DeletionBeforeThreadLockStore store;
    final ModelExecution execution;

    ModelExecutionFixture(
        InMemoryBuiltinHarnessStore rawStore,
        DeletionBeforeThreadLockStore store,
        Long threadId,
        Long invocationId,
        ClaimedWork claim,
        ScheduledExecutorService scheduler) {
      this.rawStore = rawStore;
      this.store = store;
      this.threadId = threadId;
      this.invocationId = invocationId;
      this.execution =
          new ModelExecution(
              store,
              SingleModelGateway.of(
                  execution -> {
                    throw new AssertionError("unused admission");
                  }),
              events::add,
              claim,
              threadId,
              ThreadProcessorTestSupport.model(rawStore, invocationId).turnStartEntryId(),
              1,
              false,
              ThreadProcessorTestSupport.plainRequest().toolBindings(),
              new ModelProcessorConfig(
                  ignoredTurn -> false,
                  () -> ThreadProcessorTestSupport.LEASE_CONFIG,
                  () -> ToolProcessorTestSupport.NO_RETRY,
                  () -> Duration.ofSeconds(1),
                  new ModelStreamConfig(Duration.ofMillis(1), 1, 1, Duration.ofMinutes(10)),
                  null,
                  providerName -> ModelHttpErrorPolicyTestFixture.DEFAULT),
              "test-provider",
              false,
              Clock.fixed(ThreadProcessorTestSupport.NOW, ZoneOffset.UTC),
              scheduler,
              Runnable::run,
              Runnable::run,
              ignored -> releases.incrementAndGet(),
              System::nanoTime,
              ToolProcessorTestSupport.testLifecycle(
                  store, Clock.fixed(ThreadProcessorTestSupport.NOW, ZoneOffset.UTC)));
    }

    /** LOST 语义：本地槽位释放、无实时事件、durable 状态与 Thread version 不变。 */
    void assertLostWithStatus(ModelInvocationStatus expectedStatus, long versionBefore) {
      store.assertNoTransactionFailure();
      assertEquals(1, releases.get(), "lost ownership must release the local execution slot");
      assertTrue(events.isEmpty(), "no realtime event may leak");
      assertEquals(
          expectedStatus, modelStatus(rawStore, invocationId), "no durable state may be persisted");
      assertEquals(
          versionBefore, threadVersion(rawStore, threadId), "thread version must not advance");
    }
  }

  private static long threadVersion(InMemoryBuiltinHarnessStore store, Long threadId) {
    return ToolProcessorTestSupport.thread(store, threadId).version();
  }

  private static ExecutionExitState executionState(
      InMemoryBuiltinHarnessStore store, Long executionId) {
    return store.transaction(tx -> tx.exits().find(executionId).orElseThrow().state());
  }

  private static ModelInvocationStatus modelStatus(
      InMemoryBuiltinHarnessStore store, Long invocationId) {
    return store
        .transaction(tx -> builtin(store, tx).findModelInvocation(invocationId))
        .orElseThrow()
        .status();
  }

  private static Object modelResult(InMemoryBuiltinHarnessStore store, Long invocationId) {
    return store
        .transaction(tx -> builtin(store, tx).findModelInvocation(invocationId))
        .orElseThrow()
        .result();
  }

  private static ProviderResponse response(String text) {
    return new ProviderResponse(
        text,
        "",
        List.of(),
        GenerationStopReason.COMPLETE,
        new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L),
        "req-1",
        null);
  }

  /**
   * 在本 Thread 行锁获取点提交并发深删除：第一次 {@code lockThread} 即视为删除事务已先提交，返回空；其后的线程读取一律返回空。 这验证单 Thread 状态提交仅凭
   * own Thread 行锁即可与 delete 线性化。夹具保留其它记录，额外验证迟到本地确认不会因 Thread 缺失而伪造退出事实。
   */
  private static final class DeletionBeforeThreadLockStore implements HarnessStore {

    private final InMemoryBuiltinHarnessStore delegate;
    private final Long deletedThreadId;
    private final AtomicInteger failedTransactions = new AtomicInteger();
    private boolean armed;
    private boolean deleted;

    DeletionBeforeThreadLockStore(InMemoryBuiltinHarnessStore delegate, Long deletedThreadId) {
      this.delegate = delegate;
      this.deletedThreadId = deletedThreadId;
    }

    /** 下一次锁定本 Thread 前提交删除；模拟删除先于单实体回写线性化。 */
    void armDeletionBeforeNextThreadLock() {
      armed = true;
    }

    /** 合法并发删除绝不能以事务异常（结构漂移 / 回滚）形式浮出。 */
    void assertNoTransactionFailure() {
      assertEquals(
          0, failedTransactions.get(), "legal concurrent deletion must not fail the transaction");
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
            try {
              return callback.apply(
                  wrap(
                      tx,
                      (call, next) -> {
                        String name = call.operation();
                        Object argument = call.argument(0);
                        if (armed
                            && name.equals("threads.lock")
                            && deletedThreadId.equals(argument)) {
                          armed = false;
                          deleted = true;
                          return Optional.empty();
                        }
                        if (deleted && deletedThreadId.equals(argument)) {
                          if (name.equals("threads.findAncestorChain")) {
                            return List.of();
                          }
                          if (name.equals("threads.find") || name.equals("threads.lock")) {
                            return Optional.empty();
                          }
                        }
                        return next.invoke();
                      }));
            } catch (RuntimeException | Error error) {
              failedTransactions.incrementAndGet();
              throw error;
            }
          });
    }
  }
}
