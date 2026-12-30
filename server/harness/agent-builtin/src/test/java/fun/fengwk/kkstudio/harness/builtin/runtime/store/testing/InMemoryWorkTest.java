package fun.fengwk.kkstudio.harness.builtin.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.interaction.EnvironmentToolWait;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore.JobWait;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

class InMemoryWorkTest extends HarnessStoreWorkContract {

  @Test
  void jobWaitViewIsConfinedToTheOwningTransaction() {
    var b = seedTurnBaseline(store);
    Long thread = b.threadId();
    var original = new JobWait(b.turnStartEntryId(), store.nextId(), CLOCK);
    var replacement = new JobWait(b.turnStartEntryId(), store.nextId(), CLOCK.plusSeconds(1));
    var committed =
        store.transaction(
            tx -> {
              tx.threads().lockTree(thread);
              tx.threads().lock(thread).orElseThrow();
              var work = tx.work();
              work.putJobWait(thread, original);
              CompletableFuture.runAsync(() -> assertConfined(work, thread, replacement)).join();
              return work;
            });
    assertConfined(committed, thread, replacement);
    var rolledBack = new AtomicReference<WorkStore>();
    var rollback = new RuntimeException();
    assertEquals(
        rollback,
        assertThrows(
            RuntimeException.class,
            () ->
                inTransaction(
                    store,
                    tx -> {
                      tx.threads().lockTree(thread);
                      tx.threads().lock(thread).orElseThrow();
                      rolledBack.set(tx.work());
                      tx.work().putJobWait(thread, replacement);
                      throw rollback;
                    })));
    assertConfined(rolledBack.get(), thread, replacement);
    assertEquals(original, store.transaction(tx -> tx.work().findJobWait(thread)).orElseThrow());
  }

  private static void assertConfined(WorkStore work, Long thread, JobWait replacement) {
    assertAll(
        () -> assertThrows(IllegalStateException.class, () -> work.findJobWait(thread)),
        () ->
            assertThrows(IllegalStateException.class, () -> work.putJobWait(thread, replacement)));
  }

  /** 内存实现的权威时间域：store 的固定测试时钟；契约测试统一用这个「此刻」。 */
  private static final Instant CLOCK = Instant.ofEpochMilli(1_700_000_000_000L);

  /** 当前持有有效 READY 连接租约的环境；由契约 hook 改写，供认领时判定路由。 */
  private final Set<Long> readyEnvironments = new HashSet<>();

  @Override
  protected HarnessStore createStore() {
    readyEnvironments.clear();
    InMemoryHarnessStore store = new InMemoryBuiltinHarnessStore();
    store.setClock(Clock.fixed(CLOCK, ZoneOffset.UTC));
    store.setRouteReadyPredicate(
        (node, env, now) -> routeNode.equals(node) && readyEnvironments.contains(env.value()));
    return store;
  }

  @Override
  protected Instant authorityNow() {
    return CLOCK;
  }

  /** 内存时钟固定不前进：过期直接改写内存 lease deadline。 */
  @Override
  protected void expireLease(WorkTarget target) {
    ((InMemoryBuiltinHarnessStore) store).forceLeaseUntil(target, Instant.EPOCH);
  }

  @Override
  protected void forceWorkAvailable(WorkTarget target) {
    ((InMemoryBuiltinHarnessStore) store).forceAvailableAt(target, Instant.EPOCH);
  }

  @Override
  protected void forceWorkAvailableAfter(WorkTarget target, Duration delay) {
    ((InMemoryBuiltinHarnessStore) store).forceAvailableAt(target, CLOCK.plus(delay));
  }

  @Override
  protected void seedReadyEnvironmentLease(EnvironmentId environmentId) {
    readyEnvironments.add(environmentId.value());
  }

  @Override
  protected void expireReadyEnvironmentLease(EnvironmentId environmentId) {
    readyEnvironments.remove(environmentId.value());
  }

