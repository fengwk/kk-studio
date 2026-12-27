package fun.fengwk.kkstudio.work;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 真实 PostgreSQL 17 并发压测：递归 CTE 认领不漏、不重、不饥饿，游标、哨兵与锁边界正确。 */
class DurableWorkClaimConcurrencyTest {

  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Instant OLD_DUE = Instant.parse("2020-01-01T00:00:00Z");

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17").withDatabaseName("kk_studio_work_claim_test");

  private static JdbcClient jdbc;
  private static DataSourceTransactionManager transactions;
  private DurableWorkStore jobs;

  @BeforeAll
  static void migrate() {
    POSTGRES.start();
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
    transactions = new DataSourceTransactionManager(dataSource);
  }

  @BeforeEach
  void reset() {
    jdbc.sql("delete from durable_work").update();
    jobs = new DurableWorkStore("JOB", new JdbcDurableWorkJdbc(jdbc, transactions), (ch, p) -> {});
  }

  @Test
  void concurrentClaimsAcrossOverlappingRoutesDoNotDuplicateOrLoseRows() throws Exception {
    UUID envA = UUID.randomUUID();
    UUID envB = UUID.randomUUID();
    UUID envC = UUID.randomUUID();
    List<UUID> pool = new ArrayList<>();
    try (Connection connection = dataSourceConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "insert into durable_work (target_kind, target_id, available_at, wake_version,"
                    + " lease_token, lease_until, required_environment_id)"
                    + " values ('JOB', ?, ?, 1, null, null, ?)")) {
      for (int i = 0; i < 1200; i++) {
        UUID id = new UUID(0, i * 31L + 7);
        pool.add(id);
        UUID env =
            switch (i % 4) {
              case 0 -> null;
              case 1 -> envA;
              case 2 -> envB;
              default -> envC;
            };
        statement.setObject(1, id);
        // 大量行共享完全相同的 available_at，迫使游标依靠 (available_at, target_id) 严格前进。
        statement.setTimestamp(2, Timestamp.from(i % 2 == 0 ? OLD_DUE : OLD_DUE.plusMillis(i)));
        statement.setObject(3, env);
        statement.addBatch();
      }
      statement.executeBatch();
    }

