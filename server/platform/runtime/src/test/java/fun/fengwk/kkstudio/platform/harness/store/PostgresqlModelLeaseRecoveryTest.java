package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.mappedAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicyTestFixture;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelAttemptFailure;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelStreamConfig;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 真实 PostgreSQL 上的 Model 租约失联恢复验收：跨实例沿用同一 durable attempt/retryAt 预算，下一个实例只能在到期时 claim，预算耗尽前
 * 不得重置计数、不得重放 Provider，耗尽后如实 FAILED；已提交结果在重启后复用、不重复写 Entry。
 *
 * <p>数据库时钟是 claim / due / expiry 的唯一权威：测试只改写持久化行的 {@code available_at} / {@code lease_until}
 * 来跨越到期边界，不依赖 JVM sleep。
 */
class PostgresqlModelLeaseRecoveryTest {

  private static final Duration LEASE = Duration.ofSeconds(30);
  private static final Duration RETRY_DELAY = Duration.ofMinutes(5);

  private HarnessStore store;
  private JdbcTemplate jdbc;
  private ScheduledExecutorService scheduler;
  private CountingModelGateway modelGateway;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    scheduler = Executors.newSingleThreadScheduledExecutor();
    modelGateway = new CountingModelGateway();
  }

  @AfterEach
  void tearDown() {
    scheduler.shutdownNow();
  }

  /**
   * RUNNING 尝试的租约失联由实例 A 恢复为 READY 并保留 durable attempt/retryAt；到期前任何实例都不可 claim；实例 B 在预算耗尽时
   * FAILED，且 failedAttempts 前缀与 attempt 计数不被重置。
   */
  @Test
  void expiredRunningModelRecoveryKeepsDurableBudgetUntilInstanceExhaustsIt() {
    StoreTestSupport.TurnBaseline turn = StoreTestSupport.seedTurnBaseline(store);
    Long modelId = seedRunningModel(turn);
    WorkTarget modelTarget = new WorkTarget(BuiltinWorkType.MODEL, modelId);
    WorkTarget threadTarget = new WorkTarget(WorkTargetType.THREAD, turn.threadId());
    requestWork(modelTarget, turn.threadId());

    InvocationRetryPolicy policy = retryOnce();
    ModelProcessor instanceA = newModelProcessor(policy);
    ClaimedWork claimA = claimModel(UUID.randomUUID()).orElseThrow();
    assertEquals(ProcessResult.RESCHEDULED, instanceA.process(claimA));

    // 预算未被重置：RUNNING 的已确认启动记为一次已消耗 attempt，持久 attempt 保持 1，retryAt 由策略 delay 推导。
    ModelInvocation afterA = findModel(modelId);
    assertEquals(ModelInvocationStatus.READY, afterA.status());
    assertEquals(1, afterA.attempt());
    assertEquals(1, afterA.failedAttempts().size());
    ModelAttemptFailure firstFailure = afterA.failedAttempts().getFirst();
    assertEquals(1, firstFailure.attempt());
    assertEquals(firstFailure.failedAt().plus(RETRY_DELAY), firstFailure.retryAt());
    assertEquals(0, modelGateway.startCalls(), "recovery must never replay the Provider");

    // durable retryAt 之前到期边界不满足：reschedule 已释放租约且 available_at 仍在未来。
    Work rescheduled = findWork(modelTarget).orElseThrow();
    assertNull(rescheduled.leaseToken());
    assertTrue(claimModel(UUID.randomUUID()).isEmpty(), "not due before retryAt");
    // Work uses the reschedule statement's clock, not the earlier failure audit timestamp.
    assertTrue(!rescheduled.availableAt().isBefore(firstFailure.retryAt()));
    assertEquals(1, findModel(modelId).attempt(), "budget must not change between dispatches");

    // 到期后由另一实例 claim：与实例 A 无内存共享，只能读同一 durable 预算。
    forceDue(modelTarget);
    ClaimedWork claimB = claimModel(UUID.randomUUID()).orElseThrow();
    assertEquals(modelId, claimB.target().id());
    markModelRunning(turn, modelId);
    ModelInvocation running = findModel(modelId);
    assertEquals(ModelInvocationStatus.RUNNING, running.status());
    assertEquals(2, running.attempt());
    assertEquals(
        1, running.failedAttempts().size(), "durable budget survived the instance handoff");

    // 实例 B 的本地执行同样失联；预算已到上限，恢复必须如实 FAILED 而不是再次重试。
    forceLeaseExpired(modelTarget);
    ClaimedWork claimC = claimModel(UUID.randomUUID()).orElseThrow();
    ModelProcessor instanceB = newModelProcessor(policy);
    assertEquals(ProcessResult.TERMINATED, instanceB.process(claimC));

    ModelInvocation failed = findModel(modelId);
    assertEquals(ModelInvocationStatus.FAILED, failed.status());
    assertEquals(2, failed.attempt());
    assertEquals(
        1, failed.failedAttempts().size(), "exhaustion must not re-charge nor reset attempts");
    assertEquals(ProviderErrorKind.TRANSIENT, failed.error().kind());
    assertEquals(0, modelGateway.startCalls(), "recovery must never replay the Provider");
    assertTrue(findWork(modelTarget).isEmpty(), "MODEL work completes on terminal recovery");
    assertTrue(findWork(threadTarget).isPresent(), "exhausted recovery wakes THREAD");
  }

  /** 已提交（SUCCEEDED + resultEntryId 已链接）的模型结果在重启 claim 时被直接复用：不重放 Provider、不重复写 Entry。 */
  @Test
  void committedModelResultIsReusedOnRestartWithoutDuplicateEntry() {
    StoreTestSupport.TurnBaseline turn = StoreTestSupport.seedTurnBaseline(store);
    Long modelId = seedSucceededMaterializedModel(turn);
    WorkTarget modelTarget = new WorkTarget(BuiltinWorkType.MODEL, modelId);
    requestWork(modelTarget, turn.threadId());

    Long headBefore =
        store.transaction(tx -> tx.threads().find(turn.threadId()).orElseThrow().headEntryId());
    EntryPath before = loadPath(headBefore);
    long entriesBefore = before.entries().size();

    // 用不暴露私有端口的 HarnessStore façade 验证真实处理路径。
    ModelProcessor instance = newModelProcessor(retryOnce(), forwardingHarnessStore(store));
    assertEquals(
        ProcessResult.TERMINATED, instance.process(claimModel(UUID.randomUUID()).orElseThrow()));

    ModelInvocation reused = findModel(modelId);
    assertEquals(ModelInvocationStatus.SUCCEEDED, reused.status());
    assertNotNull(reused.resultEntryId());
    assertEquals(
        entriesBefore, loadPath(headBefore).entries().size(), "restart must not append entries");
    assertEquals(
        headBefore,
        store.transaction(tx -> tx.threads().find(turn.threadId()).orElseThrow().headEntryId()));
    assertEquals(0, modelGateway.startCalls(), "committed result must not re-run the Provider");
    assertTrue(findWork(modelTarget).isEmpty());
    assertTrue(findWork(new WorkTarget(WorkTargetType.THREAD, turn.threadId())).isEmpty());
  }

  private InvocationRetryPolicy retryOnce() {
    return new InvocationRetryPolicy(
        1, InvocationRetryBackoffStrategy.FIXED, RETRY_DELAY, RETRY_DELAY);
  }

  private ModelProcessor newModelProcessor(InvocationRetryPolicy policy) {
    return newModelProcessor(policy, store);
  }

  private ModelProcessor newModelProcessor(
      InvocationRetryPolicy policy, HarnessStore processorStore) {
    return new ModelProcessor(
        processorStore,
        modelGateway,
        event -> {},
        new ModelProcessorConfig(
            ignoredTurn -> false,
            () -> new ProcessorLeaseConfig(LEASE, Duration.ofSeconds(5)),
            () -> policy,
            () -> Duration.ofSeconds(5),
            ModelStreamConfig.DEFAULT,
            null,
            providerName -> ModelHttpErrorPolicyTestFixture.DEFAULT),
        Clock.systemUTC(),
        scheduler,
        Runnable::run,
        Runnable::run,
        ExecutionExitTestSupport.lifecycle(processorStore, Clock.systemUTC()));
  }

  /** 只转发核心 HarnessStore 操作；Driver 私有视图仍从底层事务解析。 */
  private static HarnessStore forwardingHarnessStore(HarnessStore delegate) {
    return new HarnessStore() {
      @Override
      public long nextId() {
        return delegate.nextId();
      }

      @Override
      public <T> T transaction(Function<HarnessStore.Transaction, T> callback) {
        return delegate.transaction(callback);
      }

      @Override
      public void afterCommit(Runnable action) {
        delegate.afterCommit(action);
      }
    };
  }

  /** 在开放 TURN_START 之后追加 USER Entry 并推进 Thread head。 */
  private Long seedUserEntry(StoreTestSupport.TurnBaseline turn) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(turn.threadId()).orElseThrow();
          Long id = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      id,
                      turn.sessionId(),
                      turn.turnStartEntryId(),
                      StoreTestSupport.userMessagePayload(),
                      T2));
          tx.threads().update(thread.advanceHead(id, T2));
          return id;
        });
  }

  private Long seedReadyModel(StoreTestSupport.TurnBaseline turn, Long requestHeadEntryId) {
    return store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId()).orElseThrow();
          Long id = tx.nextId();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      id,
                      turn.threadId(),
                      turn.turnStartEntryId(),
                      requestHeadEntryId,
                      modelRequest(),
                      ModelInvocationStatus.READY,
                      0,
                      null,
                      null,
                      null,
                      null,
                      List.of(),
                      T2,
                      T2,
                      null,
                      null));
          return id;
        });
  }

  private Long seedRunningModel(StoreTestSupport.TurnBaseline turn) {
    Long modelId = seedReadyModel(turn, seedUserEntry(turn));
    store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId()).orElseThrow();
          builtin(store, tx)
              .updateModelInvocation(
                  builtin(store, tx).lockModelInvocation(modelId).orElseThrow().markRunning(T3));
          return null;
        });
    return modelId;
  }

  /** SUCCEEDED + resultEntryId 已链接的终态模型，其 assistant Entry 已物化进历史。 */
  private Long seedSucceededMaterializedModel(StoreTestSupport.TurnBaseline turn) {
    Long modelId = seedReadyModel(turn, seedUserEntry(turn));
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(turn.threadId()).orElseThrow();
          var response = StoreTestSupport.assistantResponse();
          builtin(store, tx)
              .updateModelInvocation(
                  builtin(store, tx).lockModelInvocation(modelId).orElseThrow().markRunning(T3));
          builtin(store, tx)
              .updateModelInvocation(
                  builtin(store, tx)
                      .lockModelInvocation(modelId)
                      .orElseThrow()
                      .succeed(response, null, T3));
          Long assistantId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      turn.sessionId(),
                      thread.headEntryId(),
                      mappedAssistant(modelRequest(), response, T3),
                      T3));
          builtin(store, tx)
              .updateModelInvocation(
                  builtin(store, tx)
                      .lockModelInvocation(modelId)
                      .orElseThrow()
                      .attachResultEntry(assistantId, T3));
          tx.threads().update(thread.advanceHead(assistantId, T3));
          return null;
        });
    return modelId;
  }

  /** READY -&gt; RUNNING(attempt + 1)，模拟恢复后实例真正发起的下一次尝试。 */
  private void markModelRunning(StoreTestSupport.TurnBaseline turn, Long modelId) {
    store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId()).orElseThrow();
          builtin(store, tx)
              .updateModelInvocation(
                  builtin(store, tx).lockModelInvocation(modelId).orElseThrow().markRunning(T4));
          return null;
        });
  }

  private void requestWork(WorkTarget target, Long ownerThreadId) {
    store.transaction(
        tx -> {
          tx.threads().lock(ownerThreadId).orElseThrow();
          tx.work().request(target);
          return null;
        });
  }

  private Optional<ClaimedWork> claimModel(UUID token) {
    return store.transaction(tx -> tx.work().claimNext(BuiltinWorkType.MODEL, token, LEASE, null));
  }

  private ModelInvocation findModel(Long modelId) {
    return store.transaction(tx -> builtin(store, tx).findModelInvocation(modelId)).orElseThrow();
  }

  private Optional<Work> findWork(WorkTarget target) {
    return store.transaction(tx -> tx.work().find(target));
  }

  private EntryPath loadPath(Long headEntryId) {
    return store.transaction(tx -> tx.entries().loadPath(headEntryId));
  }

  /** 直接改写持久化 available_at，跨越数据库时钟域的到期边界（无 JVM sleep）。 */
  private void forceDue(WorkTarget target) {
    assertEquals(
        1,
        jdbc.update(
            """
            update durable_work
            set available_at = statement_timestamp() - interval '1 second'
            where target_kind = ? and target_id = ?
            """,
            target.type().value(),
            target.id()));
  }

  /** 直接改写持久化 lease_until，令另一实例可 claim 一个仍被并发持有的租约。 */
  private void forceLeaseExpired(WorkTarget target) {
    assertEquals(
        1,
        jdbc.update(
            """
            update durable_work
            set lease_until = statement_timestamp() - interval '1 second'
            where target_kind = ? and target_id = ?
            """,
            target.type().value(),
            target.id()));
  }

  /** 恢复路径唯一允许出现的 Gateway 交互是 0 次：任何 replay 都会让计数断言失败。 */
  private static final class CountingModelGateway extends SingleModelGateway {

    private final AtomicInteger startCalls = new AtomicInteger();

    private int startCalls() {
      return startCalls.get();
    }

    @Override
    public Admission admit(Execution execution) {
      startCalls.incrementAndGet();
      return new ModelGateway.Busy(Duration.ofSeconds(5));
    }
  }
}
