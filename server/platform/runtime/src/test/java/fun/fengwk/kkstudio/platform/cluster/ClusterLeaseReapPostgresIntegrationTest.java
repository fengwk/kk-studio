package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentWorkRoutes;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionTestSupport;
import fun.fengwk.kkstudio.work.DurableWorkJdbc;

import javax.sql.DataSource;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * PostgreSQL lease reaping coverage with independent connections and real lifecycle transactions.
 */
class ClusterLeaseReapPostgresIntegrationTest extends PostgresSchemaSupport {

  private static final Duration LEASE = Duration.ofSeconds(45);
  private static final Long THREAD_ID = TestIds.id(1);
  private static final Long ENVIRONMENT_ID = TestIds.id(2);
  private static final EnvironmentId ENVIRONMENT = EnvironmentId.of(ENVIRONMENT_ID);

  private JdbcClient jdbc;
  private JdbcTemplate jdbcTemplate;
  private DriverManagerDataSource dataSource;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection connection = newConnection()) {
      resetDatabase(connection);
      applyBaseline(connection);
    }
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
    jdbcTemplate = new JdbcTemplate(dataSource);
    seedThread();
  }

  /** Each reap is bounded to 128 and ordered by node lease; business rows stay untouched. */
  @Test
  void reapsOldestBoundedRowsWithoutTouchingBusinessStateOrLiveOwners() {
    seedExpiredBatch(101, 230);
    UUID environmentOwner = TestIds.key(500);
    UUID absentNode = TestIds.key(501);
    seedNode(environmentOwner, -7400);
    seedNode(TestIds.key(502), -7200);
    UUID withinGrace = TestIds.key(504);
    seedNode(withinGrace, -30);
    seedSubscription(withinGrace, -30);
    seedSubscription(absentNode, 600);
    seedSubscription(TestIds.key(503), -7200);
    seedEnvironmentConnection(environmentOwner, 3600);

    UUID localNode = TestIds.key(10);
    AtomicLong clock = new AtomicLong();
    try (var context = new AnnotationConfigApplicationContext()) {
      context.registerBean(
          PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
      context.registerBean(
          ClusterNodeLifecycle.class,
          () -> newLifecycle(localNode, clock, subscriptions(localNode, clock)));
      context.refresh();
      context.getBean(ClusterNodeLifecycle.class).heartbeat().join();

      assertEquals(5, count("realtime_subscription"));
      assertEquals(6, count("cluster_node"));
      assertEquals(1, count("realtime_subscription where lease_until > statement_timestamp()"));
      assertEquals(1, count("realtime_subscription where cluster_node_id = ?", TestIds.key(101)));
      assertEquals(1, count("realtime_subscription where cluster_node_id = ?", TestIds.key(102)));
      assertEquals(1, count("realtime_subscription where cluster_node_id = ?", absentNode));
      assertEquals(1, count("realtime_subscription where cluster_node_id = ?", withinGrace));
      assertEquals(1, count("cluster_node where id = ?", withinGrace));
      assertEquals(1, count("cluster_node where id = ?", TestIds.key(101)));
      assertEquals(1, count("cluster_node where id = ?", TestIds.key(102)));
      assertEquals(1, count("cluster_node where id = ?", TestIds.key(103)));
      assertEquals(0, count("cluster_node where id = ?", environmentOwner));
      assertEquals(
          "retained",
          jdbc.sql("select description from environment where id = ?")
              .param(ENVIRONMENT_ID)
              .query(String.class)
              .single());
      assertEquals(
          "retained",
          jdbc.sql(
                  "select recent_events->0->>'event' from environment_connection "
                      + "where environment_id = ?")
              .param(ENVIRONMENT_ID)
              .query(String.class)
              .single());
      assertTrue(
          jdbc.sql(
                  "select cluster_node_id = ? and ready_metadata->>'host' = 'retained' "
                      + "from environment_connection where environment_id = ?")
              .params(environmentOwner, ENVIRONMENT_ID)
              .query(Boolean.class)
              .single());
      assertEquals(
          "lease-test",
          jdbc.sql("select name from harness_thread where id = ?")
              .param(THREAD_ID)
              .query(String.class)
              .single());
    }
    assertEquals(0, count("cluster_node where id = ?", localNode));
  }

  /**
   * SKIP LOCKED lets a second real lifecycle reap disjoint rows before the first transaction
   * commits.
   */
  @Test
  void overlappingReapersProgressIndependentlyAndPreserveRenewalTransactions() throws Exception {
    seedExpiredBatch(601, 730);
    CountDownLatch beforeCommit = new CountDownLatch(1);
    CountDownLatch allowCommit = new CountDownLatch(1);
    PlatformTransactionManager heldCommitManager =
        new CommitBarrier(dataSource, beforeCommit, allowCommit);
    ClusterNodeLifecycle first = lifecycle(TestIds.key(20), new AtomicLong(), heldCommitManager);
    ClusterNodeLifecycle second = lifecycle(TestIds.key(21), new AtomicLong());
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      first.start();
      second.start();
      Future<?> firstHeartbeat = workers.submit(() -> first.heartbeat().join());
      assertTrue(
          beforeCommit.await(10, TimeUnit.SECONDS), "first reaper must reach transaction commit");
      Future<?> secondHeartbeat = workers.submit(() -> second.heartbeat().join());
      secondHeartbeat.get(5, TimeUnit.SECONDS);
      assertEquals(
          128,
          count("realtime_subscription"),
          "second transaction should reap the two unlocked rows");
      assertEquals(
          128, count("cluster_node where id >= ? and id <= ?", TestIds.key(601), TestIds.key(730)));
      allowCommit.countDown();
      firstHeartbeat.get(5, TimeUnit.SECONDS);
      assertEquals(0, count("realtime_subscription"));
      assertEquals(
          0, count("cluster_node where id >= ? and id <= ?", TestIds.key(601), TestIds.key(730)));
    } finally {
      allowCommit.countDown();
      workers.shutdownNow();
      first.stop();
      second.stop();
    }

    UUID renewedNode = TestIds.key(700);
    UUID unrelatedNode = TestIds.key(701);
    seedNode(renewedNode, -7200);
    seedSubscription(renewedNode, -7200);
    seedNode(unrelatedNode, -7200);
    seedSubscription(unrelatedNode, -7200);
    try (Connection connection = newConnection()) {
      connection.setAutoCommit(false);
      try (var statement =
          connection.prepareStatement(
              "update cluster_node set lease_until = statement_timestamp() + interval '10 minutes', "
                  + "updated_at = statement_timestamp() where id = ?")) {
        statement.setObject(1, renewedNode);
        statement.executeUpdate();
      }
      try (var statement =
          connection.prepareStatement(
              "update realtime_subscription set lease_until = statement_timestamp() + interval '10 minutes' "
                  + "where cluster_node_id = ?")) {
        statement.setObject(1, renewedNode);
        statement.executeUpdate();
      }
      ClusterNodeLifecycle reaper = lifecycle(TestIds.key(22), new AtomicLong());
      try {
        reaper.start();
        reaper.heartbeat().join();
        connection.commit();
        assertEquals(1, count("cluster_node where id = ?", renewedNode));
        assertEquals(1, count("realtime_subscription where cluster_node_id = ?", renewedNode));
        assertEquals(0, count("cluster_node where id = ?", unrelatedNode));
        assertEquals(0, count("realtime_subscription where cluster_node_id = ?", unrelatedNode));
      } finally {
        reaper.stop();
      }
    }
  }

  /** 节点租约过期即回收，即使环境连接仍未过期；连接行保留，节点按同一 ID 重新登记后路由与实时订阅立即恢复。 */
  @Test
  void expiredNodeWithLiveConnectionIsReapedAndHeartbeatRestoresRouting() {
    UUID nodeA = TestIds.key(10);
    UUID nodeB = TestIds.key(810);
    ClusterProperties properties = properties();
    JdbcClusterNodeRegistry registryA = new JdbcClusterNodeRegistry(jdbc, nodeA, properties);
    JdbcClusterNodeRegistry registryB = new JdbcClusterNodeRegistry(jdbc, nodeB, properties);
    EnvironmentOwnerRoutes ownerRoutesA = new EnvironmentOwnerRoutes(jdbc, nodeA, properties);
    seedNode(nodeB, -7200);
    seedEnvironmentConnection(nodeB, 3600);
    seedSubscription(nodeB, 3600);

    // 节点租约过期后，跨节点路由、实时订阅与节点存在判断都不再选中它。
    assertTrue(ownerRoutesA.route(ENVIRONMENT).isEmpty());
    assertTrue(ownerRoutesA.runtimeRoute(ENVIRONMENT).isEmpty());
    assertTrue(registryA.liveInternalOrigin(nodeB).isEmpty());
    assertFalse(new ClusterNodePresence(jdbc, nodeA).hasOtherActiveNodes());
    assertFalse(
        new RealtimeSubscriptionService(jdbc, nodeA, properties).hasRemoteSubscription(THREAD_ID));
    // 本机工作认领只看连接租约，不依赖节点注册行。
    assertTrue(
        Arrays.asList(new EnvironmentWorkRoutes(durableWorkJdbc(), nodeB).find())
            .contains(ENVIRONMENT_ID));

    TransactionTemplate transaction =
        new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    int reaped = transaction.execute(status -> registryA.reapExpiredNodes(LEASE));
    assertEquals(1, reaped);
    assertEquals(0, count("cluster_node where id = ?", nodeB));
    assertEquals(1, count("environment_connection where environment_id = ?", ENVIRONMENT_ID));
    assertTrue(ownerRoutesA.route(ENVIRONMENT).isEmpty());
    assertTrue(ownerRoutesA.runtimeRoute(ENVIRONMENT).isEmpty());
    assertTrue(registryA.liveInternalOrigin(nodeB).isEmpty());
    assertFalse(new ClusterNodePresence(jdbc, nodeA).hasOtherActiveNodes());
    assertFalse(
        new RealtimeSubscriptionService(jdbc, nodeA, properties).hasRemoteSubscription(THREAD_ID));
    assertTrue(
        Arrays.asList(new EnvironmentWorkRoutes(durableWorkJdbc(), nodeB).find())
            .contains(ENVIRONMENT_ID));

    // 行丢失后心跳补偿注册同一 ID，未过期连接随即恢复跨节点路由与实时订阅。
    assertFalse(registryB.heartbeatLocalNode(LEASE));
    registryB.registerLocalNode(URI.create("https://node-b.internal:8443"), LEASE);
    Optional<ClusterOwnerRoute> route = ownerRoutesA.route(ENVIRONMENT);
    assertTrue(route.isPresent());
    assertFalse(route.get().local());
    assertEquals(nodeB, route.get().nodeInstanceId());
    assertTrue(ownerRoutesA.runtimeRoute(ENVIRONMENT).isPresent());
    assertEquals(
        Optional.of(URI.create("https://node-b.internal:8443")),
        registryA.liveInternalOrigin(nodeB));
    assertTrue(new ClusterNodePresence(jdbc, nodeA).hasOtherActiveNodes());
    assertTrue(
        new RealtimeSubscriptionService(jdbc, nodeA, properties).hasRemoteSubscription(THREAD_ID));
  }

  private DurableWorkJdbc durableWorkJdbc() {
    return new DurableWorkJdbc() {
      @Override
      public <T> Optional<T> queryOne(String sql, RowMapper<T> rowMapper, Object... arguments) {
        return jdbc.sql(sql).params(arguments).query(rowMapper).optional();
      }

      @Override
      public int update(String sql, Object... arguments) {
        return jdbc.sql(sql).params(arguments).update();
      }

      @Override
      public <T> T inTransaction(Supplier<T> callback) {
        return callback.get();
      }

      @Override
      public boolean transactionActive() {
        return false;
      }
    };
  }

  /**
   * Missing local lease rows recover by upsert/resync; stop fences callbacks and removes only this
   * instance.
   */
  @Test
  void heartbeatRecoversReapedRowsAndStopPreventsResurrection() throws Exception {
    AtomicLong clock = new AtomicLong();
    AtomicInteger resyncs = new AtomicInteger();
    CountDownLatch resyncStarted = new CountDownLatch(1);
    CountDownLatch continueResync = new CountDownLatch(1);
    UUID nodeId = TestIds.key(40);
    UUID otherNode = TestIds.key(900);
    RealtimeSubscriptionService subscriptions = subscriptions(nodeId, clock);
    ClusterNodeLifecycle lifecycle = lifecycle(nodeId, clock, subscriptions);
    seedNode(otherNode, 3600);

    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      lifecycle.start();
      subscriptions.register(
          THREAD_ID,
          () -> {
            resyncStarted.countDown();
            await(continueResync);
            lifecycle.heartbeat().join();
            subscriptions.register(THREAD_ID, resyncs::incrementAndGet);
            resyncs.incrementAndGet();
          });
      seedSubscription(otherNode, 3600);
      jdbc.sql(
              "update cluster_node set lease_until = statement_timestamp() - interval '2 hours', "
                  + "updated_at = statement_timestamp() - interval '3 hours' where id = ?")
          .param(nodeId)
          .update();
      jdbc.sql(
              "update realtime_subscription set lease_until = statement_timestamp() - interval '2 hours' "
                  + "where cluster_node_id = ?")
          .param(nodeId)
          .update();
      ClusterNodeLifecycle reaper = lifecycle(TestIds.key(41), new AtomicLong());
      try {
        reaper.start();
        reaper.heartbeat().join();
      } finally {
        reaper.stop();
      }
      assertEquals(0, count("cluster_node where id = ?", nodeId));
      assertEquals(0, count("realtime_subscription where cluster_node_id = ?", nodeId));

      clock.set(Duration.ofSeconds(60).toNanos());
      Future<?> recovering = workers.submit(() -> lifecycle.heartbeat().join());
      assertTrue(resyncStarted.await(5, TimeUnit.SECONDS));
      assertEquals(1, count("cluster_node where id = ?", nodeId));
      assertEquals(1, count("realtime_subscription where cluster_node_id = ?", nodeId));

      workers.submit(() -> lifecycle.stop()).get(5, TimeUnit.SECONDS);
      continueResync.countDown();
      recovering.get(5, TimeUnit.SECONDS);
      assertEquals(1, resyncs.get());
      assertFalse(subscriptions.renewLocalSubscriptions());
      assertEquals(0, count("cluster_node where id = ?", nodeId));
      assertEquals(0, count("realtime_subscription where cluster_node_id = ?", nodeId));
      assertEquals(1, count("cluster_node where id = ?", otherNode));
      assertEquals(1, count("realtime_subscription where cluster_node_id = ?", otherNode));
    } finally {
      continueResync.countDown();
      lifecycle.stop();
      workers.shutdownNow();
    }
  }

  /**
   * The one-second PostgreSQL statement timeout bounds a heartbeat blocked by a subscription table
   * lock.
   */
  @Test
  void subscriptionTableLockCannotHangHeartbeat() throws Exception {
    ClusterNodeLifecycle lifecycle = lifecycle(TestIds.key(50), new AtomicLong());
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try (Connection blocker = newConnection()) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("lock table realtime_subscription in access exclusive mode");
      }
      lifecycle.start();
      Future<?> heartbeat = worker.submit(() -> lifecycle.heartbeat().join());
      heartbeat.get(5, TimeUnit.SECONDS);
      assertTrue(lifecycle.isRunning());
      blocker.rollback();
    } finally {
      worker.shutdownNow();
      lifecycle.stop();
    }
  }

  private ClusterNodeLifecycle lifecycle(UUID nodeId, AtomicLong clock) {
    return lifecycle(nodeId, clock, new DataSourceTransactionManager(dataSource));
  }

  private ClusterNodeLifecycle lifecycle(
      UUID nodeId, AtomicLong clock, PlatformTransactionManager transactionManager) {
    return lifecycle(nodeId, clock, subscriptions(nodeId, clock), transactionManager);
  }

  private ClusterNodeLifecycle lifecycle(
      UUID nodeId, AtomicLong clock, RealtimeSubscriptionService subscriptions) {
    return lifecycle(nodeId, clock, subscriptions, new DataSourceTransactionManager(dataSource));
  }

  private ClusterNodeLifecycle lifecycle(
      UUID nodeId,
      AtomicLong clock,
      RealtimeSubscriptionService subscriptions,
      PlatformTransactionManager transactionManager) {
    ClusterNodeLifecycle lifecycle = newLifecycle(nodeId, clock, subscriptions);
    lifecycle.configureReapTransaction(transactionManager);
    return lifecycle;
  }

  private ClusterNodeLifecycle newLifecycle(
      UUID nodeId, AtomicLong clock, RealtimeSubscriptionService subscriptions) {
    ClusterProperties properties = properties();
    return new ClusterNodeLifecycle(
        new JdbcClusterNodeRegistry(jdbc, nodeId, properties),
        properties,
        subscriptions,
        clock::get);
  }

  private RealtimeSubscriptionService subscriptions(UUID nodeId, AtomicLong clock) {
    return RealtimeSubscriptionTestSupport.withClock(jdbc, nodeId, properties(), clock::get);
  }

  private static ClusterProperties properties() {
    ClusterProperties properties = new ClusterProperties();
    properties.setInternalUrl("https://cluster-test.internal:8443");
    properties.setSecret("cluster-test-secret-0123456789abcdef");
    properties.setNodeLease(LEASE);
    properties.setHeartbeatInterval(LEASE.minusSeconds(1));
    return properties;
  }

  private void seedExpiredBatch(int first, int last) {
    jdbc.sql(
            """
        with seeded as (
            insert into cluster_node (id, internal_url, lease_until, updated_at)
            select lpad(to_hex(i), 32, '0')::uuid, 'https://expired.internal',
                statement_timestamp() - (7200 + i) * interval '1 second',
                statement_timestamp() - (7260 + i) * interval '1 second'
            from generate_series(?, ?) as i
            returning id, lease_until
        )
        insert into realtime_subscription (thread_id, cluster_node_id, lease_until)
        select ?, id, lease_until from seeded
        """)
        .params(first, last, THREAD_ID)
        .update();
  }

  private void seedNode(UUID nodeId, long secondsFromNow) {
    jdbc.sql(
            """
        insert into cluster_node (id, internal_url, lease_until, updated_at)
        values (?, 'https://expired.internal',
            statement_timestamp() + (? * interval '1 second'),
            statement_timestamp() + (? * interval '1 second') - interval '1 minute')
        """)
        .params(nodeId, secondsFromNow, secondsFromNow)
        .update();
  }

  private void seedSubscription(UUID nodeId, long secondsFromNow) {
    jdbc.sql(
            """
        insert into realtime_subscription (thread_id, cluster_node_id, lease_until)
        values (?, ?, statement_timestamp() + (? * interval '1 second'))
        """)
        .params(THREAD_ID, nodeId, secondsFromNow)
        .update();
  }

  private void seedEnvironmentConnection(UUID owner, long secondsFromNow) {
    Long ownerUserId = EnvironmentTestFixtures.insertOwner(jdbcTemplate);
    jdbc.sql(
            """
        insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)
        values (?, ?, 'lease-test-environment', 'retained', repeat('a', 64),
            '{}'::jsonb, 0)
        """)
        .params(ENVIRONMENT_ID, ownerUserId)
        .update();
    jdbc.sql(
            """
        insert into environment_connection
            (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
             daemon_public_key, status, ready_metadata, recent_events, last_seen_at, lease_until)
        values (?, ?, ?, gen_random_uuid(), gen_random_uuid(), decode(repeat('01', 32), 'hex'),
            'READY', '{"host":"retained"}'::jsonb, '[{"event":"retained"}]'::jsonb,
            statement_timestamp() + (? * interval '1 second') - interval '1 minute',
            statement_timestamp() + (? * interval '1 second'))
        """)
        .params(ENVIRONMENT_ID, owner, TestIds.key(998), secondsFromNow, secondsFromNow)
        .update();
  }

  private void seedThread() {
    Long session = TestIds.id(3);
    Long entry = TestIds.id(4);
    jdbc.sql("insert into harness_session (id, title, created_at) values (?, 'lease-test', now())")
        .params(session)
        .update();
    jdbc.sql(
            """
        insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at)
        values (?, ?, null, 'ROOT', '{}'::jsonb, 0, 0, now())
        """)
        .params(entry, session)
        .update();
    jdbc.sql(
            """
        insert into harness_thread (id, session_id, head_entry_id, request_hash, name,
            root_thread_id, kind, max_output_tokens, execution_control, next_command_sequence,
            version, created_at, updated_at)
        values (?, ?, ?, repeat('b', 64), 'lease-test', ?, 'USER', null,
            'RUNNABLE', 1, 0, now(), now())
        """)
        .params(THREAD_ID, session, entry, THREAD_ID)
        .update();
  }

  private long count(String relation, Object... parameters) {
    return jdbcTemplate.queryForObject("select count(*) from " + relation, Long.class, parameters);
  }

  private static final class CommitBarrier extends DataSourceTransactionManager {
    private final CountDownLatch atCommit;
    private final CountDownLatch release;

    private CommitBarrier(DataSource dataSource, CountDownLatch atCommit, CountDownLatch release) {
      super(dataSource);
      this.atCommit = atCommit;
      this.release = release;
    }

    @Override
    protected void prepareForCommit(DefaultTransactionStatus status) {
      atCommit.countDown();
      await(release);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("test did not release the barrier");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }
}
