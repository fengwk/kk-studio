package fun.fengwk.kkstudio.work;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** {@link DurableWorkStore} 对真实 PostgreSQL 的跃迁、路由、事务回滚与 NOTIFY 契约。 */
class DurableWorkStoreIntegrationTest {

  private static final Duration LEASE = Duration.ofSeconds(30);

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("kk_studio_work_test");

  private static JdbcClient jdbc;
  private static DataSourceTransactionManager transactions;

  private DurableWorkStore issues;
  private DurableWorkStore tools;
  private DurableWorkStore jobs;
  private DurableWorkStore schedules;

  @BeforeAll
  static void migrate() {
    POSTGRES.start();
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
    transactions = new DataSourceTransactionManager(dataSource);
  }

  @BeforeEach
  void reset() {
    jdbc.sql("delete from durable_work").update();
    issues = store("ISSUE", jdbc);
    tools = store("TOOL", jdbc);
    jobs = store("JOB", jdbc);
    schedules = store("SCHEDULE", jdbc);
  }

  /** 重复请求递增 wakeVersion 并把未来 due 拉回数据库此刻；不同 target type 互不可见。 */
  @Test
  void requestMergesWakesAndPullsDueForward() {
    UUID id = UUID.randomUUID();
    DurableWork first = issues.request(id);
    jdbc.sql(
            "update durable_work set available_at = statement_timestamp() + interval '5 minutes'"
                + " where target_id = :id")
        .param("id", id)
        .update();
    DurableWork merged = issues.request(id);

    assertEquals(1, first.wakeVersion());
    assertEquals(2, merged.wakeVersion());
    assertTrue(merged.availableAt().isBefore(first.availableAt().plusSeconds(300)));
    assertEquals(2L, issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow().claimedWakeVersion());
    assertTrue(jobs.find(id).isEmpty());
  }

  /** 相对延迟 wake 的 due 使用数据库时钟。 */
  @Test
  void delayedRequestUsesDatabaseClock() {
    UUID id = UUID.randomUUID();
    Duration delay = Duration.ofMinutes(10);
    Instant databaseTimeBefore =
        jdbc.sql("select clock_timestamp()").query(Timestamp.class).single().toInstant();

    DurableWork requested = issues.request(id, delay, null);

    Instant databaseTimeAfter =
        jdbc.sql("select clock_timestamp()").query(Timestamp.class).single().toInstant();
    assertFalse(requested.availableAt().isBefore(databaseTimeBefore.plus(delay).minusMillis(1)));
    assertFalse(requested.availableAt().isAfter(databaseTimeAfter.plus(delay).plusMillis(1)));
  }

  /** 已到期行只能被一个 worker 领取；租约有效期间新 wake 不影响所有权，续租按数据库时间延长。 */
  @Test
  void claimHonoursLeasesAndOrdersByDue() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    issues.request(first);
    issues.request(second);
    jobs.request(UUID.randomUUID());

    WorkClaim claim = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    assertEquals(first, claim.targetId());
    assertEquals(second, issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow().targetId());
    assertTrue(issues.claimNext(UUID.randomUUID(), LEASE).isEmpty());

