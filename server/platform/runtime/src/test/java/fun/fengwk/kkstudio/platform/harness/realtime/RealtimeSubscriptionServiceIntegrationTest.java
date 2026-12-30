package fun.fengwk.kkstudio.platform.harness.realtime;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 真实 PostgreSQL：订阅租约、cluster_node 租约、注销与节点退出共同决定其它节点能否为该 Thread 发布 realtime。
 *
 * <p>每个查询都使用新的服务实例，避免一秒缓存掩盖租约状态变化；核心断言是“只有订阅行与节点行同时新鲜时才存在远端订阅”。
 */
class RealtimeSubscriptionServiceIntegrationTest extends PostgresSchemaSupport {

  private static final UUID NODE_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID NODE_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final Long SESSION = 1118481L;
  private static final Long ENTRY = 2236962L;
  private static final Long THREAD = 3355443L;
  private static final Long OTHER_THREAD = 4473924L;
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";

  private Connection physical;
  private SingleConnectionDataSource dataSource;
  private JdbcClient jdbc;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }
    physical = newConnection();
    dataSource = new SingleConnectionDataSource(physical, true);
    jdbc = JdbcClient.create(dataSource);
    seedThread();
    seedNode(NODE_A, Duration.ofSeconds(45).toMillis());
  }

  @AfterEach
  void tearDown() throws SQLException {
    try (var acquired = physical) {
      if (dataSource != null) {
        dataSource.destroy();
        assertTrue(acquired.isClosed());
      }
    }
  }

  /** 无订阅行时，其它节点不得为该 Thread 发布 realtime。 */
  @Test
  void noSubscriptionHasNoRemoteSubscription() {
    assertFalse(remoteView().hasRemoteSubscription(THREAD));
  }

  /** 登记后其它节点看到有效订阅；本节点自己的订阅不算远端。 */
  @Test
  void registeredSubscriptionIsRemoteOnlyForAnotherNode() {
    RealtimeSubscriptionService owner = localService();
    owner.register(THREAD, () -> {});

    assertTrue(subscriptionLeaseIsFresh());
    assertTrue(remoteView().hasRemoteSubscription(THREAD));
    assertFalse(localService().hasRemoteSubscription(THREAD));
  }

  /** 订阅租约过期后，即使节点仍存活也不再跨节点发布。 */
  @Test
  void expiredSubscriptionLeaseHasNoRemoteSubscription() {
    localService().register(THREAD, () -> {});
    expireSubscriptionLease();

    assertFalse(remoteView().hasRemoteSubscription(THREAD));
  }

  /** 节点租约过期后，即使订阅行仍存在也不再跨节点发布。 */
  @Test
  void expiredNodeLeaseHasNoRemoteSubscription() {
    localService().register(THREAD, () -> {});
    expireNodeLease();

    assertFalse(remoteView().hasRemoteSubscription(THREAD));
  }

  /** 末个订阅释放后立即删除远端可见的租约行。 */
  @Test
  void unregisterRemovesRemoteSubscription() {
    RealtimeSubscriptionService owner = localService();
    owner.register(THREAD, () -> {});
    assertTrue(remoteView().hasRemoteSubscription(THREAD));

    owner.unregister(THREAD, Runnable::run);

    assertFalse(remoteView().hasRemoteSubscription(THREAD));
  }

  /** 节点正常退出清理本节点全部订阅；之后心跳式续租或迟到的新登记都不得复活已释放的 Thread。 */
  @Test
  void releaseRemovesEveryLocalSubscriptionAndStopsRenewal() {
    RealtimeSubscriptionService owner = localService();
    owner.register(THREAD, () -> {});
    assertTrue(remoteView().hasRemoteSubscription(THREAD));

    owner.releaseLocalSubscriptions();
    owner.register(THREAD, () -> {});
    owner.renewLocalSubscriptions();

    assertFalse(remoteView().hasRemoteSubscription(THREAD));
  }

  /** 心跳续租恢复过期或缺失的租约行，使远端重新可见。 */
  @Test
  void renewalRefreshesExpiredAndRecreatesMissingRows() {
    RealtimeSubscriptionService owner = localService();
    owner.register(THREAD, () -> {});
    expireSubscriptionLease();
    assertFalse(remoteView().hasRemoteSubscription(THREAD));

    owner.renewLocalSubscriptions();
    assertTrue(remoteView().hasRemoteSubscription(THREAD));

    jdbc.sql("delete from realtime_subscription where thread_id = ? and cluster_node_id = ?")
        .params(THREAD, NODE_A)
        .update();
    owner.renewLocalSubscriptions();
    assertTrue(remoteView().hasRemoteSubscription(THREAD));
  }

  @Test
  void badForeignKeyDoesNotPreventHealthyLeaseRecovery() {
    var owner = localService();
    owner.register(THREAD, () -> {});
    assertThrows(DataIntegrityViolationException.class, () -> owner.register(ENTRY, () -> {}));
    expireSubscriptionLease();
    assertFalse(owner.renewLocalSubscriptions());
    assertTrue(subscriptionLeaseIsFresh());
  }

  /** 会话删除逐个级联锁住订阅行；批量续租不得持有一行等待另一行，否则删除会话会死锁失败。 */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void renewalNeverDeadlocksWithCascadingThreadDeletion(boolean reversed) throws Exception {
    renewDuringDeletion(reversed, null);
    assertEquals(
        0, jdbc.sql("select count(*) from realtime_subscription").query(Integer.class).single());
  }

  @Test
  void failureWhileRenewalWaitsReleasesLockBeforeShutdown() {
    var failure = new AssertionError("abort deletion");
    assertSame(
        failure, assertThrows(AssertionError.class, () -> renewDuringDeletion(false, failure)));
    assertEquals(0, failure.getSuppressed().length);
    assertEquals(
        2, jdbc.sql("select count(*) from realtime_subscription").query(Integer.class).single());
  }

  private static AutoCloseable begin(Connection connection) throws SQLException {
    connection.setAutoCommit(false);
    return connection::rollback;
  }

  private static AutoCloseable shutdown(ExecutorService executor) {
    return () -> {
      executor.shutdown();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "renewal still blocked");
    };
  }

  private void renewDuringDeletion(boolean reversed, AssertionError failure) throws Exception {
    seedThread(OTHER_THREAD);
    var owner = localService();
    owner.register(THREAD, () -> {});
    owner.register(OTHER_THREAD, () -> {});
    Long first = reversed ? OTHER_THREAD : THREAD;
    Long second = reversed ? THREAD : OTHER_THREAD;
    var executor = Executors.newSingleThreadExecutor();
    try (var stop = shutdown(executor);
        Connection deletion = newConnection();
        Connection observer = newConnection();
        var rollback = begin(deletion)) {
      deleteThread(deletion, first);
      var renewal = executor.submit(owner::renewLocalSubscriptions);
      awaitLockWait(observer);
      if (failure != null) {
        throw failure;
      }
      try (var statement = deletion.createStatement()) {
        statement.execute("set local lock_timeout = '500ms'");
      }
      deleteThread(deletion, second);
      deletion.commit();
      assertFalse(renewal.get(10, TimeUnit.SECONDS));
    }
  }

  /** 单行回退补登被删除事务锁住时，不得挡住后续批次中未加锁且租约即将到期订阅的续租。 */
  @Test
  @SuppressWarnings("unchecked")
  void lockedRowFallbackDoesNotStarveLaterBatchRenewals() throws Exception {
    var ids = new ArrayList<Long>();
    for (int i = 0; i < 200; i++) {
      Long id = nextTestId();
      seedThread(id);
      ids.add(id);
    }
    var owner = localService();
    for (Long id : ids) {
      owner.register(id, () -> {});
    }
    var field = RealtimeSubscriptionService.class.getDeclaredField("localThreads");
    field.setAccessible(true);
    var order = new ArrayList<>(((Map<Long, ?>) field.get(owner)).keySet());
    List<Long> laterBatch = order.subList(128, order.size());
    String placeholders = String.join(",", Collections.nCopies(laterBatch.size(), "?"));
    Object[] params = Stream.concat(Stream.of(NODE_A), laterBatch.stream()).toArray();
    jdbc.sql(
            "update realtime_subscription set lease_until = statement_timestamp() + interval '1500 milliseconds'"
                + " where cluster_node_id = ? and thread_id in ("
                + placeholders
                + ")")
        .params(params)
        .update();

    var executor = Executors.newSingleThreadExecutor();
    try (var stop = shutdown(executor);
        Connection locker = newConnection();
        Connection observer = newConnection();
        Connection reader = newConnection();
        var rollback = begin(locker)) {
      try (var ps =
          locker.prepareStatement(
              "select thread_id from realtime_subscription where cluster_node_id = ? and thread_id in (?, ?, ?) for update")) {
        ps.setObject(1, NODE_A);
        ps.setObject(2, order.get(0));
        ps.setObject(3, order.get(1));
        ps.setObject(4, order.get(2));
        try (ResultSet rows = ps.executeQuery()) {
          int locked = 0;
          while (rows.next()) {
            locked++;
          }
          assertEquals(3, locked);
        }
      }
      var renewal = executor.submit(owner::renewLocalSubscriptions);
      awaitLockWait(observer);
      Thread.sleep(2200);
      int expired;
      try (var ps =
          reader.prepareStatement(
              "select count(*) from realtime_subscription where cluster_node_id = ?"
                  + " and lease_until <= statement_timestamp() and thread_id in ("
                  + placeholders
                  + ")")) {
        for (int i = 0; i < params.length; i++) {
          ps.setObject(i + 1, params[i]);
        }
        try (ResultSet rows = ps.executeQuery()) {
          assertTrue(rows.next());
          expired = rows.getInt(1);
        }
      }
      assertEquals(
          0, expired, "later unlocked batches expired behind a locked row fallback upsert");
      locker.rollback();
      renewal.get(10, TimeUnit.SECONDS);
    } finally {
      owner.releaseLocalSubscriptions();
    }
  }

  private static void deleteThread(Connection connection, Long id) throws SQLException {
    try (var statement = connection.prepareStatement("delete from harness_thread where id = ?")) {
      statement.setObject(1, id);
      assertEquals(1, statement.executeUpdate());
    }
  }

  private static void awaitLockWait(Connection observer) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    try (var statement = observer.createStatement()) {
      while (System.nanoTime() < deadline) {
        try (var rows =
            statement.executeQuery(
                "select 1 from pg_stat_activity where datname = current_database()"
                    + " and wait_event_type = 'Lock'")) {
          if (rows.next()) {
            return;
          }
        }
        Thread.sleep(10);
      }
    }
    throw new AssertionError("renewal never waited for the deleting transaction");
  }

  private RealtimeSubscriptionService localService() {
    return service(NODE_A);
  }

  private RealtimeSubscriptionService remoteView() {
    return service(NODE_B);
  }

  private RealtimeSubscriptionService service(UUID localNodeId) {
    ClusterProperties properties = new ClusterProperties();
    properties.setInternalUrl("https://node-a.internal:8443");
    properties.setSecret(SECRET);
    properties.setNodeLease(Duration.ofSeconds(45));
    properties.setHeartbeatInterval(Duration.ofSeconds(15));
    return new RealtimeSubscriptionService(jdbc, localNodeId, properties);
  }

  private boolean subscriptionLeaseIsFresh() {
    Boolean fresh =
        jdbc.sql(
                """
                select lease_until > statement_timestamp() + interval '40 seconds'
                    and lease_until < statement_timestamp() + interval '50 seconds'
                from realtime_subscription
                where thread_id = ? and cluster_node_id = ?
                """)
            .params(THREAD, NODE_A)
            .query(Boolean.class)
            .single();
    return Boolean.TRUE.equals(fresh);
  }

  private void expireSubscriptionLease() {
    jdbc.sql(
            "update realtime_subscription set lease_until = statement_timestamp() - interval '1 second'"
                + " where thread_id = ? and cluster_node_id = ?")
        .params(THREAD, NODE_A)
        .update();
  }

  private void expireNodeLease() {
    jdbc.sql(
            "update cluster_node set updated_at = statement_timestamp() - interval '2 minutes',"
                + " lease_until = statement_timestamp() - interval '1 second' where id = ?")
        .param(NODE_A)
        .update();
  }

  private void seedNode(UUID nodeInstanceId, long leaseMillis) {
    jdbc.sql(
            """
            insert into cluster_node (id, internal_url, lease_until, updated_at)
            values (?, ?,
                statement_timestamp() + (? * interval '1 millisecond'),
                statement_timestamp())
            """)
        .params(nodeInstanceId, "https://" + nodeInstanceId + ".internal:8443", leaseMillis)
        .update();
  }

  private void seedThread() {
    jdbc.sql("insert into harness_session (id, title, created_at) values (?, 'realtime', now())")
        .param(SESSION)
        .update();
    jdbc.sql(
            """
            insert into harness_entry (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count, created_at)
            values (?, ?, null, 'ROOT', '{}'::jsonb, 0, 0, now())
            """)
        .params(ENTRY, SESSION)
        .update();
    seedThread(THREAD);
  }

  private void seedThread(Long id) {
    jdbc.sql(
            """
            insert into harness_thread
                (id, session_id, head_entry_id, request_hash, name, root_thread_id,
                 yolo_enabled_by_user_id, kind, max_output_tokens, execution_control,
                 input_through_sequence, next_command_sequence, version, created_at, updated_at)
            values (?, ?, ?, repeat('a', 64), ?, ?, null, 'USER',
                null,
                'RUNNABLE', 0, 1, 0, now(), now())
            """)
        .params(id, SESSION, ENTRY, id.toString(), id)
        .update();
  }
}
