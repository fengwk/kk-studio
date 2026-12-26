package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.HarnessStoreWorkContract;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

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
          for (UUID id : seeded.toolIds()) {
            tx.work().request(new WorkTarget(WorkTargetType.TOOL, id), WAITING_ENVIRONMENT);
          }
        });
    seedReadyEnvironmentLease(WAITING_ENVIRONMENT);
    UUID online = seeded.toolIds().get(0);
    UUID future = seeded.toolIds().get(1);
    UUID leased = seeded.toolIds().get(2);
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
    expireLease(new WorkTarget(WorkTargetType.TOOL, leased));
    forceWorkAvailable(new WorkTarget(WorkTargetType.TOOL, leased));
    assertTrue(
        store.transaction(tx -> tx.tools().listEnvironmentWaits(seeded.toolIds())).stream()
            .allMatch(row -> row.workAvailable() && row.workFreshnessAt() == null));
    assertEquals(
        List.of(),
        store.transaction(tx -> tx.tools().listEnvironmentWaits(List.of(UUID.randomUUID()))));
  }

  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    seedEnvironment(jdbc, EnvironmentId.parse("11111111-1111-1111-1111-111111111111"));
    seedEnvironment(jdbc, EnvironmentId.parse("22222222-2222-2222-2222-222222222222"));
    seedEnvironment(jdbc, EnvironmentId.parse("33333333-3333-3333-3333-333333333333"));
    seedEnvironment(jdbc, EnvironmentId.parse("44444444-4444-4444-4444-444444444444"));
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
                ?, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid(),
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
            environmentId.value()));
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
    EnvironmentId env = EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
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
    seedEnvironmentConnection(
        jdbc, EnvironmentId.parse("11111111-1111-1111-1111-111111111111"), node1, "READY");
    seedEnvironmentConnection(
        jdbc, EnvironmentId.parse("22222222-2222-2222-2222-222222222222"), node2, "READY");
    seedEnvironmentConnection(
        jdbc, EnvironmentId.parse("33333333-3333-3333-3333-333333333333"), node1, "READY");
    jdbc.update(
        "update environment_connection set last_seen_at = statement_timestamp() - interval '20 seconds', lease_until = statement_timestamp() - interval '10 seconds' where environment_id = ?",
        UUID.fromString("33333333-3333-3333-3333-333333333333"));
    seedEnvironmentConnection(
        jdbc, EnvironmentId.parse("44444444-4444-4444-4444-444444444444"), node1, "CONNECTING");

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
                  EnvironmentId.parse("11111111-1111-1111-1111-111111111111"));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed2.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed2.toolId()),
                  EnvironmentId.parse("22222222-2222-2222-2222-222222222222"));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed3.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed3.toolId()),
                  EnvironmentId.parse("33333333-3333-3333-3333-333333333333"));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(toolSeed4.threadId()).orElseThrow();
          tx.work()
              .request(
                  new WorkTarget(WorkTargetType.TOOL, toolSeed4.toolId()),
                  EnvironmentId.parse("44444444-4444-4444-4444-444444444444"));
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
  private static Instant persistedLeaseUntil(JdbcTemplate jdbc, UUID targetId) {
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
  private static long remainingLeaseMillis(JdbcTemplate jdbc, UUID targetId) {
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
  private static long remainingDueWaitMillis(JdbcTemplate jdbc, UUID targetId) {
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
    UUID threadId = baseline.threadId();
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
    EnvironmentId env = EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
    seedEnvironmentConnection(jdbc, env, node1, "READY");

    SeededTool seededTool = seedTool(store);
    UUID toolId = seededTool.toolId();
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
        "update environment_connection set owner_authorization_epoch = 1 where environment_id = ?",
        env.value());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node1))
            .isEmpty());
    jdbc.update(
        "update environment_connection set owner_authorization_epoch = 0 where environment_id = ?",
        env.value());
    jdbc.update(
        "update studio_user set disabled_at = current_timestamp where id = (select owner_user_id from environment where id = ?)",
        env.value());
    assertTrue(
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE_30S, node1))
            .isEmpty());
    jdbc.update(
        "update studio_user set disabled_at = null where id = (select owner_user_id from environment where id = ?)",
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

  private static void seedEnvironment(JdbcTemplate jdbc, EnvironmentId env) {
    UUID ownerId = EnvironmentTestFixtures.insertOwner(jdbc);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)
        values (?, ?, ?, null, encode(sha256(convert_to(?, 'UTF8')), 'hex'),
            '{}'::jsonb, 0)
        on conflict (id) do nothing
        """,
        env.value(),
        ownerId,
        "env-" + env.value().toString().substring(0, 8),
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
