package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionTestSupport;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PostgreSQL lease reaping coverage with independent connections and real lifecycle transactions.
 */
class ClusterLeaseReapPostgresIntegrationTest extends PostgresSchemaSupport {

  private static final Duration LEASE = Duration.ofSeconds(45);
  private static final UUID THREAD_ID = id(1);
  private static final UUID ENVIRONMENT_ID = id(2);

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

  /** Each reap is bounded to 128, ordered by lease, respects grace and live environment owners. */
  @Test
  void reapsOldestBoundedRowsWithoutTouchingBusinessStateOrLiveOwners() {
    seedExpiredBatch(101, 230);
    UUID environmentOwner = id(500);
    UUID absentNode = id(501);
    seedNode(environmentOwner, -7200);
    seedNode(id(502), -7200);
    UUID withinGrace = id(504);
    seedNode(withinGrace, -30);
    seedSubscription(withinGrace, -30);
    seedSubscription(absentNode, 600);
    seedSubscription(id(503), -7200);
    seedEnvironmentConnection(environmentOwner, 3600);

    UUID localNode = id(10);
    AtomicLong clock = new AtomicLong();
    try (var context = new AnnotationConfigApplicationContext()) {
      context.registerBean(
          PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
      context.registerBean(
          ClusterNodeLifecycle.class,
          () -> newLifecycle(localNode, clock, subscriptions(localNode, clock)));
      context.refresh();
      context.getBean(ClusterNodeLifecycle.class).heartbeat();

      assertEquals(5, count("realtime_subscription"));
      assertEquals(6, count("cluster_node"));
      assertEquals(1, count("realtime_subscription where lease_until > statement_timestamp()"));
      assertEquals(1, count("realtime_subscription where node_instance_id = ?", id(101)));
      assertEquals(1, count("realtime_subscription where node_instance_id = ?", id(102)));
      assertEquals(1, count("realtime_subscription where node_instance_id = ?", absentNode));
      assertEquals(1, count("realtime_subscription where node_instance_id = ?", withinGrace));
      assertEquals(1, count("cluster_node where instance_id = ?", withinGrace));
      assertEquals(1, count("cluster_node where instance_id = ?", id(101)));
      assertEquals(1, count("cluster_node where instance_id = ?", id(102)));
      assertEquals(1, count("cluster_node where instance_id = ?", environmentOwner));
      assertEquals(
          "retained",
          jdbc.sql("select note from environment where id = ?")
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
                  "select owner_node_id = ? and ready_metadata->>'host' = 'retained' "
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
    assertEquals(0, count("cluster_node where instance_id = ?", localNode));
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
    ClusterNodeLifecycle first = lifecycle(id(20), new AtomicLong(), heldCommitManager);
    ClusterNodeLifecycle second = lifecycle(id(21), new AtomicLong());
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      first.start();
      second.start();
      Future<?> firstHeartbeat = workers.submit(first::heartbeat);
      assertTrue(
          beforeCommit.await(10, TimeUnit.SECONDS), "first reaper must reach transaction commit");
      Future<?> secondHeartbeat = workers.submit(second::heartbeat);
      secondHeartbeat.get(5, TimeUnit.SECONDS);
      assertEquals(
          128,
          count("realtime_subscription"),
          "second transaction should reap the two unlocked rows");
      assertEquals(
          128, count("cluster_node where instance_id >= ? and instance_id <= ?", id(601), id(730)));
      allowCommit.countDown();
      firstHeartbeat.get(5, TimeUnit.SECONDS);
      assertEquals(0, count("realtime_subscription"));
      assertEquals(
          0, count("cluster_node where instance_id >= ? and instance_id <= ?", id(601), id(730)));
    } finally {
      allowCommit.countDown();
      workers.shutdownNow();
      first.stop();
      second.stop();
    }

    UUID renewedNode = id(700);
    UUID unrelatedNode = id(701);
    seedNode(renewedNode, -7200);
    seedSubscription(renewedNode, -7200);
    seedNode(unrelatedNode, -7200);
    seedSubscription(unrelatedNode, -7200);
    try (Connection connection = newConnection()) {
      connection.setAutoCommit(false);
      try (var statement =
          connection.prepareStatement(
              "update cluster_node set lease_until = statement_timestamp() + interval '10 minutes', "
                  + "last_seen_at = statement_timestamp() where instance_id = ?")) {
        statement.setObject(1, renewedNode);
        statement.executeUpdate();
      }
      try (var statement =
          connection.prepareStatement(
              "update realtime_subscription set lease_until = statement_timestamp() + interval '10 minutes' "
                  + "where node_instance_id = ?")) {
        statement.setObject(1, renewedNode);
        statement.executeUpdate();
      }
      ClusterNodeLifecycle reaper = lifecycle(id(22), new AtomicLong());
      try {
        reaper.start();
        reaper.heartbeat();
        connection.commit();
        assertEquals(1, count("cluster_node where instance_id = ?", renewedNode));
        assertEquals(1, count("realtime_subscription where node_instance_id = ?", renewedNode));
        assertEquals(0, count("cluster_node where instance_id = ?", unrelatedNode));
        assertEquals(0, count("realtime_subscription where node_instance_id = ?", unrelatedNode));
      } finally {
        reaper.stop();
      }
    }
  }

  /**
   * A concurrent connection takeover makes the whole reap transaction roll back; retry follows
   * commit.
   */
  @Test
  void nowaitYieldsAtomicallyToEnvironmentConnectionTakeover() throws Exception {
    UUID activeOwner = id(800);
    UUID staleNode = id(801);
    seedNode(activeOwner, -7200);
    seedNode(staleNode, -7200);
    seedSubscription(staleNode, -7200);
    seedEnvironmentConnection(staleNode, -120);
    AtomicLong clock = new AtomicLong();
    ClusterNodeLifecycle lifecycle = lifecycle(id(30), clock);
    try (Connection takeover = newConnection()) {
      takeover.setAutoCommit(false);
      try (var statement =
          takeover.prepareStatement(
              "update environment_connection set owner_node_id = ?, lease_token = ?, status = 'CONNECTING', "
                  + "last_seen_at = statement_timestamp(), lease_until = statement_timestamp() + interval '1 hour' "
                  + "where environment_id = ? and lease_until <= statement_timestamp()")) {
        statement.setObject(1, activeOwner);
        statement.setObject(2, id(999));
        statement.setObject(3, ENVIRONMENT_ID);
        assertEquals(1, statement.executeUpdate());
      }
      lifecycle.start();
      lifecycle.heartbeat();
      assertEquals(
          1,
          count("realtime_subscription where node_instance_id = ?", staleNode),
          "failed NOWAIT must roll back the earlier subscription delete");
      assertEquals(1, count("cluster_node where instance_id = ?", activeOwner));
      assertEquals(1, count("cluster_node where instance_id = ?", staleNode));
      takeover.commit();
      clock.addAndGet(Duration.ofSeconds(60).toNanos());
      lifecycle.heartbeat();
      assertEquals(0, count("realtime_subscription where node_instance_id = ?", staleNode));
      assertEquals(0, count("cluster_node where instance_id = ?", staleNode));
      assertEquals(1, count("cluster_node where instance_id = ?", activeOwner));
      assertEquals(1, count("environment_connection where environment_id = ?", ENVIRONMENT_ID));
    } finally {
      lifecycle.stop();
    }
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
    UUID nodeId = id(40);
    UUID otherNode = id(900);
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
            lifecycle.heartbeat();
            subscriptions.register(THREAD_ID, resyncs::incrementAndGet);
            resyncs.incrementAndGet();
          });
      seedSubscription(otherNode, 3600);
      jdbc.sql(
              "update cluster_node set lease_until = statement_timestamp() - interval '2 hours', "
                  + "last_seen_at = statement_timestamp() - interval '3 hours' where instance_id = ?")
          .param(nodeId)
          .update();
      jdbc.sql(
              "update realtime_subscription set lease_until = statement_timestamp() - interval '2 hours' "
                  + "where node_instance_id = ?")
          .param(nodeId)
          .update();
      ClusterNodeLifecycle reaper = lifecycle(id(41), new AtomicLong());
      try {
        reaper.start();
        reaper.heartbeat();
      } finally {
        reaper.stop();
      }
      assertEquals(0, count("cluster_node where instance_id = ?", nodeId));
      assertEquals(0, count("realtime_subscription where node_instance_id = ?", nodeId));

      clock.set(Duration.ofSeconds(60).toNanos());
      Future<?> recovering = workers.submit(lifecycle::heartbeat);
      assertTrue(resyncStarted.await(5, TimeUnit.SECONDS));
      assertEquals(1, count("cluster_node where instance_id = ?", nodeId));
      assertEquals(1, count("realtime_subscription where node_instance_id = ?", nodeId));

      workers.submit(() -> lifecycle.stop()).get(5, TimeUnit.SECONDS);
      continueResync.countDown();
      recovering.get(5, TimeUnit.SECONDS);
      assertEquals(1, resyncs.get());
      assertFalse(subscriptions.renewLocalSubscriptions());
      assertEquals(0, count("cluster_node where instance_id = ?", nodeId));
      assertEquals(0, count("realtime_subscription where node_instance_id = ?", nodeId));
      assertEquals(1, count("cluster_node where instance_id = ?", otherNode));
      assertEquals(1, count("realtime_subscription where node_instance_id = ?", otherNode));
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
    ClusterNodeLifecycle lifecycle = lifecycle(id(50), new AtomicLong());
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try (Connection blocker = newConnection()) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("lock table realtime_subscription in access exclusive mode");
      }
      lifecycle.start();
      Future<?> heartbeat = worker.submit(lifecycle::heartbeat);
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
            insert into cluster_node (instance_id, internal_url, lease_until, last_seen_at)
            select lpad(to_hex(i), 32, '0')::uuid, 'https://expired.internal',
                statement_timestamp() - (7200 + i) * interval '1 second',
                statement_timestamp() - (7260 + i) * interval '1 second'
            from generate_series(?, ?) as i
            returning instance_id, lease_until
        )
        insert into realtime_subscription (thread_id, node_instance_id, lease_until)
        select ?, instance_id, lease_until from seeded
        """)
        .params(first, last, THREAD_ID)
        .update();
  }

  private void seedNode(UUID nodeId, long secondsFromNow) {
    jdbc.sql(
            """
        insert into cluster_node (instance_id, internal_url, lease_until, last_seen_at)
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
        insert into realtime_subscription (thread_id, node_instance_id, lease_until)
        values (?, ?, statement_timestamp() + (? * interval '1 second'))
        """)
        .params(THREAD_ID, nodeId, secondsFromNow)
        .update();
  }

  private void seedEnvironmentConnection(UUID owner, long secondsFromNow) {
    UUID ownerUserId = EnvironmentTestFixtures.insertOwner(jdbcTemplate);
    jdbc.sql(
            """
        insert into environment (id, owner_user_id, name, note, registration_token_hash, daemon_config, version)
        values (?, ?, 'lease-test-environment', 'retained', repeat('a', 64),
            '{}'::jsonb, 0)
        """)
        .params(ENVIRONMENT_ID, ownerUserId)
        .update();
    jdbc.sql(
            """
        insert into environment_connection
            (environment_id, owner_node_id, lease_token, daemon_instance_id, route_generation,
             daemon_public_key, status, ready_metadata, recent_events, last_seen_at, lease_until)
        values (?, ?, ?, gen_random_uuid(), gen_random_uuid(), decode(repeat('01', 32), 'hex'),
            'READY', '{"host":"retained"}'::jsonb, '[{"event":"retained"}]'::jsonb,
            statement_timestamp() + (? * interval '1 second') - interval '1 minute',
            statement_timestamp() + (? * interval '1 second'))
        """)
        .params(ENVIRONMENT_ID, owner, id(998), secondsFromNow, secondsFromNow)
        .update();
  }

  private void seedThread() {
    UUID session = id(3);
    UUID entry = id(4);
    jdbc.sql("insert into harness_session (id, name, created_at) values (?, 'lease-test', now())")
        .params(session)
        .update();
    jdbc.sql(
            """
        insert into harness_entry (id, session_id, parent_entry_id, entry_type, payload, path_turn_count, path_tool_call_count, created_at)
        values (?, ?, null, 'ROOT', '{}'::jsonb, 0, 0, now())
        """)
        .params(entry, session)
        .update();
    jdbc.sql(
            """
        insert into harness_thread (id, session_id, head_entry_id, creation_request_hash, name,
            root_thread_id, kind, constraints, execution_control, next_command_sequence,
            version, created_at, updated_at)
        values (?, ?, ?, repeat('b', 64), 'lease-test', ?, 'USER', '{}'::jsonb,
            'RUNNABLE', 1, 0, now(), now())
        """)
        .params(THREAD_ID, session, entry, THREAD_ID)
        .update();
  }

  private long count(String relation, Object... parameters) {
    return jdbcTemplate.queryForObject("select count(*) from " + relation, Long.class, parameters);
  }

  private static UUID id(long value) {
    return new UUID(0L, value);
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
