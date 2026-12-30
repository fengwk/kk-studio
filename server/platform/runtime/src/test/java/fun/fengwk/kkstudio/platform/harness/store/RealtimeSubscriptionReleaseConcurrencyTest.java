package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 节点退出清理订阅时不等待正在删除会话的事务，否则两者按相反顺序锁多行会死锁。 */
class RealtimeSubscriptionReleaseConcurrencyTest {
  private static final Long SECOND = TestIds.id(576460752169205761L);

  @Test
  void nodeReleaseSkipsRowsLockedBySessionDeletion() throws Exception {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var dataSource = PostgresqlHarnessStoreFixture.dataSource();
    var jdbc = new JdbcTemplate(dataSource);
    var baseline = StoreTestSupport.seedThreadBaseline(store);
    Long first = baseline.threadId();
    jdbc.update(
        """
        insert into harness_thread select (jsonb_populate_record(t,
          jsonb_build_object('id', ?::text, 'root_thread_id', ?::text, 'name', 'second'))).*
        from harness_thread t where id = ?
        """,
        SECOND,
        SECOND,
        first);
    UUID nodeA = UUID.randomUUID();
    UUID nodeB = UUID.randomUUID();
    var serviceA = service(nodeA);
    var serviceB = service(nodeB);
    // 浏览器先打开第二个 Thread，再打开第一个。
    serviceA.register(SECOND, () -> {});
    serviceA.register(first, () -> {});
    serviceB.register(first, () -> {});
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                new BuiltinAgentDriver(mock(TurnResolver.class), mock(ModelProcessor.class))),
            () -> new CompactionConfig(20_000));
    var executor = Executors.newFixedThreadPool(2);
    try (Connection gate = dataSource.getConnection()) {
      gate.setAutoCommit(false);
      try (PreparedStatement lock =
          gate.prepareStatement(
              "select 1 from realtime_subscription where thread_id=? and cluster_node_id=? for update")) {
        lock.setObject(1, first);
        lock.setObject(2, nodeB);
        lock.executeQuery();
      }
      var deletion =
          executor.submit(
              () ->
                  runtime.deleteBranch(
                      baseline.sessionId(), baseline.threadId(), ids -> {}, ids -> {}));
      awaitBlocked(jdbc);

      executor.submit(serviceA::releaseLocalSubscriptions).get(10, TimeUnit.SECONDS);
      assertEquals(
          List.of(first),
          jdbc.queryForList(
              "select thread_id from realtime_subscription where cluster_node_id = ?",
              Long.class,
              nodeA));

      gate.rollback();
      deletion.get(20, TimeUnit.SECONDS);
      assertEquals(
          0L, jdbc.queryForObject("select count(*) from realtime_subscription", Long.class));
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  private static void awaitBlocked(JdbcTemplate jdbc) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (System.nanoTime() < deadline) {
      if (jdbc.queryForObject(
              "select count(*) from pg_stat_activity where datname=current_database()"
                  + " and cardinality(pg_blocking_pids(pid))>0",
              Integer.class)
          > 0) {
        return;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("session deletion did not wait");
  }

  private static RealtimeSubscriptionService service(UUID node) {
    var properties = new ClusterProperties();
    properties.setInternalUrl("https://node-a.internal:8443");
    properties.setSecret("test-cluster-secret-0123456789abcdef");
    properties.setNodeLease(Duration.ofSeconds(45));
    properties.setHeartbeatInterval(Duration.ofSeconds(15));
    return new RealtimeSubscriptionService(
        JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource()), node, properties);
  }
}
