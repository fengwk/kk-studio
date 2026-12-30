package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.HarnessStoreWorkContract;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class PostgresqlWorkTest extends HarnessStoreWorkContract {

  /** TOOL claim 专用租约：短于 {@link #CLAIM_LEASE}，用于 route affinity 场景。 */
  private static final Duration LEASE_30S = Duration.ofSeconds(30);

  private JdbcTemplate jdbc;

  /** 每调用只取自身 Work 未来边界，不受环境在线状态影响；PG least 忽略 null。 */
  @Test
  void toolProjectionUsesPerInvocationDeadlinesAndDatabaseTime() {
    SeededTools seeded = seedTools(store, 3);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(seeded.threadId()).orElseThrow();
          for (Long id : seeded.toolIds()) {
            tx.work().request(new WorkTarget(WorkTargetType.TOOL, id), WAITING_ENVIRONMENT);
          }
        });
    seedReadyEnvironmentLease(WAITING_ENVIRONMENT);
    Long online = seeded.toolIds().get(0);
    Long future = seeded.toolIds().get(1);
    Long leased = seeded.toolIds().get(2);
    forceWorkAvailableAfter(new WorkTarget(WorkTargetType.TOOL, future), Duration.ofMinutes(5));
    forceWorkAvailableAfter(new WorkTarget(WorkTargetType.TOOL, leased), Duration.ofMinutes(15));
    jdbc.update(
        """
        update durable_work set lease_token = '00000000-0000-0000-0000-0000000000b1',
            lease_until = statement_timestamp() + interval '10 minutes'
        where target_kind = 'TOOL' and target_id = ?
        """,
        leased);
    // 应用时钟错到未来仍按同一 SQL statement_timestamp 判断，而不是误认为全部已过期。
    var rows = store.transaction(tx -> tx.tools().listEnvironmentWaits(seeded.toolIds()));
    for (var row : rows) {
      assertEquals(WAITING_ENVIRONMENT, row.environmentId());
      assertEquals(row.invocationId().equals(online), row.workAvailable());
      Instant expected =
          row.invocationId().equals(online)
              ? null
              : store
                  .transaction(
                      tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, row.invocationId())))
                  .map(
                      work ->
                          row.invocationId().equals(future)
                              ? work.availableAt()
                              : work.leaseUntil())
                  .orElseThrow();
      assertEquals(expected, row.workFreshnessAt());
    }
    expireReadyEnvironmentLease(WAITING_ENVIRONMENT);
    var offline =
        store.transaction(tx -> tx.tools().listEnvironmentWaits(List.of(online))).getFirst();
    assertTrue(offline.workAvailable());
    assertNull(offline.workFreshnessAt());
    // CONNECTING 即使租约有效也不作为环境 READY 边界。
    seedReadyEnvironmentLease(WAITING_ENVIRONMENT);
    jdbc.update(
        "update environment_connection set status = 'CONNECTING' where environment_id = ?",
        WAITING_ENVIRONMENT.value());
    assertNull(
        store
            .transaction(tx -> tx.tools().listEnvironmentWaits(List.of(online)))
            .getFirst()
            .workFreshnessAt());
    forceWorkAvailable(new WorkTarget(WorkTargetType.TOOL, future));
    forceWorkAvailable(new WorkTarget(WorkTargetType.TOOL, leased));
    var active =
        store.transaction(tx -> tx.tools().listEnvironmentWaits(List.of(leased))).getFirst();
    assertFalse(active.workAvailable());
    assertEquals(
        store
            .transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, leased)))
            .orElseThrow()
            .leaseUntil(),
        active.workFreshnessAt());
    assertEquals(
        List.of(2), environmentWaits(null, null).stream().map(row -> row.waitingCount()).toList());
    expireLease(new WorkTarget(WorkTargetType.TOOL, leased));
    assertEquals(
        List.of(3), environmentWaits(null, null).stream().map(row -> row.waitingCount()).toList());
    var expired = store.transaction(tx -> tx.tools().listEnvironmentWaits(seeded.toolIds()));
    assertEquals(
        seeded.toolIds().stream().sorted().toList(),
        expired.stream().map(row -> row.invocationId()).sorted().toList());
    assertTrue(
        expired.stream().allMatch(row -> row.workAvailable() && row.workFreshnessAt() == null));
    assertEquals(
        List.of(),
        store.transaction(tx -> tx.tools().listEnvironmentWaits(List.of(nextFixtureId()))));
  }

  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    seedEnvironment(jdbc, EnvironmentId.of(TestIds.id(901)));
    seedEnvironment(jdbc, EnvironmentId.of(TestIds.id(902)));
    seedEnvironment(jdbc, EnvironmentId.of(TestIds.id(903)));
    seedEnvironment(jdbc, EnvironmentId.of(TestIds.id(904)));
    seedEnvironment(jdbc, WAITING_ENVIRONMENT);
    seedEnvironment(jdbc, SECOND_ENVIRONMENT);
    return store;
  }

  /** 生产实现的权威时间是数据库时钟：契约的 authorityNow 只是取数据库「此刻」快照。 */
  @Override
  protected Instant authorityNow() {
    return jdbc.queryForObject(
        "select date_trunc('milliseconds', statement_timestamp())",
        (resultSet, rowNumber) -> resultSet.getTimestamp(1).toInstant());
  }

  /** PostgreSQL 没有可注入时钟：过期必须直接改写持久化行的 lease deadline，由数据库时间域判定。 */
  @Override
  protected void expireLease(WorkTarget target) {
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

  /** 生产权威时间是数据库时钟：到期只能直接改写持久化行的 available_at，不依赖 JVM 时钟。 */
  @Override
  protected void forceWorkAvailable(WorkTarget target) {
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

  @Override
  protected void forceWorkAvailableAfter(WorkTarget target, Duration delay) {
    assertEquals(
        1,
        jdbc.update(
            """
            update durable_work
            set available_at = statement_timestamp() + ?::interval
            where target_kind = ? and target_id = ?
            """,
            delay.toMillis() + " milliseconds",
            target.type().value(),
            target.id()));
  }

  @Override
  protected void seedReadyEnvironmentLease(EnvironmentId environmentId) {
    assertEquals(
        1,
        jdbc.update(
            """
            insert into environment_connection (
                environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
                daemon_public_key, status, ready_metadata, last_seen_at, lease_until
            ) values (
                ?, ?, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(),
                decode(repeat('01', 32), 'hex'), 'READY', '{}'::jsonb,
                statement_timestamp(), statement_timestamp() + interval '1 hour'
            )
            on conflict (environment_id) do update
            set cluster_node_id = excluded.cluster_node_id,
                lease_token = excluded.lease_token,
                daemon_instance_id = excluded.daemon_instance_id,
                route_generation = excluded.route_generation,
                daemon_public_key = excluded.daemon_public_key,
                status = excluded.status,
                ready_metadata = excluded.ready_metadata,
                last_seen_at = excluded.last_seen_at,
                lease_until = excluded.lease_until
            """,
            environmentId.value(),
            routeNode));
  }

  @Override
  protected void expireReadyEnvironmentLease(EnvironmentId environmentId) {
    assertEquals(
        1,
        jdbc.update(
            """
            update environment_connection
            set lease_until = statement_timestamp() - interval '1 second',
                last_seen_at = statement_timestamp() - interval '2 seconds'
            where environment_id = ?
            """,
            environmentId.value()));
  }

  /** 测试意图：验证 claimNextWork 成功获取带环境亲和性的 TOOL Work 时，返回的 ClaimedWork 正确包含该 requiredEnvironmentId。 */
  @Test
  @Override
  protected void claimNextWorkReturnsClaimedWorkWithEnvironmentAffinity() {
    HarnessStore store = createStore();
    UUID node = UUID.randomUUID();
    EnvironmentId env = EnvironmentId.of(TestIds.id(901));
    seedEnvironmentConnection(jdbc, env, node, "READY");

    SeededTool seeded = seedTool(store);
    WorkTarget toolTarget = new WorkTarget(WorkTargetType.TOOL, seeded.toolId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(seeded.threadId()).orElseThrow();
          tx.work().request(toolTarget, env);
        });

    ClaimedWork claimed =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node))
            .orElseThrow();
    assertEquals(toolTarget, claimed.target());
    assertEquals(env, claimed.requiredEnvironmentId());
  }

  /**
   * 测试意图：验证 PostgreSQL 下 claimNextWork 对 Environment route 路由围栏的严格守卫：
   *
   * <ul>
   *   <li>无 affinity 约束的 Work 允许任何节点 claim；
   *   <li>有 affinity 约束的 Work 只有持有匹配 environmentId、状态为 READY 且 lease 未过期的 ownerNode 节点可 claim；
   *   <li>连接租约已过期或连接处于非 READY（如 CONNECTING）状态时，严格 fail closed，任何节点均无法 claim；
   *   <li>非目标环境连接持有者节点无法越权 claim。
   * </ul>
   */
  @Test
  void claimNextWorkEnforcesPostgresqlRouteAffinity() {
    HarnessStore store = createStore();
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());

    UUID node1 = UUID.randomUUID();
    UUID node2 = UUID.randomUUID();
    UUID node3 = UUID.randomUUID();

    // 播种 environment_connection:
    // node1: env-1 (READY, fresh lease)
    // node2: env-2 (READY, fresh lease)
    // node1: env-stale (READY, expired lease)
    // node1: env-connecting (CONNECTING, fresh lease)
    seedEnvironmentConnection(jdbc, EnvironmentId.of(TestIds.id(901)), node1, "READY");
    seedEnvironmentConnection(jdbc, EnvironmentId.of(TestIds.id(902)), node2, "READY");
    seedEnvironmentConnection(jdbc, EnvironmentId.of(TestIds.id(903)), node1, "READY");
    jdbc.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '20 seconds', lease_until = statement_timestamp() - interval '10 seconds' where environment_id = ?",
        TestIds.id(903));
    seedEnvironmentConnection(jdbc, EnvironmentId.of(TestIds.id(904)), node1, "CONNECTING");

    // 播种 5 个 Tool Work
    SeededTool toolSeed1 = seedTool(store);
    SeededTool toolSeed2 = seedTool(store);
    SeededTool toolSeed3 = seedTool(store);
    SeededTool toolSeed4 = seedTool(store);
    SeededTool toolSeed5 = seedTool(store);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed1.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed1.toolId()),
                  EnvironmentId.of(TestIds.id(901)));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed2.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed2.toolId()),
                  EnvironmentId.of(TestIds.id(902)));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed3.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed3.toolId()),
                  EnvironmentId.of(TestIds.id(903)));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed4.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed4.toolId()),
                  EnvironmentId.of(TestIds.id(904)));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed5.threadId()).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.TOOL, toolSeed5.toolId()), null);
        });

    // 1. Node3 (无 route): 只能 claim 到 tool5 (null affinity)
    Optional<ClaimedWork> claimNode3 =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node3));
    assertTrue(claimNode3.isPresent());
    assertEquals(toolSeed5.toolId(), claimNode3.get().target().id());

    // 2. Node3 再次 claim: 无法 claim 任何剩余 tool work
    Optional<ClaimedWork> emptyForNode3 =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node3));
    assertTrue(emptyForNode3.isEmpty());

    // 3. Node2 (持有 env-2 READY 路由): 只能 claim 到 tool2 (env-2)
    Optional<ClaimedWork> claimNode2 =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node2));
    assertTrue(claimNode2.isPresent());
    assertEquals(toolSeed2.toolId(), claimNode2.get().target().id());

    // 4. Node1 (持有 env-1 READY 路由): 只能 claim 到 tool1 (env-1)
    Optional<ClaimedWork> claimNode1 =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node1));
    assertTrue(claimNode1.isPresent());
    assertEquals(toolSeed1.toolId(), claimNode1.get().target().id());

    // 5. 剩余 tool3 (stale lease) 和 tool4 (CONNECTING): 任何 node 都无法 claim
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node1))
            .isEmpty());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node2))
            .isEmpty());
  }

  /** 测试意图：PostgreSQL 租约以数据库时钟为准——claim 写入 lease_until，renew 向后延展 deadline，过期后旧 claim 立即失去所有权。 */
  @Test
  void leaseDeadlinesUseDatabaseClockAcrossClaimRenewAndExpiry() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    Duration lease = Duration.ofMinutes(10);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });
    assertNull(store.transaction(tx -> tx.work().find(target)).orElseThrow().leaseUntil());

    ClaimedWork claimed =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.THREAD, UUID.randomUUID(), lease, null))
            .orElseThrow();
    assertEquals(claimed.leaseUntil(), persistedLeaseUntil(jdbc, target.id()));
    assertEquals(lease.toMillis(), remainingLeaseMillis(jdbc, target.id()), 5_000L);
    assertTrue(store.transaction(tx -> tx.work().lockClaimed(claimed)).isPresent());

    Instant beforeRenew = persistedLeaseUntil(jdbc, target.id());
    Duration extendedLease = lease.multipliedBy(2);
    boolean extended = store.transaction(tx -> tx.work().renew(claimed, extendedLease));
    assertTrue(extended);
    Instant afterRenew = persistedLeaseUntil(jdbc, target.id());
    assertTrue(afterRenew.isAfter(beforeRenew));
    assertEquals(extendedLease.toMillis(), remainingLeaseMillis(jdbc, target.id()), 5_000L);

    expireLease(target);
    assertTrue(remainingLeaseMillis(jdbc, target.id()) < 0);
    assertTrue(store.transaction(tx -> tx.work().lockClaimed(claimed)).isEmpty());
    assertThrows(
        IllegalArgumentException.class, () -> store.transaction(tx -> tx.work().complete(claimed)));
  }

  /**
   * 测试意图：request 与 reschedule 的 due 取自数据库时钟——request 立即可领取，reschedule 后 available_at 为数据库此刻加 delay。
   */
  @Test
  void requestAndRescheduleSetDueFromDatabaseClock() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    Duration retryDelay = Duration.ofMinutes(3);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });
    assertEquals(0L, remainingDueWaitMillis(jdbc, target.id()), 1_000L);
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .orElseThrow();

    inTransaction(store, tx -> tx.work().reschedule(claim, retryDelay));
    assertEquals(retryDelay.toMillis(), remainingDueWaitMillis(jdbc, target.id()), 1_000L);
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), CLAIM_LEASE, null))
            .isEmpty());
  }

  /** 持久化 lease_until 列：无记录抛 EmptyResultDataAccessException，列值为 null 直接失败。 */
  private static Instant persistedLeaseUntil(JdbcTemplate jdbc, Long targetId) {
    Timestamp leaseUntil =
        jdbc.queryForObject(
            """
            select lease_until
            from durable_work
            where target_kind = 'THREAD' and target_id = ?
            """,
            Timestamp.class,
            targetId);
    return Objects.requireNonNull(leaseUntil, "lease_until must not be null").toInstant();
  }

  /** 数据库时钟下 lease_until 的剩余毫秒数：无记录或 lease_until 为 null 时失败，不当作 0。 */
  private static long remainingLeaseMillis(JdbcTemplate jdbc, Long targetId) {
    Double milliseconds =
        jdbc.queryForObject(
            """
            select extract(epoch from (lease_until - statement_timestamp())) * 1000
            from durable_work
            where target_kind = 'THREAD' and target_id = ?
            """,
            Double.class,
            targetId);
    return Math.round(Objects.requireNonNull(milliseconds, "lease_until must not be null"));
  }

  /** 数据库时钟下 available_at 距「此刻」的毫秒数：无记录或 available_at 为 null 时失败，不当作 0。 */
  private static long remainingDueWaitMillis(JdbcTemplate jdbc, Long targetId) {
    Double milliseconds =
        jdbc.queryForObject(
            """
            select extract(epoch from (available_at - statement_timestamp())) * 1000
            from durable_work
            where target_kind = 'THREAD' and target_id = ?
            """,
            Double.class,
            targetId);
    return Math.round(Objects.requireNonNull(milliseconds, "available_at must not be null"));
  }

  /** 测试意图：release(ClaimedWork) 释放 Work 租约并使其立即可被重新认领，同时保留 wakeVersion 与环境亲和性。 */
  @Test
  void releaseMakesWorkImmediatelyClaimableAndPreservesIdentity() {
    Baseline baseline = seedThreadBaseline(store);
    Long threadId = baseline.threadId();
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, threadId);

    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(target);
          return null;
        });

    UUID leaseNode1 = UUID.randomUUID();
    UUID leaseNode2 = UUID.randomUUID();
    Optional<ClaimedWork> claimOpt =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.THREAD, leaseNode1, CLAIM_LEASE, null));
    ClaimedWork claim = claimOpt.orElseThrow();
    assertEquals(target, claim.target());
    assertEquals(leaseNode1, claim.leaseToken());

    Optional<ClaimedWork> anotherClaimBeforeRelease =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.THREAD, leaseNode2, CLAIM_LEASE, null));
    assertTrue(anotherClaimBeforeRelease.isEmpty());

    store.transaction(
        tx -> {
          assertTrue(tx.work().release(claim));
          return null;
        });

    Optional<ClaimedWork> newClaimOpt =
        store.transaction(
            tx -> tx.work().claimNext(WorkTargetType.THREAD, leaseNode2, CLAIM_LEASE, null));
    ClaimedWork newClaim = newClaimOpt.orElseThrow();
    assertEquals(target, newClaim.target());
    assertEquals(leaseNode2, newClaim.leaseToken());
    assertEquals(claim.claimedWakeVersion(), newClaim.claimedWakeVersion());
  }

  /** 测试意图：release(ClaimedWork) 释放 TOOL Work 租约并使其立即可被具备该环境连接的其他节点重新认领。 */
  @Test
  void releaseToolWorkMakesItImmediatelyClaimableWithAffinityPreserved() {
    UUID node1 = UUID.randomUUID();
    UUID node2 = UUID.randomUUID();
    EnvironmentId env = EnvironmentId.of(TestIds.id(901));
    seedEnvironmentConnection(jdbc, env, node1, "READY");

    SeededTool seededTool = seedTool(store);
    Long toolId = seededTool.toolId();
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, toolId);

    store.transaction(
        tx -> {
          tx.threads().lock(seededTool.threadId()).orElseThrow();
          tx.work().request(target, env);
          return null;
        });

    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node2))
            .isEmpty());
    jdbc.update(
        """
        update environment_connection
        set last_seen_at = statement_timestamp() - interval '61 seconds',
            lease_until = statement_timestamp() - interval '1 second'
        where environment_id = ?
        """,
        env.value());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node1))
            .isEmpty());
    jdbc.update(
        """
        update environment_connection
        set last_seen_at = statement_timestamp(), lease_until = statement_timestamp() + interval '60 seconds'
        where environment_id = ?
        """,
        env.value());
    jdbc.update(
        "update user_account set disabled_at = current_timestamp where id = (select owner_user_id from environment where id = ?)",
        env.value());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node1))
            .isEmpty());
    jdbc.update(
        "update user_account set disabled_at = null where id = (select owner_user_id from environment where id = ?)",
        env.value());

    UUID leaseToken1 = UUID.randomUUID();
    UUID leaseToken2 = UUID.randomUUID();
    ClaimedWork claim =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, leaseToken1, LEASE_30S, node1))
            .orElseThrow();
    assertEquals(target, claim.target());
    assertEquals(leaseToken1, claim.leaseToken());

    // 守护进程在排空期间重新连接到 node2
    seedEnvironmentConnection(jdbc, env, node2, "READY");

    // 未 release 前 node2 无法抢占
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node2))
            .isEmpty());

    // node1 移交并释放 claim
    store.transaction(
        tx -> {
          assertTrue(tx.work().release(claim));
          return null;
        });

    // node2 可立即认领该 Work
    ClaimedWork reClaim =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, leaseToken2, LEASE_30S, node2))
            .orElseThrow();
    assertEquals(target, reClaim.target());
    assertEquals(leaseToken2, reClaim.leaseToken());
    assertEquals(env, reClaim.requiredEnvironmentId());
  }

  @Test
  void claimNextDeletesOrphanJobWorkAndClaimsFollowingLiveJobWork() {
    UUID node = UUID.randomUUID();
    EnvironmentId env = EnvironmentId.of(TestIds.id(901));
    seedEnvironmentConnection(jdbc, env, node, "READY");

    TurnBaseline baseline = seedTurnBaseline(store);
    Long liveJobId =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId()).orElseThrow();
              Long id = tx.nextId();
              Instant now = tx.now();
              assertEquals(
                  ShellJobLimits.Admission.ACCEPTED,
                  StoreTestSupport.registerShellJob(
                      tx,
                      new ShellJob(
                          id,
                          baseline.threadId(),
                          baseline.turnStartEntryId(),
                          env,
                          "call-live",
                          "Live Job",
                          "{\"command\":\"echo ok\",\"workdir\":\"/tmp\"}",
                          ShellJobStatus.READY,
                          null,
                          null,
                          null,
                          now,
                          now,
                          null,
                          null,
                          now.plusSeconds(60))));
              return id;
            });

    // 插入两条早于 liveJob 的孤立 JOB Work（含大于 liveJobId 的 ID，验证不污染锁高水位）。
    Long orphanHighId = TestIds.id(576460752303423487L);
    Long orphanMidId = TestIds.id(307445734499190920L);
    insertOrphanWork("JOB", orphanHighId, env.value(), "30 seconds");
    insertOrphanWork("JOB", orphanMidId, env.value(), "20 seconds");

    ClaimedWork claimed =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.JOB, UUID.randomUUID(), LEASE_30S, node))
            .orElseThrow();

    assertEquals(new WorkTarget(WorkTargetType.JOB, liveJobId), claimed.target());
    assertEquals(env, claimed.requiredEnvironmentId());
    assertEquals(0, countDurableWork("JOB", orphanHighId));
    assertEquals(0, countDurableWork("JOB", orphanMidId));
    assertEquals(1, countDurableWork("JOB", liveJobId));
  }

  @Test
  void claimNextDeletesOrphanThreadToolAndModelWorkWithoutPoisoningQueues() {
    UUID node = UUID.randomUUID();
    EnvironmentId env = EnvironmentId.of(TestIds.id(901));
    seedEnvironmentConnection(jdbc, env, node, "READY");

    Baseline baseline = seedThreadBaseline(store);
    WorkTarget liveThread = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(liveThread);
        });
    Long orphanThreadId = nextFixtureId();
    insertOrphanWork("THREAD", orphanThreadId, null, "30 seconds");

    ClaimedWork claimedThread =
        store
            .transaction(
                tx ->
                    tx.work().claimNext(WorkTargetType.THREAD, UUID.randomUUID(), LEASE_30S, null))
            .orElseThrow();
    assertEquals(liveThread, claimedThread.target());
    assertEquals(0, countDurableWork("THREAD", orphanThreadId));

    SeededTool seededTool = seedTool(store);
    WorkTarget liveTool = new WorkTarget(WorkTargetType.TOOL, seededTool.toolId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(seededTool.threadId()).orElseThrow();
          tx.work().request(liveTool, env);
        });
    Long orphanToolId = nextFixtureId();
    insertOrphanWork("TOOL", orphanToolId, env.value(), "30 seconds");

    ClaimedWork claimedTool =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node))
            .orElseThrow();
    assertEquals(liveTool, claimedTool.target());
    assertEquals(0, countDurableWork("TOOL", orphanToolId));

    // 全孤立队列：清理孤立 MODEL Work 并提交删除，返回 empty。
    Long orphanModelId = nextFixtureId();
    insertOrphanWork(BuiltinWorkType.MODEL.value(), orphanModelId, null, "30 seconds");
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work().claimNext(BuiltinWorkType.MODEL, UUID.randomUUID(), LEASE_30S, null))
            .isEmpty());
    assertEquals(0, countDurableWork(BuiltinWorkType.MODEL.value(), orphanModelId));
  }

  @Test
  void claimNextBoundsOrphanCleanupPerTransactionAndClaimsFollowingLiveWork() {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget liveThread = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(liveThread);
        });
    for (int i = 0; i < 70; i++) {
      insertOrphanWork("THREAD", nextFixtureId(), null, (100 - i) + " seconds");
    }

    // 首轮按上限清理一批孤立行并提交，避免单事务无界锁行。
    assertTrue(
        store
            .transaction(
                tx ->
                    tx.work().claimNext(WorkTargetType.THREAD, UUID.randomUUID(), LEASE_30S, null))
            .isEmpty());
    // 下一轮清理剩余孤立行并立即认领合法 Work。
    ClaimedWork claimed =
        store
            .transaction(
                tx ->
                    tx.work().claimNext(WorkTargetType.THREAD, UUID.randomUUID(), LEASE_30S, null))
            .orElseThrow();
    assertEquals(liveThread, claimed.target());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD'", Integer.class));
  }

  @Test
  void claimNextNeverDeletesUnroutableWork() {
    UUID node1 = UUID.randomUUID();
    UUID node2 = UUID.randomUUID();
    EnvironmentId envOffline = EnvironmentId.of(TestIds.id(902));
    EnvironmentId envOtherNode = EnvironmentId.of(TestIds.id(903));
    seedEnvironmentConnection(jdbc, envOtherNode, node2, "READY");

    Long offlineJobId = nextFixtureId();
    Long otherNodeJobId = nextFixtureId();
    insertOrphanWork("JOB", offlineJobId, envOffline.value(), "30 seconds");
    insertOrphanWork("JOB", otherNodeJobId, envOtherNode.value(), "20 seconds");

    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.JOB, UUID.randomUUID(), LEASE_30S, node1))
            .isEmpty());
    // 路由不可用或归属其他节点的工作绝不可被误判或清理。
    assertEquals(1, countDurableWork("JOB", offlineJobId));
    assertEquals(1, countDurableWork("JOB", otherNodeJobId));
  }

  @Test
  void claimNextPreservesWorkRowWhenDatabaseTargetCheckFails() {
    WorkTargetType failingType = WorkTargetType.driver("FAILING_CHECK", false, 4);
    var dataSource = PostgresqlHarnessStoreFixture.dataSource();
    PostgresqlDriverStorageFactory failingFactory =
        new PostgresqlDriverStorageFactory(
            "failing-driver",
            Set.of(failingType),
            tx ->
                new PostgresqlDriverWorkStorage() {
                  @Override
                  public Optional<Long> workOwner(Long targetId) {
                    return Optional.empty();
                  }

                  @Override
                  public boolean workTargetExists(Long targetId) {
                    throw new DataAccessResourceFailureException("simulated database outage");
                  }
                });
    HarnessStore failingStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            new DataSourceTransactionManager(dataSource),
            PostgresqlHarnessStoreFixture.idGenerator(),
            PostgresqlHarnessStoreFixture.notificationBus(dataSource),
            List.of(failingFactory));

    Long workTargetId = nextFixtureId();
    insertOrphanWork(failingType.value(), workTargetId, null, "30 seconds");

    assertThrows(
        DataAccessResourceFailureException.class,
        () ->
            failingStore.transaction(
                tx -> tx.work().claimNext(failingType, UUID.randomUUID(), LEASE_30S, null)));
    // 数据库故障必须回滚事务并保留 durable_work 行，绝不可误判为孤立行删除。
    assertEquals(1, countDurableWork(failingType.value(), workTargetId));
  }

  @Test
  void concurrentClaimNextCleansOrphansAndClaimsLiveWorkExactlyOnce() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget liveThread = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(liveThread);
        });
    Long orphan1 = nextFixtureId();
    Long orphan2 = nextFixtureId();
    insertOrphanWork("THREAD", orphan1, null, "40 seconds");
    insertOrphanWork("THREAD", orphan2, null, "30 seconds");

    var start = new CountDownLatch(1);
    Optional<ClaimedWork> first;
    Optional<ClaimedWork> second;
    try (var workers = Executors.newFixedThreadPool(2)) {
      var task1 =
          workers.submit(
              () -> {
                start.await();
                return store.transaction(
                    tx ->
                        tx.work()
                            .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), LEASE_30S, null));
              });
      var task2 =
          workers.submit(
              () -> {
                start.await();
                return store.transaction(
                    tx ->
                        tx.work()
                            .claimNext(WorkTargetType.THREAD, UUID.randomUUID(), LEASE_30S, null));
              });
      start.countDown();
      first = task1.get(10, TimeUnit.SECONDS);
      second = task2.get(10, TimeUnit.SECONDS);
    }

    int claimedCount = (first.isPresent() ? 1 : 0) + (second.isPresent() ? 1 : 0);
    assertEquals(1, claimedCount);
    ClaimedWork winner = first.orElseGet(second::orElseThrow);
    assertEquals(liveThread, winner.target());
    assertEquals(0, countDurableWork("THREAD", orphan1));
    assertEquals(0, countDurableWork("THREAD", orphan2));
  }

  private void insertOrphanWork(
      String targetKind, Long targetId, Long requiredEnvironmentId, String ageInterval) {
    jdbc.update(
        """
        insert into durable_work (
            target_kind, target_id, available_at, wake_version, lease_token, lease_until,
            route_key
        ) values (
            ?, ?, statement_timestamp() - ?::interval, 1, null, null, ?
        )
        """,
        targetKind,
        targetId,
        ageInterval,
        requiredEnvironmentId);
  }

  private int countDurableWork(String targetKind, Long targetId) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = ? and target_id = ?",
            Integer.class,
            targetKind,
            targetId);
    return count == null ? 0 : count;
  }

  private static void seedEnvironment(JdbcTemplate jdbc, EnvironmentId env) {
    Long ownerId = EnvironmentTestFixtures.insertOwner(jdbc);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)
        values (?, ?, ?, null, encode(sha256(convert_to(?, 'UTF8')), 'hex'),
            '{}'::jsonb, 0)
        on conflict (id) do nothing
        """,
        env.value(),
        ownerId,
        "env-" + env.value().toString(),
        "token-" + env.value());
  }

  /** 按 V1 environment_connection 表形状播种一条 daemon 连接路由，供 claim affinity 断言使用。 */
  private static void seedEnvironmentConnection(
      JdbcTemplate jdbc, EnvironmentId env, UUID node, String status) {
    seedEnvironment(jdbc, env);
    jdbc.update(
        """
        insert into environment_connection
            (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
             daemon_public_key, status, ready_metadata, last_seen_at, lease_until)
        values (?, ?, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(),
            decode(repeat('01', 32), 'hex'), ?, ?::jsonb, statement_timestamp(),
            statement_timestamp() + interval '60 seconds')
        on conflict (environment_id) do update
        set cluster_node_id = excluded.cluster_node_id,
            daemon_instance_id = excluded.daemon_instance_id,
            route_generation = excluded.route_generation,
            daemon_public_key = excluded.daemon_public_key,
            status = excluded.status,
            ready_metadata = excluded.ready_metadata,
            last_seen_at = excluded.last_seen_at,
            lease_until = excluded.lease_until
        """,
        env.value(),
        node,
        status,
        "READY".equals(status) ? "{}" : null);
  }
}