    issues.request(first);
    assertTrue(issues.renew(claim, Duration.ofMinutes(5)));
    assertTrue(issues.find(first).orElseThrow().state().leaseUntil().isAfter(claim.leaseUntil()));
    assertThrows(
        IllegalArgumentException.class,
        () -> issues.renew(new WorkClaim(first, 1, UUID.randomUUID(), claim.leaseUntil()), LEASE));
  }

  /** 完成匹配当前 wake 时删除；处理期间到达的新 wake 让行释放租约并立即可再领取。 */
  @Test
  void completeDeletesOrReleasesForANewerWake() {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim stale = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    issues.request(id);

    assertTrue(issues.complete(stale).isPresent());
    DurableWork released = issues.find(id).orElseThrow();
    assertNull(released.leaseToken());

    WorkClaim current = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    assertEquals(2, current.claimedWakeVersion());
    assertTrue(issues.complete(current).isEmpty());
    assertTrue(issues.find(id).isEmpty());
    assertThrows(IllegalStateException.class, () -> issues.complete(current));
  }

  /** 重排按版本决定新 due：版本未变延后，有新 wake 时保留更早的 due；丢失所有权时明确拒绝。 */
  @Test
  void rescheduleDefersOrKeepsTheNewerWake() {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim claim = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    issues.reschedule(claim, Duration.ofMinutes(10));
    assertTrue(issues.claimNext(UUID.randomUUID(), LEASE).isEmpty());
    assertThrows(IllegalArgumentException.class, () -> issues.reschedule(claim, Duration.ZERO));

    UUID woken = UUID.randomUUID();
    issues.request(woken);
    WorkClaim busy = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    DurableWork wake = issues.request(woken);
    issues.reschedule(busy, Duration.ofMinutes(10));
    assertEquals(wake.availableAt(), issues.find(woken).orElseThrow().availableAt());
  }

  /** A reclaimed lease fences rescheduling and rolls back earlier writes. */
  @Test
  void rescheduleFencesAndRollsBackTheOldOwner() {
    UUID id = UUID.randomUUID();
    UUID sideEffect = UUID.randomUUID();
    Instant due = Instant.parse("2024-01-01T00:00:00.123Z");
    assertEquals(due, issues.requestAt(id, due).availableAt());
    WorkClaim old = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_id = :id")
        .param("id", id)
        .update();
    WorkClaim current = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TransactionTemplate(transactions)
                .executeWithoutResult(
                    status -> {
                      tools.request(sideEffect);
                      issues.reschedule(old, Duration.ofMinutes(10));
                    }));
    assertTrue(tools.find(sideEffect).isEmpty());
    assertEquals(current.leaseToken(), issues.find(id).orElseThrow().leaseToken());

    Duration delay = Duration.ofMinutes(10);
    Instant databaseTimeBefore =
        jdbc.sql("select clock_timestamp()").query(Timestamp.class).single().toInstant();
    issues.reschedule(current, delay);
    Instant databaseTimeAfter =
        jdbc.sql("select clock_timestamp()").query(Timestamp.class).single().toInstant();
    Instant scheduledAt = issues.find(id).orElseThrow().availableAt();
    assertFalse(scheduledAt.isBefore(databaseTimeBefore.plus(delay).minusMillis(1)));
    assertFalse(scheduledAt.isAfter(databaseTimeAfter.plus(delay).plusMillis(1)));
    assertTrue(issues.claimNext(UUID.randomUUID(), LEASE).isEmpty());
  }

  /** 过期租约可被他人重新领取，旧 claim 随即失去全部写权限。 */
  @Test
  void expiredLeaseIsReclaimedAndFencesTheOldOwner() {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim old = issues.claimNext(UUID.randomUUID(), Duration.ofMillis(1)).orElseThrow();
    jdbc.sql("select pg_sleep(0.01)").query(String.class).list();

    WorkClaim next = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    assertNotEquals(old.leaseToken(), next.leaseToken());
    assertThrows(IllegalArgumentException.class, () -> issues.renew(old, LEASE));
    assertThrows(IllegalArgumentException.class, () -> issues.complete(old));
    issues.delete(id);
    assertTrue(issues.find(id).isEmpty());
  }

  /** 第二连接持锁跨过有效期后，续租、事务内锁定、完成与释放都必须拒绝旧 claim。 */
  @Test
  void ownershipOperationsRejectClaimWhenLockWaitCrossesLeaseExpiry() throws Exception {
    UUID renewId = UUID.randomUUID();
    issues.request(renewId);
    WorkClaim renewClaim = issues.claimNext(UUID.randomUUID(), Duration.ofSeconds(2)).orElseThrow();
    runWithLockedClaim(
        renewClaim,
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> issues.renew(renewClaim, Duration.ofMinutes(1))),
        true);
    issues.delete(renewId);

    UUID lockId = UUID.randomUUID();
    issues.request(lockId);
    WorkClaim lockClaim = issues.claimNext(UUID.randomUUID(), Duration.ofSeconds(2)).orElseThrow();
    AtomicBoolean lockedCallbackCalled = new AtomicBoolean();
    assertFalse(
        runWithLockedClaim(
                lockClaim,
                () ->
                    new TransactionTemplate(transactions)
                        .execute(
                            status -> {
                              var claimed =
                                  issues.lockClaimed(
                                      lockClaim.targetId(),
                                      lockClaim.leaseToken(),
                                      () -> lockedCallbackCalled.set(true));
                              assertTrue(lockedCallbackCalled.get());
                              return claimed.isPresent();
                            }),
                true)
            .value());
    issues.delete(lockId);

    UUID completeId = UUID.randomUUID();
    issues.request(completeId);
    WorkClaim completeClaim =
        issues.claimNext(UUID.randomUUID(), Duration.ofSeconds(2)).orElseThrow();
    runWithLockedClaim(
        completeClaim,
        () -> assertThrows(IllegalArgumentException.class, () -> issues.complete(completeClaim)),
        true);
    issues.delete(completeId);

    UUID releaseId = UUID.randomUUID();
    issues.request(releaseId);
    WorkClaim releaseClaim =
        issues.claimNext(UUID.randomUUID(), Duration.ofSeconds(2)).orElseThrow();
    assertFalse(runWithLockedClaim(releaseClaim, () -> issues.release(releaseClaim), true).value());
    issues.delete(releaseId);
  }

  /** 续租确实等待短暂行锁后，以解锁后的数据库时间计算完整的新租期。 */
  @Test
  void renewalDeadlineStartsAtDatabaseTimeAfterLockWait() throws Exception {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim claim = issues.claimNext(UUID.randomUUID(), Duration.ofSeconds(30)).orElseThrow();
    Duration renewalLease = Duration.ofMinutes(2);

    var renewal = runWithLockedClaim(claim, () -> issues.renew(claim, renewalLease), false);

    assertTrue(renewal.value());
    Instant renewedDeadline = issues.find(id).orElseThrow().state().leaseUntil();
    assertFalse(
        renewedDeadline
            .minus(renewalLease)
            .truncatedTo(ChronoUnit.MILLIS)
            .isBefore(renewal.databaseTimeBeforeUnlock().truncatedTo(ChronoUnit.MILLIS)));
  }

  /** 释放租约使 Work 立即可被他人领取，且不改变 wakeVersion；失权时返回 false。 */
  @Test
  void releaseMakesWorkImmediatelyClaimableAndRejectsStaleClaims() {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim claim = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    assertEquals(1L, claim.claimedWakeVersion());

    // 伪造 token 释放返回 false
    assertFalse(
        issues.release(
            new WorkClaim(id, claim.claimedWakeVersion(), UUID.randomUUID(), claim.leaseUntil())));

    // 行不存在释放返回 false
    assertFalse(
        issues.release(
            new WorkClaim(
                UUID.randomUUID(),
                claim.claimedWakeVersion(),
                UUID.randomUUID(),
                claim.leaseUntil())));

    // 有效持有释放成功
    assertTrue(issues.release(claim));

    // 释放后原 claim 再次释放返回 false（幂等，不可再释放）
    assertFalse(issues.release(claim));

    // 释放后其他 worker 立即可以领取，wakeVersion 依然是 1
    UUID newOwner = UUID.randomUUID();
    WorkClaim next = issues.claimNext(newOwner, LEASE).orElseThrow();
    assertEquals(id, next.targetId());
    assertEquals(1L, next.claimedWakeVersion());
    assertEquals(newOwner, next.leaseToken());

    // 过期后释放返回 false
    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_id = :id")
        .param("id", id)
        .update();
    assertFalse(issues.release(next));
  }

  /** SCHEDULE 释放只清 claim；它精确拒绝旧 token、旧 wakeVersion 与过期租约。 */
  @Test
  void scheduleReleasePreservesDueAndRequiresExactClaim() {
    UUID id = UUID.randomUUID();
    schedules.request(id);
    jdbc.sql(
            "update durable_work set available_at = statement_timestamp() - interval '5 minutes'"
                + " where target_kind='SCHEDULE' and target_id=:id")
        .param("id", id)
        .update();
    WorkClaim claim = schedules.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    Instant futureDue = Instant.parse("2099-01-01T00:00:00Z");
    jdbc.sql(
            "update durable_work set available_at='2099-01-01T00:00:00Z' where target_kind='SCHEDULE' and target_id=:id")
        .param("id", id)
        .update();

    WorkClaim wrongToken =
        new WorkClaim(id, claim.claimedWakeVersion(), UUID.randomUUID(), claim.leaseUntil());
    assertFalse(schedules.releasePreservingDue(wrongToken));
    WorkClaim wrongVersion =
        new WorkClaim(id, claim.claimedWakeVersion() + 1, claim.leaseToken(), claim.leaseUntil());
    assertFalse(schedules.releasePreservingDue(wrongVersion));
    assertEquals(claim.leaseToken(), schedules.find(id).orElseThrow().leaseToken());

    assertTrue(schedules.releasePreservingDue(claim));
    var released = schedules.find(id).orElseThrow();
    assertEquals(futureDue, released.availableAt());
    assertEquals(claim.claimedWakeVersion(), released.wakeVersion());
    assertNull(released.leaseToken());

    schedules.request(id);
    WorkClaim next = schedules.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    schedules.request(id);
    assertFalse(schedules.releasePreservingDue(next));
    assertThrows(IllegalArgumentException.class, () -> schedules.finishUnchangedClaim(next, null));
    assertEquals(next.leaseToken(), schedules.find(id).orElseThrow().leaseToken());

    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() where target_kind='SCHEDULE'"
                + " and target_id=:id")
        .param("id", id)
        .update();
    var expired =
        new WorkClaim(
            id,
            schedules.find(id).orElseThrow().wakeVersion(),
            next.leaseToken(),
            next.leaseUntil());
    assertFalse(schedules.releasePreservingDue(expired));
    assertThrows(
        IllegalArgumentException.class, () -> schedules.finishUnchangedClaim(expired, null));
    assertFalse(issues.releasePreservingDue(claim));
  }

  /** 行锁 API 必须显式加入外层事务，且不接受错误或过期 token。 */
  @Test
  void lockRequiresTransactionAndRejectsWrongOrExpiredOwner() {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim claim = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    assertThrows(IllegalStateException.class, () -> issues.lock(id));
    assertThrows(IllegalStateException.class, () -> issues.lockClaimed(claim));
    TransactionTemplate tx = new TransactionTemplate(transactions);
    tx.executeWithoutResult(
        status -> {
          assertFalse(
              issues
                  .lockClaimed(
                      new WorkClaim(
                          id, claim.claimedWakeVersion(), UUID.randomUUID(), claim.leaseUntil()))
                  .isPresent());
          assertTrue(issues.lockClaimed(claim).isPresent());
          assertTrue(issues.lock(id).isPresent());
        });
    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_id = :id")
        .param("id", id)
        .update();
    tx.executeWithoutResult(status -> assertTrue(issues.lockClaimed(claim).isEmpty()));
  }

  /** 独立连接 NOWAIT 证明锁真实存在且持续至提交；竞争 claim 使用 SKIP LOCKED 返回空。 */
  @Test
  void lockHoldsRowUntilTransactionCompletes() throws SQLException {
    UUID id = UUID.randomUUID();
    issues.request(id);
    WorkClaim claim = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
    try (Connection competitor =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = competitor.createStatement()) {
      String lock =
          "select target_id from durable_work where target_id = '" + id + "' for update nowait";
      new TransactionTemplate(transactions)
          .executeWithoutResult(
              status -> {
                assertTrue(issues.lockClaimed(claim).isPresent());
                SQLException blocked =
                    assertThrows(SQLException.class, () -> statement.executeQuery(lock));
                assertEquals("55P03", blocked.getSQLState());
                // 使用独立连接，不加入持锁事务。
                DurableWorkStore competingStore =
                    store(
                        "ISSUE",
                        JdbcClient.create(
                            new DriverManagerDataSource(
                                POSTGRES.getJdbcUrl(),
                                POSTGRES.getUsername(),
                                POSTGRES.getPassword())));
                assertTrue(competingStore.claimNext(UUID.randomUUID(), LEASE).isEmpty());
              });
      try (var result = statement.executeQuery(lock)) {
        assertTrue(result.next(), "commit must release the ownership lock");
      }
    }
  }

  @Test
  void claimSkipsLockedPrefixAndLocksOnlyTheGlobalWinner() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    ServiceableRoutes routes = () -> new UUID[] {second, first};
    UUID blocked = new UUID(0, 1);
    UUID blockedAgain = new UUID(0, 2);
    UUID winner = new UUID(0, 3);
    UUID unbound = new UUID(0, 4);
    UUID other = new UUID(0, 5);
    jobs.request(blocked, first);
    jobs.request(blockedAgain, first);
    jobs.request(winner, first);
    jobs.request(unbound);
    jobs.request(other, second);
    jdbc.sql("update durable_work set available_at = statement_timestamp()").update();

    DriverManagerDataSource competitor =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    JdbcClient probe = JdbcClient.create(competitor);
    new TransactionTemplate(new DataSourceTransactionManager(competitor))
        .executeWithoutResult(
            ignored -> {
              probe
                  .sql("select target_id from durable_work order by target_id limit 2 for update")
                  .query(UUID.class)
                  .list();
              new TransactionTemplate(transactions)
                  .executeWithoutResult(
                      status -> {
                        assertEquals(
                            winner,
                            jobs.claimNext(UUID.randomUUID(), LEASE, routes)
                                .orElseThrow()
                                .targetId());
                        assertEquals(
                            List.of(unbound, other),
                            probe
                                .sql(
                                    "select target_id from durable_work where target_id >= ? order by target_id for update skip locked")
                                .param(winner)
                                .query(UUID.class)
                                .list());
                      });
            });
    assertEquals(unbound, jobs.claimNext(UUID.randomUUID(), LEASE).orElseThrow().targetId());
    assertEquals(
        blocked, jobs.claimNext(UUID.randomUUID(), LEASE, routes).orElseThrow().targetId());
  }

  /** 路由只按事务内回调返回的可服务路由键集合过滤，不解释路由键含义也不读取平台表。 */
  @Test
  void claimUsesServiceableRoutesInTransaction() {
    UUID routeKey = UUID.randomUUID();
    UUID targetId = UUID.randomUUID();
    tools.request(targetId, routeKey);
    assertTrue(tools.claimNext(UUID.randomUUID(), LEASE).isEmpty());
    assertTrue(
        tools.claimNext(UUID.randomUUID(), LEASE, () -> new UUID[] {UUID.randomUUID()}).isEmpty());
    WorkClaim claimed =
        tools
            .claimNext(
                UUID.randomUUID(),
                LEASE,
                () -> {
                  assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                  return new UUID[] {routeKey};
                })
            .orElseThrow();
    assertEquals(targetId, claimed.targetId());
    assertEquals(routeKey, claimed.routeKey());
  }

  /** 路由断线后旧租约过期不被无路由节点错领；工作中再次 wake 与路由键均保留，无路由排期不受影响。 */
  @Test
  void routeLossDuringLeaseDoesNotMisclaimOrSwallowWake() {
    UUID routeKey = UUID.randomUUID();
    UUID targetId = UUID.randomUUID();
    UUID scheduleId = UUID.randomUUID();
    tools.request(targetId, routeKey);
    schedules.request(scheduleId);

    WorkClaim first =
        tools.claimNext(UUID.randomUUID(), LEASE, () -> new UUID[] {routeKey}).orElseThrow();
    assertEquals(routeKey, first.routeKey());
    // 工作期间再次 wake，同时尝试改路由键被拒绝。
    tools.request(targetId);
    assertThrows(IllegalArgumentException.class, () -> tools.request(targetId, UUID.randomUUID()));

    // 路由断线（可服务集合变空）：即使租约过期，无该路由的节点也不能领取带路由键任务；无路由排期仍可认领。
    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() - interval '1 second'"
                + " where target_kind = 'TOOL' and target_id = :id")
        .param("id", targetId)
        .update();
    ServiceableRoutes disconnected = () -> new UUID[0];
    assertTrue(tools.claimNext(UUID.randomUUID(), LEASE, disconnected).isEmpty());
    WorkClaim scheduleClaim =
        schedules.claimNext(UUID.randomUUID(), LEASE, disconnected).orElseThrow();
    assertNull(scheduleClaim.routeKey());
    assertTrue(schedules.complete(scheduleClaim).isEmpty());

    // 路由恢复后新节点领到最新 wake（未吞唤醒）且路由键不变；旧持有者已失去租约所有权。
    WorkClaim reclaimed =
        tools.claimNext(UUID.randomUUID(), LEASE, () -> new UUID[] {routeKey}).orElseThrow();
    assertEquals(first.targetId(), reclaimed.targetId());
    assertEquals(2L, reclaimed.claimedWakeVersion());
    assertEquals(routeKey, reclaimed.routeKey());
    assertThrows(IllegalArgumentException.class, () -> tools.complete(first));
  }

  /** 集中只读契约：跨类型路由存在性检查与按目标类型批量读取 availableAt。 */
  @Test
  void queriesExposeRouteAssociationAndBatchAvailableAts() {
    DurableWorkQueries queries = new DurableWorkQueries(jdbc);
    UUID routeKey = UUID.randomUUID();
    UUID issueId = UUID.randomUUID();
    UUID toolId = UUID.randomUUID();
    UUID scheduleId = UUID.randomUUID();
    UUID missingId = UUID.randomUUID();
    issues.request(issueId, routeKey);
    tools.request(toolId, routeKey);
    DurableWork scheduled = schedules.request(scheduleId, Duration.ofMinutes(5), null);

    assertTrue(queries.existsByRouteKey(routeKey));
    assertFalse(queries.existsByRouteKey(UUID.randomUUID()));
    issues.delete(issueId);
    assertTrue(queries.existsByRouteKey(routeKey));
    tools.delete(toolId);
    assertFalse(queries.existsByRouteKey(routeKey));

    assertEquals(Map.of(), queries.findAvailableAts("SCHEDULE", List.of()));
    Map<UUID, Instant> dues =
        queries.findAvailableAts("SCHEDULE", List.of(scheduleId, missingId, issueId));
    assertEquals(Map.of(scheduleId, scheduled.availableAt()), dues);

    // 再次请求提前 due 后查询立即可见，不缓存陈旧快照。
    DurableWork woken = schedules.request(scheduleId);
    assertEquals(
        Map.of(scheduleId, woken.availableAt()),
        queries.findAvailableAts("SCHEDULE", List.of(scheduleId)));
  }

  /** 请求、完成与重排都在同一事务内发送 payload 为 target type 的提示；完成删除不发送。 */
  @Test
  void notifiesOnWritesThatLeaveOrCreateWork() throws SQLException {
    try (Connection listener = listen()) {
      UUID id = UUID.randomUUID();
      issues.request(id);
      assertEquals(List.of("ISSUE"), notifications(listener));

      issues.request(UUID.randomUUID());
      assertEquals(List.of("ISSUE"), notifications(listener));

      WorkClaim claim = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
      issues.request(id);
      assertEquals(List.of("ISSUE"), notifications(listener));

      assertTrue(issues.complete(claim).isPresent());
      assertEquals(List.of("ISSUE"), notifications(listener));

      WorkClaim current = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
      issues.reschedule(current, Duration.ZERO);
      assertEquals(List.of("ISSUE"), notifications(listener));

      WorkClaim last = issues.claimNext(UUID.randomUUID(), LEASE).orElseThrow();
      assertTrue(issues.complete(last).isEmpty());
      assertEquals(List.of(), notifications(listener));
    }
  }

  /** 无外层事务时由 DurableWorkJdbc 开启短事务；加入调用方事务后回滚必须同时撤销行与提示。 */
  @Test
  void rollbackRestoresMailboxAndSuppressesNotification() throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection listener = listen()) {
      assertThrows(
          IllegalStateException.class,
          () ->
              new TransactionTemplate(transactions)
                  .executeWithoutResult(
                      status -> {
                        issues.request(id);
                        throw new IllegalStateException("boom");
                      }));
      assertTrue(issues.find(id).isEmpty());
      assertEquals(List.of(), notifications(listener));
    }
  }

  @Test
  void rejectsInvalidArguments() {
    UUID id = UUID.randomUUID();
    assertThrows(IllegalArgumentException.class, () -> store(" ", jdbc));
    assertThrows(IllegalArgumentException.class, () -> store(null, jdbc));
    assertThrows(IllegalArgumentException.class, () -> store("custom", jdbc));
    assertThrows(IllegalArgumentException.class, () -> store("_CUSTOM", jdbc));
    assertThrows(IllegalArgumentException.class, () -> store("A".repeat(17), jdbc));
    assertDoesNotThrow(() -> store("CUSTOM_DRIVER", jdbc));
    assertThrows(NullPointerException.class, () -> issues.request(null));
    assertThrows(
        IllegalArgumentException.class, () -> issues.claimNext(UUID.randomUUID(), Duration.ZERO));
    assertThrows(NullPointerException.class, () -> issues.claimNext(null, LEASE));
    WorkClaim claim = new WorkClaim(id, 1L, UUID.randomUUID(), Instant.now().plusSeconds(30));
    assertThrows(
        IllegalArgumentException.class, () -> issues.reschedule(claim, Duration.ofMillis(-1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> issues.reschedule(claim, Duration.ofMillis(1).plusNanos(1)));
    assertThrows(IllegalStateException.class, () -> issues.complete(claim));
    assertThrows(IllegalStateException.class, () -> issues.reschedule(claim, Duration.ZERO));
  }

  private <T> LockedOperationResult<T> runWithLockedClaim(
      WorkClaim claim, Callable<T> operation, boolean waitForExpiry) throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try (Connection blocker =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = blocker.createStatement()) {
      blocker.setAutoCommit(false);
      int blockerPid;
      try (var result = statement.executeQuery("select pg_backend_pid()")) {
        assertTrue(result.next());
        blockerPid = result.getInt(1);
      }
      try (var result =
          statement.executeQuery(
              "select target_id from durable_work where target_kind = 'ISSUE' and target_id = '"
                  + claim.targetId()
                  + "' for update")) {
        assertTrue(result.next(), "the second connection must lock the claimed row");
      }

      Future<T> pending = executor.submit(operation);
      Instant leaseUntil = awaitOperationBlocked(statement, blockerPid, claim.targetId());
      if (waitForExpiry) {
        statement.execute(
            "select pg_sleep(greatest(0, extract(epoch from (lease_until - clock_timestamp()))"
                + " + 0.05)) from durable_work where target_id = '"
                + claim.targetId()
                + "'");
      } else {
        statement.execute("select pg_sleep(0.2)");
      }
      Instant databaseTimeBeforeUnlock = databaseNow(statement);
      if (waitForExpiry) {
        assertTrue(databaseTimeBeforeUnlock.isAfter(leaseUntil));
      }
      blocker.commit();
      T value = pending.get(5, TimeUnit.SECONDS);
      return new LockedOperationResult<>(value, databaseTimeBeforeUnlock);
    } finally {
      executor.shutdownNow();
    }
  }

  private static Instant awaitOperationBlocked(Statement statement, int blockerPid, UUID targetId)
      throws SQLException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      String query =
          "select a.query_start, w.lease_until, clock_timestamp()"
              + " from pg_stat_activity a join durable_work w on w.target_id = '"
              + targetId
              + "' where a.pid <> "
              + blockerPid
              + " and "
              + blockerPid
              + " = any(pg_blocking_pids(a.pid)) and a.wait_event_type = 'Lock'"
              + " and a.query ilike '%durable_work%'";
      try (var result = statement.executeQuery(query)) {
        if (result.next()) {
          Instant queryStartedAt = result.getTimestamp(1).toInstant();
          Instant leaseUntil = result.getTimestamp(2).toInstant();
          Instant observedAt = result.getTimestamp(3).toInstant();
          assertTrue(
              queryStartedAt.isBefore(leaseUntil),
              "the ownership operation query must start before lease expiry");
          assertTrue(
              observedAt.isBefore(leaseUntil),
              "the blocked operation must be observed before lease expiry");
          return leaseUntil;
        }
      }
      statement.execute("select pg_stat_clear_snapshot()");
      statement.execute("select pg_sleep(0.02)");
    }
    throw new AssertionError("the ownership operation was not observed blocked before timeout");
  }

  private static Instant databaseNow(Statement statement) throws SQLException {
    try (var result = statement.executeQuery("select clock_timestamp()")) {
      assertTrue(result.next());
      return result.getTimestamp(1).toInstant();
    }
  }

  private record LockedOperationResult<T>(T value, Instant databaseTimeBeforeUnlock) {}

  private static DurableWorkStore store(String targetType, JdbcClient storeJdbc) {
    return new DurableWorkStore(
        targetType,
        new JdbcDurableWorkJdbc(storeJdbc, transactions),
        (channel, payload) -> publishTestNotification(storeJdbc, channel, payload));
  }

  /**
   * Test-only stand-in for the transaction-aware bus: PostgreSQL still defers these hints to
   * commit.
   */
  private static void publishTestNotification(
      JdbcClient storeJdbc, String channel, String payload) {
    storeJdbc
        .sql("select pg_notify(:channel, :payload), true")
        .param("channel", channel)
        .param("payload", payload)
        .query((resultSet, rowNumber) -> resultSet.getBoolean(2))
        .single();
  }

  private static Connection listen() throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    try (Statement statement = connection.createStatement()) {
      statement.execute("listen " + DurableWorkStore.CHANNEL);
    }
    return connection;
  }

  private static List<String> notifications(Connection listener) throws SQLException {
    PGNotification[] received = listener.unwrap(PGConnection.class).getNotifications(200);
    List<String> payloads = new ArrayList<>();
    if (received != null) {
      for (PGNotification notification : received) {
        payloads.add(notification.getParameter());
      }
    }
    return payloads;
  }
}
