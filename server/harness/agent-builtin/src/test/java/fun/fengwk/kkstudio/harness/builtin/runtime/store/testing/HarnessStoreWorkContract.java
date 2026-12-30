package fun.fengwk.kkstudio.harness.builtin.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.mappedAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.siblingRoot;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolInvocation;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.interaction.EnvironmentToolWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWait;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Work mailbox 协议：target 存在性、立即唤醒、due 排序、lease fence 与 rollback。
 *
 * <p>所有时间断言都表达为「权威时间域」不变量：权威时间是事务的 {@link HarnessStore.Transaction#now()}（内存实现为测试时钟，
 * 生产实现为数据库时钟），{@link #authorityNow()} 返回同一时间域的参照。契约不假设任何 JVM 绝对时刻，因此 accept（{@link
 * HarnessStore.Transaction#requestWork}）总是「立即」，而未来重试只能通过 {@link
 * HarnessStore.Transaction#rescheduleWork} 的相对 {@link Duration} 表达。
 */
public abstract class HarnessStoreWorkContract {

  /**
   * claim / renew 使用的标准租约时长。
   *
   * <p>契约只约束「lease 覆盖权威时间 + duration」，不约束绝对 deadline：生产权威时间是数据库时钟，测试不得用 JVM 绝对时间反推。
   */
  protected static final Duration CLAIM_LEASE = Duration.ofMinutes(10);

  protected HarnessStore store;

  @BeforeEach
  void setUp() {
    store = createStore();
  }

  protected abstract HarnessStore createStore();

  /**
   * 实现用于 Work 排期的权威时间域「此刻」快照：内存实现返回测试注入的时钟（它同时就是调用方传入的 {@code now}），生产实现返回数据库时钟。
   *
   * <p>契约只把它当作该时间域的参照，既不假设它等于任何 JVM 绝对时刻，也不假设它能被 JVM 侧推进。
   */
  protected abstract Instant authorityNow();

  /**
   * 让 target 当前 lease 在各自权威时间域内确定过期。
   *
   * <p>PostgreSQL 直接改写持久化行的 lease deadline，内存实现改写内存 lease deadline；两者都不依赖 JVM 与数据库的时钟关系。
   */
  protected abstract void expireLease(WorkTarget target);

  /**
   * 让 target 当前 Work 在各自权威时间域内确定 due，且不改动 wakeVersion 与 lease。
   *
   * <p>PostgreSQL 直接改写持久化行的 available_at，内存实现改写内存 available_at；两者都不依赖 JVM 与数据库的时钟关系。
   */
  protected abstract void forceWorkAvailable(WorkTarget target);

  /**
   * 让 target 的 available_at 落在权威时间域「此刻」加 {@code delay}（可为负，表示已到期的过去时刻）。
   *
   * <p>PostgreSQL 直接改写持久化行的 available_at，内存实现改写内存 available_at；两者都不依赖 JVM 与数据库的时钟关系。
   */
  protected abstract void forceWorkAvailableAfter(WorkTarget target, Duration delay);

  /**
   * 为环境播种「任意节点持有有效 READY 连接租约」事实：环境已上线，其待领取工具有可路由的承接节点。
   *
   * <p>实现必须在各自权威时间域内给出租约（远长于测试跨度）。内存实现用 READY 租约谓词表达，生产实现改写 {@code environment_connection} 行。
   */
  protected abstract void seedReadyEnvironmentLease(EnvironmentId environmentId);

  /** 让环境的 READY 连接租约在权威时间域内失效（自然到期或离开 READY），表征环境离线。 */
  protected abstract void expireReadyEnvironmentLease(EnvironmentId environmentId);

  protected ClaimedWork claimNext(WorkTargetType type) {
    return store
        .transaction(tx -> tx.work().claimNext(type, UUID.randomUUID(), CLAIM_LEASE, null))
        .orElseThrow();
  }

  /** 在权威时间域「此刻」为 target 请求一次立即 wake（accept 路径）。 */
  private void requestWork(WorkTarget target) {
    requestWork(target, null);
  }

  private void requestWork(WorkTarget target, EnvironmentId requiredEnvironmentId) {
    inTransaction(
        store,
        tx -> {
          lockWorkOwner(tx, target);
          tx.work().request(target, requiredEnvironmentId);
        });
  }

  private WorkTarget seedJobWork(Long threadId, Long turnStartEntryId) {
    return store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          var job =
              new ShellJob(
                  tx.nextId(),
                  threadId,
                  turnStartEntryId,
                  WAITING_ENVIRONMENT,
                  "call",
                  "Build",
                  "{}",
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  T1,
                  T1,
                  null,
                  null,
                  T1.plusSeconds(3600));
          assertEquals(ShellJobLimits.Admission.ACCEPTED, tx.shellJobs().insert(job));
          var target = new WorkTarget(WorkTargetType.JOB, job.id());
          tx.work().request(target, WAITING_ENVIRONMENT);
          return target;
        });
  }

  @Test
  void shellJobLocksFollowToolsAndPrecedeWork() {
    var tool = seedTool(store);
    Long turn =
        store.transaction(tx -> tx.tools().find(tool.toolId())).orElseThrow().turnStartEntryId();
    var target = seedJobWork(tool.threadId(), turn);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(tool.threadId()).orElseThrow();
          tx.tools().lock(tool.toolId()).orElseThrow();
          tx.shellJobs().lockForUpdate(target.id()).orElseThrow();
          tx.work().lock(target).orElseThrow();
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(tool.threadId()).orElseThrow();
          tx.work().lock(target).orElseThrow();
          assertThrows(
              IllegalStateException.class, () -> tx.shellJobs().lockForUpdate(target.id()));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(tool.threadId()).orElseThrow();
          tx.shellJobs().lockForUpdate(target.id()).orElseThrow();
          assertThrows(IllegalStateException.class, () -> tx.tools().lock(tool.toolId()));
        });
  }

  @Test
  void equalDueThreadsAreClaimedByAscendingId() {
    var low = new WorkTarget(WorkTargetType.THREAD, seedThreadBaseline(store).threadId());
    var high = new WorkTarget(WorkTargetType.THREAD, seedThreadBaseline(store).threadId());
    assertTrue(low.id() < high.id());
    Instant due = authorityNow().minusSeconds(60);
    for (var target : List.of(high, low)) {
      inTransaction(
          store,
          tx -> {
            lockWorkOwner(tx, target);
            tx.work().requestAt(target, due);
          });
    }
    for (var target : List.of(low, high)) {
      assertEquals(
          due, store.transaction(tx -> tx.work().find(target)).orElseThrow().availableAt());
    }
    assertEquals(low, claimNext(WorkTargetType.THREAD).target());
    assertEquals(high, claimNext(WorkTargetType.THREAD).target());
  }

  protected record SeededTool(Long threadId, Long modelId, Long toolId) {}

  protected SeededTool seedTool(HarnessStore store) {
    TurnBaseline baseline = seedTurnBaseline(store);
    ModelRequestSpec requestSpec = succeededRequest();
    ProviderResponse response = assistantResponse("call-1");
    return store.transaction(
        tx -> {
          Long modelId = tx.nextId();
          Long toolId = tx.nextId();
          Long userEntryId = tx.nextId();
          Long assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      userEntryId,
                      baseline.sessionId(),
                      baseline.turnStartEntryId(),
                      userMessagePayload(),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      baseline.sessionId(),
                      userEntryId,
                      mappedAssistant(requestSpec, response, T1),
                      T1));
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      modelId,
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      requestSpec,
                      ModelInvocationStatus.READY,
                      0,
                      null,
                      null,
                      null,
                      null,
                      List.of(),
                      T1,
                      T1,
                      null,
                      null));
          ModelInvocation model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx)
              .updateModelInvocation(model.succeed(response, model.streamCheckpoint(), T1));
          model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.attachResultEntry(assistantEntryId, T1));
          ToolInvocation tool =
              toolInvocation(
                  toolId,
                  baseline.threadId(),
                  baseline.turnStartEntryId(),
                  assistantEntryId,
                  0,
                  "call-1",
                  ToolInvocationStatus.READY,
                  T1);
          tx.tools().insert(List.of(tool));
          return new SeededTool(baseline.threadId(), modelId, toolId);
        });
  }

  private boolean deleteWork(WorkTarget target) {
    return store.transaction(
        tx -> {
          lockWorkOwner(tx, target);
          return tx.work().delete(target);
        });
  }

  private void lockWorkOwner(HarnessStore.Transaction tx, WorkTarget target) {
    Long threadId;
    if (WorkTargetType.THREAD.equals(target.type())) {
      threadId = target.id();
    } else if (BuiltinWorkType.MODEL.equals(target.type())) {
      threadId = builtin(store, tx).findModelInvocation(target.id()).orElseThrow().threadId();
    } else {
      threadId = tx.tools().find(target.id()).orElseThrow().threadId();
    }
    tx.threads().lock(threadId).orElseThrow();
  }

  @Test
  void requestWorkRequiresAnExistingTarget() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> tx.work().request(new WorkTarget(WorkTargetType.THREAD, TestIds.id(1)))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> tx.work().request(new WorkTarget(BuiltinWorkType.MODEL, TestIds.id(1)))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> tx.work().request(new WorkTarget(WorkTargetType.TOOL, TestIds.id(1)))));
  }

  @Test
  void requestAndDeleteWorkRequireTheOwningThreadLock() {
    TurnBaseline baseline = seedTurnBaseline(store);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  modelInvocation(
                      TestIds.id(1),
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      ModelInvocationStatus.READY,
                      null,
                      T1));
        });
    WorkTarget threadTarget = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    WorkTarget modelTarget = new WorkTarget(BuiltinWorkType.MODEL, TestIds.id(1));

    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(store, tx -> tx.work().request(threadTarget)));
    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(store, tx -> tx.work().request(modelTarget)));

    requestWork(threadTarget);
    requestWork(modelTarget);
    assertThrows(
        IllegalStateException.class, () -> store.transaction(tx -> tx.work().delete(threadTarget)));
    assertThrows(
        IllegalStateException.class, () -> store.transaction(tx -> tx.work().delete(modelTarget)));
    assertTrue(deleteWork(threadTarget));
    assertTrue(deleteWork(modelTarget));
  }

  @Test
  void lockOrderRejectsThreadAfterModelAndDescendingWorkTargets() {
    TurnBaseline baseline = seedTurnBaseline(store);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  modelInvocation(
                      TestIds.id(1),
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      ModelInvocationStatus.READY,
                      null,
                      T1));
        });
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  builtin(store, tx).lockModelInvocation(TestIds.id(1)).orElseThrow();
                  tx.threads().lock(baseline.threadId());
                  return null;
                }));

    Long higherThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(siblingRoot(id, baseline.sessionId(), baseline.rootEntryId(), "sibling"));
              return id;
            });
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().lock(higherThreadId).orElseThrow();
          assertEquals(
              baseline.threadId(), tx.threads().lock(baseline.threadId()).orElseThrow().id());
          return null;
        });
    store.transaction(
        tx -> {
          tx.threads().lock(higherThreadId).orElseThrow();
          assertThrows(IllegalStateException.class, () -> tx.threads().lock(baseline.threadId()));
          return null;
        });
    WorkTarget lower = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    WorkTarget higher = new WorkTarget(WorkTargetType.THREAD, higherThreadId);
    requestWork(lower);
    requestWork(higher);
    store.transaction(
        tx -> {
          tx.work().lock(higher).orElseThrow();
          assertThrows(IllegalStateException.class, () -> tx.work().lock(lower));
          return null;
        });
  }

  @Test
  void workDurationArgumentsRejectSubMillisecondPrecision() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD,
                            UUID.randomUUID(),
                            CLAIM_LEASE.plusNanos(1),
                            null)));

    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .orElseThrow();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.work().renew(claim, CLAIM_LEASE.plusNanos(1));
                  return null;
                }));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.work().reschedule(claim, Duration.ofMillis(1).plusNanos(1));
                  return null;
                }));
    // 负 delay 必须被拒绝，且失败不改变 lease（随后仍可锁定）。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.work().reschedule(claim, Duration.ofMillis(-1));
                  return null;
                }));
    assertTrue(store.transaction(tx -> tx.work().lockClaimed(claim)).isPresent());
  }

  /** 零 delay 是合法的「立即重排」：清除 lease 并把 availableAt 设为权威此刻，随即可以 claim。 */
  @Test
  void rescheduleWorkAcceptsZeroDelayAsImmediate() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    inTransaction(store, tx -> tx.work().reschedule(claim, Duration.ZERO));
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(1L, work.wakeVersion());
    assertNull(work.leaseToken());
    assertEquals(1L, claimNext(WorkTargetType.THREAD).claimedWakeVersion());
  }

  @Test
  void requestWorkInsertsAnImmediatelyAvailableInitialWake() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(1L, work.wakeVersion());
    assertNull(work.leaseToken());
    assertNull(work.leaseUntil());
    // accept 表示「立即」：无需 JVM 侧推进时钟，权威时间域此刻即可 claim。
    assertEquals(1L, claimNext(WorkTargetType.THREAD).claimedWakeVersion());
  }

  @Test
  void requestWorkIncrementsWakeVersionAndPullsAvailableAtForward() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    // 一次相对延迟的重试把 Work 推到权威时间之后：此刻不可 claim。
    inTransaction(store, tx -> tx.work().reschedule(claim, Duration.ofHours(1)));
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isEmpty());
    // 新的 wake 仍表示「立即」：把 availableAt 拉回权威时间并递增 wakeVersion。
    requestWork(target);
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(2L, work.wakeVersion());
    assertEquals(2L, claimNext(WorkTargetType.THREAD).claimedWakeVersion());
  }

  @Test
  void claimNextWorkConsidersOnlyTheRequestedTargetType() {
    TurnBaseline baseline = seedTurnBaseline(store);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          builtin(store, tx)
              .insertModelInvocation(
                  modelInvocation(
                      TestIds.id(1),
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      ModelInvocationStatus.READY,
                      null,
                      T1));
        });
    WorkTarget threadTarget = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    WorkTarget modelTarget = new WorkTarget(BuiltinWorkType.MODEL, TestIds.id(1));
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(threadTarget);
          tx.work().request(modelTarget);
        });
    ClaimedWork claimed = claimNext(WorkTargetType.THREAD);
    assertEquals(threadTarget, claimed.target());
    Work modelWork = store.transaction(tx -> tx.work().find(modelTarget)).orElseThrow();
    assertNull(modelWork.leaseToken());
  }

  /**
   * claim 候选按 (availableAt, targetId) 升序确定性选取。
   *
   * <p>三个 Work 都先立即 wake，再各自用不同相对 delay 重排，从而在权威时间域内构造确定的不同 availableAt；覆盖「未来重试」 不被跳过。
   */
  @Test
  void claimNextWorkIsOrderedByAvailableAtThenTargetId() {
    Baseline baseline = seedThreadBaseline(store);
    Long thread2 =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      siblingRoot(id, baseline.sessionId(), baseline.rootEntryId(), "sibling-2"));
              return id;
            });
    Long thread3 =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      siblingRoot(id, baseline.sessionId(), baseline.rootEntryId(), "sibling-3"));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().lock(thread2).orElseThrow();
          tx.threads().lock(thread3).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread2));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread3));
        });
    // 在权威时间域内制造确定的过去 due 顺序：baseline(-11s) < thread3(-10s) < thread2(-5s)。
    forceWorkAvailableAfter(
        new WorkTarget(WorkTargetType.THREAD, baseline.threadId()), Duration.ofSeconds(-11));
    forceWorkAvailableAfter(
        new WorkTarget(WorkTargetType.THREAD, thread3), Duration.ofSeconds(-10));
    forceWorkAvailableAfter(new WorkTarget(WorkTargetType.THREAD, thread2), Duration.ofSeconds(-5));

    assertEquals(baseline.threadId(), claimNext(WorkTargetType.THREAD).target().id());
    assertEquals(thread3, claimNext(WorkTargetType.THREAD).target().id());
    assertEquals(thread2, claimNext(WorkTargetType.THREAD).target().id());
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isEmpty());
  }

  @Test
  void claimNextWorkRequiresAvailableTimeAndFreeOrExpiredLease() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    // 一次 claim + 相对延迟 reschedule 把 Work 推到权威时间之后。
    ClaimedWork scheduled = claimNext(WorkTargetType.THREAD);
    inTransaction(store, tx -> tx.work().reschedule(scheduled, Duration.ofHours(1)));
    // 尚未可用
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isEmpty());
    // 权威时间域内到期后可 claim
    forceWorkAvailable(target);
    ClaimedWork claimed =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .orElseThrow();
    // 活跃 lease 阻塞其他 claim
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isEmpty());
    // lease 在权威时间域内过期后，可用新 token reclaim
    expireLease(target);
    ClaimedWork reclaimed =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .orElseThrow();
    assertNotEquals(claimed.leaseToken(), reclaimed.leaseToken());
    assertEquals(1L, reclaimed.claimedWakeVersion());
  }

  @Test
  void lostWakeSurvivesOldCompletion() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    // 在 lease 持有期间发生新的 wake
    requestWork(target);
    // 过期的 completion 仅清掉 lease，保留 row
    Optional<Work> kept = store.transaction(tx -> tx.work().complete(claim));
    assertTrue(kept.isPresent());
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(2L, work.wakeVersion());
    assertNull(work.leaseToken());
    assertNull(work.leaseUntil());
    // 较新的 wake 仍可被 claim
    assertEquals(2L, claimNext(WorkTargetType.THREAD).claimedWakeVersion());
  }

  @Test
  void completeWorkDeletesTheRowWhenNoNewerWakeExists() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    assertTrue(store.transaction(tx -> tx.work().complete(claim)).isEmpty());
    assertTrue(store.<Boolean>transaction(tx -> tx.work().find(target).isEmpty()));
  }

  @Test
  void completeWorkOnMissingRowThrowsLostOwnership() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    store.transaction(tx -> tx.work().complete(claim));
    // row 已消失，ownership 无法验证，属于 lost ownership，绝不静默接受
    assertThrows(
        IllegalStateException.class, () -> store.transaction(tx -> tx.work().complete(claim)));
    // 对从未存在 work 的 target 的 claim 也是 lost ownership
    WorkTarget never = new WorkTarget(WorkTargetType.THREAD, TestIds.id(42));
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx ->
                    tx.work()
                        .complete(
                            new ClaimedWork(
                                never, 1L, UUID.randomUUID(), authorityNow().plusSeconds(60)))));
  }

  @Test
  void completeWorkRejectsStaleTokenAndFutureClaimedVersion() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx ->
                    tx.work()
                        .complete(
                            new ClaimedWork(
                                target,
                                claim.claimedWakeVersion(),
                                UUID.randomUUID(),
                                claim.leaseUntil()))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx ->
                    tx.work()
                        .complete(
                            new ClaimedWork(
                                target,
                                claim.claimedWakeVersion() + 1,
                                claim.leaseToken(),
                                claim.leaseUntil()))));
  }

  /** 测试意图：renew 只在目标时点严格晚于现有 lease 时延展 deadline 并保留 token；不缩短（返回 false）且不改动 row。 */
  @Test
  void renewWorkExtendsTheActiveLeaseWithoutShorteningIt() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    Instant before = claim.leaseUntil();

    // 目标时点未超过现有 lease：保持不变并返回 false，避免把更长的 lease 缩短。
    boolean shortened = store.transaction(tx -> tx.work().renew(claim, Duration.ofSeconds(1)));
    assertFalse(shortened);
    assertEquals(
        before, store.transaction(tx -> tx.work().find(target)).orElseThrow().leaseUntil());

    // 目标时点严格晚于现有 lease：延展并保留 token。
    boolean extended =
        store.transaction(tx -> tx.work().renew(claim, CLAIM_LEASE.plusSeconds(120)));
    assertTrue(extended);
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertTrue(work.leaseUntil().isAfter(before));
    assertEquals(claim.leaseToken(), work.leaseToken());
  }

  @Test
  void renewWorkRejectsStaleTokenAndExpiredLease() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    // 错误的 token
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx ->
                    tx.work()
                        .renew(
                            new ClaimedWork(
                                target,
                                claim.claimedWakeVersion(),
                                UUID.randomUUID(),
                                claim.leaseUntil()),
                            CLAIM_LEASE.plusSeconds(60))));
    // lease 在权威时间域内过期后再 renew 是 lost lease
    expireLease(target);
    assertThrows(
        IllegalArgumentException.class,
        () -> inTransaction(store, tx -> tx.work().renew(claim, CLAIM_LEASE.plusSeconds(60))));
  }

  @Test
  void rescheduleWorkSetsAvailableAtToAuthorityTimePlusDelayAndClearsTheLease() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    Instant before = authorityNow();
    Duration delay = Duration.ofMinutes(30);
    inTransaction(store, tx -> tx.work().reschedule(claim, delay));
    Instant after = authorityNow();
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(1L, work.wakeVersion());
    assertNull(work.leaseToken());
    assertNull(work.leaseUntil());
    // availableAt = 权威时间 + delay：严格晚于重排时刻，且权威时间域此刻仍不可 claim。
    assertFalse(work.availableAt().isBefore(before.plus(delay)));
    assertFalse(work.availableAt().isAfter(after.plus(delay)));
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isEmpty());
    // 权威时间域内到期后即可 claim。
    forceWorkAvailable(target);
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isPresent());
  }

  @Test
  void rescheduleWithStaleClaimPullsAvailableAtForwardAndKeepsTheNewWake() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    requestWork(target);
    // 过期 claim 的 reschedule：lease 清掉，保留 wakeVersion 2；availableAt 取 min，不会把更新的 wake 推后。
    inTransaction(store, tx -> tx.work().reschedule(claim, Duration.ofMinutes(30)));
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(2L, work.wakeVersion());
    assertNull(work.leaseToken());
    assertEquals(2L, claimNext(WorkTargetType.THREAD).claimedWakeVersion());
  }

  @Test
  void rescheduleWorkRejectsStaleToken() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx ->
                    tx.work()
                        .reschedule(
                            new ClaimedWork(
                                target,
                                claim.claimedWakeVersion(),
                                UUID.randomUUID(),
                                claim.leaseUntil()),
                            Duration.ofSeconds(1))));
  }

  @Test
  void workMutationsRollBackWithTheTransaction() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    assertThrows(
        RuntimeException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.work().claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null);
                  throw new IllegalStateException("boom");
                }));
    // 失败事务中的 lease 不可见
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertNull(work.leaseToken());
    assertNull(work.leaseUntil());
    // 同一 row 之后仍可被 claim
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isPresent());
  }

  @Test
  void findAndLockWorkReturnEmptyForMissingTargets() {
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, TestIds.id(1));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().find(target).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().lock(target).isEmpty()));
  }

  @Test
  void lockClaimedWorkReturnsTheCurrentWorkWhileOwnershipIsValid() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    Work work = store.transaction(tx -> tx.work().lockClaimed(claim)).orElseThrow();
    assertEquals(target, work.target());
    assertEquals(1L, work.wakeVersion());
    assertEquals(claim.leaseToken(), work.leaseToken());
    assertEquals(claim.leaseUntil(), work.leaseUntil());
  }

  @Test
  void lockClaimedWorkReturnsEmptyOnMissingRowStaleTokenAndExpiredLease() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    // 对从未存在 work 的 target 的 claim 即 lost ownership
    WorkTarget never = new WorkTarget(WorkTargetType.THREAD, TestIds.id(42));
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .lockClaimed(
                            new ClaimedWork(
                                never, 1L, UUID.randomUUID(), authorityNow().plusSeconds(60))))
            .isEmpty());
    // 错误 token 是 stale ownership
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .lockClaimed(
                            new ClaimedWork(
                                target,
                                claim.claimedWakeVersion(),
                                UUID.randomUUID(),
                                claim.leaseUntil())))
            .isEmpty());
    // 失败的 ownership 检查不会改动 row
    Work work = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    assertEquals(claim.leaseToken(), work.leaseToken());
    assertEquals(claim.leaseUntil(), work.leaseUntil());
    // lease 在权威时间域内过期属 stale ownership（用实现自己的过期方式，不依赖 JVM 与数据库的时钟关系）
    expireLease(target);
    assertTrue(store.transaction(tx -> tx.work().lockClaimed(claim)).isEmpty());
  }

  @Test
  void lockClaimedWorkSurvivesWakeVersionGrowth() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    // lease 持有期间发生新的 wake
    requestWork(target);
    Work work = store.transaction(tx -> tx.work().lockClaimed(claim)).orElseThrow();
    // ownership 未丢失：返回的 row 带有新的 wakeVersion，availableAt 仍不晚于权威时间（requestWork 是立即唤醒）
    assertEquals(2L, work.wakeVersion());
    assertEquals(claim.leaseToken(), work.leaseToken());
    assertFalse(work.availableAt().isAfter(authorityNow()));
  }

  @Test
  void deleteWorkRemovesTheRowWithoutNeedingAClaimToken() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    ClaimedWork claim = claimNext(WorkTargetType.THREAD);
    assertTrue(deleteWork(target));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().find(target).isEmpty()));
    // 被删除的 row 对旧 callback 形成 fence：所有基于 claim 的 mutation 都成为 lost ownership
    assertThrows(
        IllegalStateException.class, () -> store.transaction(tx -> tx.work().complete(claim)));
    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(store, tx -> tx.work().renew(claim, CLAIM_LEASE)));
    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(store, tx -> tx.work().reschedule(claim, Duration.ofSeconds(1))));
  }

  @Test
  void deleteWorkReturnsFalseForMissingTargetsAndRollsBackWithTheTransaction() {
    WorkTarget missing = new WorkTarget(WorkTargetType.THREAD, TestIds.id(42));
    assertFalse(store.<Boolean>transaction(tx -> tx.work().delete(missing)));
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    requestWork(target);
    assertThrows(
        RuntimeException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(baseline.threadId()).orElseThrow();
                  tx.work().delete(target);
                  throw new IllegalStateException("boom");
                }));
    // 失败事务中的删除不可见
    assertTrue(store.<Boolean>transaction(tx -> tx.work().find(target).isPresent()));
  }

  @Test
  void requestWorkFreezesAndPreservesEnvironmentAffinity() {
    SeededTool seeded = seedTool(store);
    WorkTarget toolTarget = new WorkTarget(WorkTargetType.TOOL, seeded.toolId());
    EnvironmentId env1 = EnvironmentId.parse("1101");
    EnvironmentId env2 = EnvironmentId.parse("1102");

    // 1. TOOL target 初始化冻结亲和性
    requestWork(toolTarget, env1);
    Work work = store.transaction(tx -> tx.work().find(toolTarget)).orElseThrow();
    assertEquals(env1, work.requiredEnvironmentId());
    assertEquals(1L, work.wakeVersion());

    // 2. 无参 requestWork 保留已冻结亲和性
    requestWork(toolTarget);
    work = store.transaction(tx -> tx.work().find(toolTarget)).orElseThrow();
    assertEquals(env1, work.requiredEnvironmentId());
    assertEquals(2L, work.wakeVersion());

    // 3. 带相同环境名 requestWork 保留亲和性
    requestWork(toolTarget, env1);
    work = store.transaction(tx -> tx.work().find(toolTarget)).orElseThrow();
    assertEquals(env1, work.requiredEnvironmentId());
    assertEquals(3L, work.wakeVersion());

    // 4. 冲突的环境名被拒绝
    assertThrows(IllegalArgumentException.class, () -> requestWork(toolTarget, env2));

    // 5. THREAD target 拒绝非空环境亲和性
    WorkTarget threadTarget = new WorkTarget(WorkTargetType.THREAD, seeded.threadId());
    assertThrows(IllegalArgumentException.class, () -> requestWork(threadTarget, env1));
  }

  @Test
  protected void claimNextWorkReturnsClaimedWorkWithEnvironmentAffinity() {
    SeededTool seeded = seedTool(store);
    WorkTarget toolTarget = new WorkTarget(WorkTargetType.TOOL, seeded.toolId());
    EnvironmentId env = EnvironmentId.parse("1101");
    requestWork(toolTarget, env);

    seedReadyEnvironmentLease(env);
    ClaimedWork claimed =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.TOOL, UUID.randomUUID(), CLAIM_LEASE, routeNode))
            .orElseThrow();
    assertEquals(toolTarget, claimed.target());
    assertEquals(env, claimed.requiredEnvironmentId());
  }

  /** 等待环境投影使用的环境身份；实现必须保证该 environment 注册行存在（生产实现由 createStore 播种）。 */
  protected static final EnvironmentId WAITING_ENVIRONMENT = EnvironmentId.parse("1103");

  /** 另一环境身份，用于验证按 (根, 环境) 分组。 */
  protected static final EnvironmentId SECOND_ENVIRONMENT = EnvironmentId.parse("1104");

  protected record SeededTools(Long threadId, Long modelId, List<Long> toolIds) {}

  protected List<PendingEnvironmentWait> environmentWaits(Instant afterCreatedAt, Long afterId) {
    return store.transaction(
        tx -> tx.tools().listEnvironmentWaitCandidates(afterCreatedAt, afterId, 10));
  }

  /** 在同一 root thread 播种 {@code count} 个 READY TOOL 调用，用于验证按根聚合计数。 */
  protected SeededTools seedTools(HarnessStore store, int count) {
    TurnBaseline baseline = seedTurnBaseline(store);
    ModelRequestSpec requestSpec = succeededRequest();
    String[] callIds = new String[count];
    for (int index = 0; index < count; index++) {
      callIds[index] = "call-" + (index + 1);
    }
    ProviderResponse response = assistantResponse(callIds);
    return store.transaction(
        tx -> {
          Long modelId = tx.nextId();
          Long userEntryId = tx.nextId();
          Long assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      userEntryId,
                      baseline.sessionId(),
                      baseline.turnStartEntryId(),
                      userMessagePayload(),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      baseline.sessionId(),
                      userEntryId,
                      mappedAssistant(requestSpec, response, T1),
                      T1));
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      modelId,
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      requestSpec,
                      ModelInvocationStatus.READY,
                      0,
                      null,
                      null,
                      null,
                      null,
                      List.of(),
                      T1,
                      T1,
                      null,
                      null));
          ModelInvocation model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx)
              .updateModelInvocation(model.succeed(response, model.streamCheckpoint(), T1));
          model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.attachResultEntry(assistantEntryId, T1));
          List<Long> toolIds = new ArrayList<>();
          List<ToolInvocation> tools = new ArrayList<>();
          for (int index = 0; index < count; index++) {
            Long toolId = tx.nextId();
            toolIds.add(toolId);
            tools.add(
                toolInvocation(
                    toolId,
                    baseline.threadId(),
                    baseline.turnStartEntryId(),
                    assistantEntryId,
                    index,
                    callIds[index],
                    ToolInvocationStatus.READY,
                    T1));
          }
          tx.tools().insert(tools);
          return new SeededTools(baseline.threadId(), modelId, List.copyOf(toolIds));
        });
  }

  protected final UUID routeNode = UUID.randomUUID();

  private boolean canClaimJob() {
    return store
        .transaction(
            tx ->
                tx.work().claimNext(WorkTargetType.JOB, UUID.randomUUID(), CLAIM_LEASE, routeNode))
        .isPresent();
  }

  /** 测试意图：候选只依赖调用与 Work 事实，环境上线或租约到期都不改变引擎返回的候选。 */
  @Test
  void environmentWaitCandidatesDoNotDependOnConnection() {
    SeededTools seeded = seedTools(store, 1);
    Long toolId = seeded.toolIds().get(0);
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, toolId);
    requestWork(target, WAITING_ENVIRONMENT);

    var baseline = seedTurnBaseline(store);
    var probe = seedJobWork(baseline.threadId(), baseline.turnStartEntryId());
    assertFalse(canClaimJob());
    PendingEnvironmentWait expected =
        new PendingEnvironmentWait(seeded.threadId(), WAITING_ENVIRONMENT, T1, toolId, 1);
    assertEquals(List.of(expected), environmentWaits(null, null));

    // 环境连接状态不属于引擎查询。
    seedReadyEnvironmentLease(WAITING_ENVIRONMENT);
    assertTrue(canClaimJob());
    expireLease(probe);
    assertEquals(List.of(expected), environmentWaits(null, null));

    // 租约自然到期（无数据库写事件）：重新成为等待环境。
    expireReadyEnvironmentLease(WAITING_ENVIRONMENT);
    assertFalse(canClaimJob());
    assertEquals(List.of(expected), environmentWaits(null, null));
  }

  /** 测试意图：未到期的 Work 不是「待领取环境等待」；server-side TOOL（无冻结环境）不计入。 */
  @Test
  void environmentWaitRequiresDueWorkAndFrozenEnvironment() {
    SeededTools dueSeeded = seedTools(store, 1);
    WorkTarget dueTarget = new WorkTarget(WorkTargetType.TOOL, dueSeeded.toolIds().get(0));
    requestWork(dueTarget, WAITING_ENVIRONMENT);
    forceWorkAvailableAfter(dueTarget, Duration.ofMinutes(5));
    assertEquals(List.of(), environmentWaits(null, null));

    forceWorkAvailable(dueTarget);
    assertEquals(1, environmentWaits(null, null).size());

    // server-side TOOL：没有冻结环境 route_key，不进入环境等待。
    SeededTools serverSide = seedTools(store, 1);
    requestWork(new WorkTarget(WorkTargetType.TOOL, serverSide.toolIds().get(0)));
    List<PendingEnvironmentWait> waits = environmentWaits(null, null);
    assertEquals(1, waits.size());
    assertEquals(dueSeeded.threadId(), waits.get(0).rootThreadId());
  }

  /** 测试意图：按 (真实执行根, 所需环境) 聚合，代表取组内最早 {@code (createdAt, id)}；跨根/跨环境分组不重复，并可按代表游标稳定翻页。 */
  @Test
  void environmentWaitAggregatesByRootAndEnvironmentWithStableCursor() {
    SeededTools first = seedTools(store, 2);
    requestWork(new WorkTarget(WorkTargetType.TOOL, first.toolIds().get(0)), WAITING_ENVIRONMENT);
    requestWork(new WorkTarget(WorkTargetType.TOOL, first.toolIds().get(1)), WAITING_ENVIRONMENT);
    SeededTools second = seedTools(store, 2);
    requestWork(new WorkTarget(WorkTargetType.TOOL, second.toolIds().get(0)), WAITING_ENVIRONMENT);
    requestWork(new WorkTarget(WorkTargetType.TOOL, second.toolIds().get(1)), SECOND_ENVIRONMENT);

    List<PendingEnvironmentWait> all = environmentWaits(null, null);
    assertEquals(3, all.size());
    assertEquals(
        new PendingEnvironmentWait(
            first.threadId(), WAITING_ENVIRONMENT, T1, first.toolIds().get(0), 2),
        all.get(0));
    assertEquals(
        new PendingEnvironmentWait(
            second.threadId(), WAITING_ENVIRONMENT, T1, second.toolIds().get(0), 1),
        all.get(1));
    assertEquals(
        new PendingEnvironmentWait(
            second.threadId(), SECOND_ENVIRONMENT, T1, second.toolIds().get(1), 1),
        all.get(2));

    // 同一根不同环境是两个独立分组，不会合并；按代表游标翻页不重不漏。
    List<PendingEnvironmentWait> firstPage =
        store.transaction(tx -> tx.tools().listEnvironmentWaitCandidates(null, null, 2));
    assertEquals(all.subList(0, 2), firstPage);
    PendingEnvironmentWait cursor = firstPage.get(firstPage.size() - 1);
    List<PendingEnvironmentWait> secondPage =
        store.transaction(
            tx ->
                tx.tools()
                    .listEnvironmentWaitCandidates(
                        cursor.representativeCreatedAt(), cursor.representativeInvocationId(), 2));
    assertEquals(List.of(all.get(2)), secondPage);
  }

  /** 单调用投影保留冻结环境，未到期和 server-side 不可领取；不读取环境在线状态。 */
  @Test
  void toolEnvironmentSnapshotUsesWorkFacts() {
    SeededTools seeded = seedTools(store, 3);
    Long waiting = seeded.toolIds().get(0);
    Long future = seeded.toolIds().get(1);
    Long server = seeded.toolIds().get(2);
    assertEquals(List.of(), environmentWaits(null, null));
    assertEquals(
        List.of(new EnvironmentToolWait(waiting, null, true, false, null)),
        store.transaction(tx -> tx.tools().listEnvironmentWaits(List.of(waiting))));
    WorkTarget futureTarget = new WorkTarget(WorkTargetType.TOOL, future);
    requestWork(new WorkTarget(WorkTargetType.TOOL, waiting), WAITING_ENVIRONMENT);
    requestWork(futureTarget, WAITING_ENVIRONMENT);
    requestWork(new WorkTarget(WorkTargetType.TOOL, server));
    forceWorkAvailableAfter(futureTarget, Duration.ofMinutes(5));
    List<EnvironmentToolWait> rows =
        store.transaction(tx -> tx.tools().listEnvironmentWaits(seeded.toolIds()));
    EnvironmentToolWait waitingRow =
        rows.stream().filter(row -> row.invocationId().equals(waiting)).findFirst().orElseThrow();
    assertEquals(WAITING_ENVIRONMENT, waitingRow.environmentId());
    assertTrue(waitingRow.workAvailable());
    assertNull(waitingRow.workFreshnessAt());
    EnvironmentToolWait futureRow =
        rows.stream().filter(row -> row.invocationId().equals(future)).findFirst().orElseThrow();
    assertEquals(WAITING_ENVIRONMENT, futureRow.environmentId());
    assertFalse(futureRow.workAvailable());
    assertEquals(
        store.transaction(tx -> tx.work().find(futureTarget)).orElseThrow().availableAt(),
        futureRow.workFreshnessAt());
    assertTrue(rows.contains(new EnvironmentToolWait(server, null, true, false, null)));
    seedReadyEnvironmentLease(WAITING_ENVIRONMENT);
    assertTrue(
        store
            .transaction(tx -> tx.tools().listEnvironmentWaits(List.of(waiting)))
            .get(0)
            .workAvailable());
    assertEquals(List.of(), store.transaction(tx -> tx.tools().listEnvironmentWaits(List.of())));
  }

  /** RUNNING/terminal 即使保留有未来 Work 和在线环境租约也不等待、不安排到期回读。 */
  @Test
  void toolProjectionDoesNotScheduleNonReadyInvocations() {
    SeededTool seeded = seedTool(store);
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, seeded.toolId());
    requestWork(target, WAITING_ENVIRONMENT);
    forceWorkAvailableAfter(target, Duration.ofMinutes(5));
    seedReadyEnvironmentLease(WAITING_ENVIRONMENT);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(seeded.threadId()).orElseThrow();
          ToolInvocation ready = tx.tools().lock(seeded.toolId()).orElseThrow();
          ToolInvocation approved = ready.markApprovalNotRequired(T1);
          tx.tools().update(List.of(approved));
          tx.tools().update(List.of(approved.markRunning(T1)));
        });
    EnvironmentToolWait running =
        store
            .transaction(tx -> tx.tools().listEnvironmentWaits(List.of(seeded.toolId())))
            .getFirst();
    assertFalse(running.invocationReady());
    assertFalse(running.workAvailable());
    assertNull(running.workFreshnessAt());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(seeded.threadId()).orElseThrow();
          ToolInvocation runningTool = tx.tools().lock(seeded.toolId()).orElseThrow();
          tx.tools()
              .update(
                  List.of(runningTool.fail(new ToolInvocationError("FAILED", "test failure"), T1)));
        });
    EnvironmentToolWait terminal =
        store
            .transaction(tx -> tx.tools().listEnvironmentWaits(List.of(seeded.toolId())))
            .getFirst();
    assertFalse(terminal.workAvailable());
    assertNull(terminal.workFreshnessAt());
  }
}