    UUID[][] routes = {
      new UUID[] {envA, envB},
      new UUID[] {envA, envB, envA},
      new UUID[] {envA},
      new UUID[] {envB},
      new UUID[] {envB, envA},
      new UUID[0]
    };
    int workers = 16;
    var stop = new AtomicBoolean();
    var start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(workers + 2)) {
      List<Future<Void>> futures = new ArrayList<>();
      for (int w = 0; w < workers; w++) {
        UUID[] route = routes[w % routes.length];
        futures.add(
            executor.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  long counter = 0;
                  while (!stop.get()) {
                    var claimOpt = jobs.claimNext(UUID.randomUUID(), LEASE, () -> route);
                    if (claimOpt.isEmpty()) {
                      continue;
                    }
                    WorkClaim claim = claimOpt.get();
                    UUID env = claim.requiredEnvironmentId();
                    boolean allowed = env == null || Arrays.asList(route).contains(env);
                    assertTrue(allowed, "claimed a row outside the serviceable environment set");
                    // 租约为 60s 不会在测试内自然过期：只要未主动归还，令牌必须始终能锁行成功。
                    // 若另一认领者重复拿到同一行，这里的 lease_token 已被覆盖而返回空。
                    assertTrue(
                        Boolean.TRUE.equals(
                            new TransactionTemplate(transactions)
                                .execute(status -> jobs.lockClaimed(claim).isPresent())),
                        "two workers owned overlapping unexpired leases for " + claim.targetId());
                    int action = (int) (counter++ % 5);
                    switch (action) {
                      case 0 -> {
                        jobs.renew(claim, Duration.ofSeconds(60));
                        assertTrue(jobs.release(claim));
                      }
                      case 1 -> jobs.complete(claim);
                      case 2 -> jobs.reschedule(claim, Duration.ZERO);
                      case 3 -> {
                        if (!jobs.releasePreservingDue(claim)) {
                          assertTrue(jobs.release(claim));
                        }
                      }
                      default -> {
                        Thread.sleep(1);
                        assertTrue(jobs.release(claim));
                      }
                    }
                  }
                  return null;
                }));
      }
      // 并发唤醒（含对正持有租约的行 wake）验证与认领/完成/归还的锁序与新鲜字段。
      for (int k = 0; k < 2; k++) {
        futures.add(
            executor.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  int index = 0;
                  while (!stop.get()) {
                    jobs.request(pool.get((index++ * 37) % pool.size()));
                    Thread.sleep(2);
                  }
                  return null;
                }));
      }
      start.countDown();
      Thread.sleep(3000);
      stop.set(true);
      for (Future<Void> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    }

    // 压测结束后单线程排空：所有无环境或 A/B 环境的到期任务必须最终全部可认领，绝不遗漏或饥饿。
    drainAllEligible(envA, envB);
    Long remainingEligible =
        jdbc.sql(
                "select count(*) from durable_work where target_kind = 'JOB'"
                    + " and (required_environment_id is null or required_environment_id in (?, ?))"
                    + " and available_at <= statement_timestamp()"
                    + " and (lease_until is null or lease_until <= statement_timestamp())")
            .params(envA, envB)
            .query(Long.class)
            .single();
    assertEquals(0L, remainingEligible);
  }

  private void drainAllEligible(UUID envA, UUID envB) {
    while (true) {
      var next = jobs.claimNext(UUID.randomUUID(), LEASE, () -> new UUID[] {envA, envB});
      if (next.isEmpty()) {
        return;
      }
      jobs.complete(next.get());
    }
  }

  @Test
  void largeLockedPrefixWithSameDueIsSkippedPromptlyAndOnlyWinnerLocked() throws Exception {
    UUID envA = UUID.randomUUID();
    try (Connection connection = dataSourceConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "insert into durable_work (target_kind, target_id, available_at, wake_version)"
                    + " values ('JOB', ?, ?, 1)")) {
      for (int i = 0; i < 20000; i++) {
        statement.setObject(1, new UUID(0, i));
        statement.setTimestamp(2, Timestamp.from(OLD_DUE));
        statement.addBatch();
      }
      statement.executeBatch();
    }
    try (Connection locker = dataSourceConnection()) {
      locker.setAutoCommit(false);
      try (Statement s = locker.createStatement()) {
        try (ResultSet rs =
            s.executeQuery(
                "select target_id from durable_work where target_kind = 'JOB'"
                    + " order by available_at, target_id limit 15000 for update")) {
          int locked = 0;
          while (rs.next()) {
            locked++;
          }
          assertEquals(15000, locked);
        }
      }

      long start = System.nanoTime();
      var claim = jobs.claimNext(UUID.randomUUID(), LEASE, () -> new UUID[] {envA, envA});
      long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
      assertTrue(claim.isPresent());
      assertEquals(new UUID(0, 15000), claim.get().targetId());
      assertTrue(
          elapsedMs < 5000,
          "skipping 15k locked rows must not recurse into stack overflow or quadratic scans: "
              + elapsedMs);
      assertNotNull(claim.get().leaseToken());
      assertEquals(1L, claim.get().claimedWakeVersion());
      assertEquals(1L, jobs.find(claim.get().targetId()).orElseThrow().state().wakeVersion());

      try (Connection probe = dataSourceConnection();
          Statement ps = probe.createStatement()) {
        probe.setAutoCommit(false);
        long unlocked = 0;
        try (ResultSet rs =
            ps.executeQuery(
                "select target_id from durable_work where lease_token is null for update skip locked")) {
          while (rs.next()) {
            unlocked++;
          }
        }
        assertEquals(4999L, unlocked);
      }
      locker.rollback();
    }

    try (Connection locker = dataSourceConnection();
        Statement s = locker.createStatement()) {
      locker.setAutoCommit(false);
      try (ResultSet rs =
          s.executeQuery(
              "select target_id from durable_work where target_kind = 'JOB' for update")) {
        while (rs.next()) {
          // drain cursor to ensure all rows locked before claimNext
        }
      }
      long start = System.nanoTime();
      assertTrue(jobs.claimNext(UUID.randomUUID(), LEASE, () -> new UUID[] {envA}).isEmpty());
      assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 3000);
      locker.rollback();
    }
    assertEquals(new UUID(0, 0), jobs.claimNext(UUID.randomUUID(), LEASE).orElseThrow().targetId());
  }

  private static Connection dataSourceConnection() throws Exception {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }
}