  /** 每调用精确输出 Work 最早未来边界，环境连接状态不影响引擎事实。 */
  @Test
  void toolProjectionUsesFrozenNameAndWorkDeadlineWithBooleanEnvironment() {
    SeededTool seeded = seedTool(store);
    EnvironmentId environment = EnvironmentId.of(id(1001));
    InMemoryHarnessStore memory = (InMemoryBuiltinHarnessStore) store;
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, seeded.toolId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(seeded.threadId()).orElseThrow();
          tx.work().request(target, environment);
        });
    seedReadyEnvironmentLease(environment);
    var online = toolWait(seeded);
    assertEquals(environment, online.environmentId());
    assertTrue(online.workAvailable());
    assertNull(online.workFreshnessAt());
    Instant due = CLOCK.plusSeconds(60);
    memory.forceAvailableAt(target, due);
    assertEquals(due, toolWait(seeded).workFreshnessAt());
    expireReadyEnvironmentLease(environment);
    memory.setNow(due);
    var expired = toolWait(seeded);
    assertTrue(expired.workAvailable());
    assertNull(expired.workFreshnessAt());
    seedReadyEnvironmentLease(environment);
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.TOOL, UUID.randomUUID(), CLAIM_LEASE, routeNode))
            .orElseThrow();
    expireReadyEnvironmentLease(environment);
    Instant nextDue = due.plusSeconds(120);
    memory.forceAvailableAt(target, nextDue);
    assertEquals(nextDue, toolWait(seeded).workFreshnessAt());
    memory.forceAvailableAt(target, Instant.EPOCH);
    var leased = toolWait(seeded);
    assertFalse(leased.workAvailable());
    assertEquals(claim.leaseUntil(), leased.workFreshnessAt());
    assertEquals(List.of(), environmentWaits(null, null));
    memory.setNow(claim.leaseUntil());
    var leaseExpired = toolWait(seeded);
    assertTrue(leaseExpired.workAvailable());
    assertNull(leaseExpired.workFreshnessAt());
    assertEquals(
        List.of(seeded.toolId()),
        environmentWaits(null, null).stream()
            .map(row -> row.representativeInvocationId())
            .toList());
  }

  private EnvironmentToolWait toolWait(SeededTool seeded) {
    return store
        .transaction(tx -> tx.tools().listEnvironmentWaits(List.of(seeded.toolId())))
        .getFirst();
  }

  /**
   * 测试意图：内存实现的权威时间域是事务时间——claim / renew 的 deadline 必须精确等于 {@code now + 传入 duration}， 且现有 lease
   * 已覆盖目标时点时不得缩短。
   */
  @Test
  void claimAndRenewDeadlinesAreAnchoredToTheTransactionTime() {
    InMemoryHarnessStore memory = (InMemoryBuiltinHarnessStore) store;
    Duration claimLease = Duration.ofMinutes(5);
    Duration renewLease = Duration.ofMinutes(7);
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    memory.setNow(T0);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });

    memory.setNow(T1);
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work().claimNext(WorkTargetType.THREAD, UUID.randomUUID(), claimLease, null))
            .orElseThrow();
    assertEquals(T1.plus(claimLease), claim.leaseUntil());

    // 现有 lease（T1+5min）已覆盖 T2 之后 1 秒的目标时点：不缩短、返回 false
    memory.setNow(T2);
    boolean shortened = store.transaction(tx -> tx.work().renew(claim, Duration.ofSeconds(1)));
    assertFalse(shortened);
    assertEquals(
        T1.plus(claimLease),
        store.transaction(tx -> tx.work().find(target)).orElseThrow().leaseUntil());

    // 目标时点更晚：延展到 now + duration
    boolean extended = store.transaction(tx -> tx.work().renew(claim, renewLease));
    assertTrue(extended);
    assertEquals(
        T2.plus(renewLease),
        store.transaction(tx -> tx.work().find(target)).orElseThrow().leaseUntil());
  }
}
