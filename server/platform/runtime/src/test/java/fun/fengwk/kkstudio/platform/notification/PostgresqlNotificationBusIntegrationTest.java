package fun.fengwk.kkstudio.platform.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkNotifications;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Integration contract for PostgreSQL-backed notification delivery and listener recovery. */
class PostgresqlNotificationBusIntegrationTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final Map<String, String> WORK_ROUTES =
      Map.of("THREAD", "harness", "TOOL", "harness", "MODEL", "harness", "SCHEDULE", "workspace");
  private static final String CONTROL_PROBE = "commit_probe";
  private static final String REALTIME_PROBE = "realtime_probe";

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("kk_studio_notification_test");

  static {
    POSTGRES.start();
  }

  private RecordingDataSource dataSource;
  private JdbcTemplate jdbc;
  private TransactionTemplate transactionTemplate;
  private PostgresNotificationBus bus;

  @BeforeEach
  void setUp() {
    DriverManagerDataSource delegate = new DriverManagerDataSource();
    delegate.setDriverClassName(Driver.class.getName());
    delegate.setUrl(POSTGRES.getJdbcUrl());
    delegate.setUsername(POSTGRES.getUsername());
    delegate.setPassword(POSTGRES.getPassword());
    dataSource = new RecordingDataSource(delegate);
    jdbc = new JdbcTemplate(dataSource);
    transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    var realtimeTopics = new HashSet<>(Set.of(REALTIME_PROBE));
    bus =
        new PostgresNotificationBus(
            new JdbcTemplate(dataSource),
            realtimeTopics,
            () -> Duration.ofMillis(20),
            () -> Duration.ofMillis(20));
    // The listener split is fixed at construction even if the caller revises its set.
    realtimeTopics.clear();
  }

  @AfterEach
  void tearDown() {
    if (bus != null) {
      bus.close();
    }
  }

  @Test
  void dispatchesOnlyKnownWorkTypesAfterCommitAndEnforcesUtf8PayloadLimit() throws Exception {
    BlockingQueue<String> events = new LinkedBlockingQueue<>();
    registerDispatchers(events);
    bus.subscribe(CONTROL_PROBE, events::add, () -> {});
    bus.start();
    assertAllDispatchersWoke(events);

    ExecutorService transactionThread = Executors.newSingleThreadExecutor();
    CountDownLatch published = new CountDownLatch(1);
    CountDownLatch allowCommit = new CountDownLatch(1);
    try {
      var pendingCommit =
          transactionThread.submit(
              () ->
                  transactionTemplate.executeWithoutResult(
                      status -> {
                        bus.publish(CONTROL_PROBE, "committed-after-release");
                        published.countDown();
                        awaitLatch(allowCommit);
                      }));
      assertTrue(published.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
      bus.publish(CONTROL_PROBE, "while-open");
      assertEquals("while-open", take(events), "the earlier uncommitted hint must stay invisible");
      allowCommit.countDown();
      pendingCommit.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      assertEquals("committed-after-release", take(events));

      String accepted = "界".repeat(2666) + "x";
      assertEquals(7999, accepted.getBytes(StandardCharsets.UTF_8).length);
      bus.publish(CONTROL_PROBE, accepted);
      assertEquals(accepted, take(events));
      String rejected = "界".repeat(2666) + "xx";
      assertEquals(8000, rejected.getBytes(StandardCharsets.UTF_8).length);
      assertThrows(IllegalArgumentException.class, () -> bus.publish(CONTROL_PROBE, rejected));

      for (var route : WORK_ROUTES.entrySet()) {
        transactionTemplate.executeWithoutResult(
            status -> {
              bus.publish(DurableWorkStore.CHANNEL, route.getKey());
              bus.publish(CONTROL_PROBE, "barrier");
            });
        assertEquals(route.getValue(), take(events), route.getKey());
        assertEquals("barrier", take(events), "no other dispatcher may wake for " + route.getKey());
      }

      // Both the rollback and the ignored type precede a committed control-channel barrier.
      assertThrows(
          IllegalStateException.class,
          () ->
              transactionTemplate.executeWithoutResult(
                  status -> {
                    bus.publish(DurableWorkStore.CHANNEL, "TOOL");
                    throw new IllegalStateException("rollback");
                  }));
      bus.publish(DurableWorkStore.CHANNEL, "UNKNOWN");
      bus.publish(CONTROL_PROBE, "barrier");
      assertEquals(
          "barrier", take(events), "rollback and unknown types must not wake a dispatcher");
    } finally {
      allowCommit.countDown();
      transactionThread.shutdownNow();
      transactionThread.awaitTermination(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  @Test
  void controlBackendTerminationResyncsAllControlSubscribersOnceAndLeavesRealtimeIndependent()
      throws Exception {
    BlockingQueue<String> events = new LinkedBlockingQueue<>();
    AtomicInteger realtimeResyncs = new AtomicInteger();
    BlockingQueue<String> realtimeMessages = new LinkedBlockingQueue<>();
    registerDispatchers(events);
    bus.subscribe(CONTROL_PROBE, events::add, () -> events.add("control"));
    bus.subscribe(REALTIME_PROBE, realtimeMessages::add, realtimeResyncs::incrementAndGet);
    bus.start();

    assertControlResyncs(events);
    awaitCount(realtimeResyncs, 1);
    int firstControlPid = take(dataSource.controlPids);
    assertTrue(firstControlPid > 0, "the control listener must use a real PostgreSQL backend");

    Boolean terminated =
        jdbc.queryForObject("select pg_terminate_backend(?)", Boolean.class, firstControlPid);
    assertEquals(
        Boolean.TRUE, terminated, "PostgreSQL must terminate the control listener backend");

    int secondControlPid = take(dataSource.controlPids);
    assertTrue(secondControlPid > 0, "the control listener must reconnect");
    assertNotEquals(firstControlPid, secondControlPid);
    assertControlResyncs(events);
    bus.publish(CONTROL_PROBE, "after-reconnect");
    assertEquals("after-reconnect", take(events), "no duplicate resyncs before the barrier");
    assertEquals(
        1, realtimeResyncs.get(), "control reconnect must not resync the realtime listener");

    // Successful delivery proves the independently-owned realtime connection remained active.
    bus.publish(REALTIME_PROBE, "realtime-still-live");
    assertEquals(
        "realtime-still-live", realtimeMessages.poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
    assertEquals(1, realtimeResyncs.get());
  }

  private void registerDispatchers(BlockingQueue<String> events) {
    WorkNotifications.subscribe(
        bus, List.of("THREAD", "TOOL", "MODEL"), () -> events.add("harness"));
    WorkNotifications.subscribe(bus, List.of("SCHEDULE"), () -> events.add("workspace"));
  }

  private static void assertAllDispatchersWoke(BlockingQueue<String> events)
      throws InterruptedException {
    assertEvents(Set.of("harness", "workspace"), events);
  }

  private static void assertControlResyncs(BlockingQueue<String> events)
      throws InterruptedException {
    assertEvents(Set.of("harness", "workspace", "control"), events);
  }

  private static void assertEvents(Set<String> expected, BlockingQueue<String> events)
      throws InterruptedException {
    List<String> received = new ArrayList<>();
    for (int i = 0; i < expected.size(); i++) {
      received.add(take(events));
    }
    assertEquals(expected, Set.copyOf(received));
  }

  private static <T> T take(BlockingQueue<T> events) throws InterruptedException {
    T event = events.poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    assertNotNull(event, "timed out waiting for a listener callback");
    return event;
  }

  private static void awaitCount(AtomicInteger value, int expected) throws InterruptedException {
    long deadline = System.nanoTime() + TIMEOUT.toNanos();
    while (value.get() < expected && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertEquals(expected, value.get(), "callback count did not reach the expected barrier");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IllegalStateException("timed out waiting for test to release transaction");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("transaction interrupted", error);
    }
  }

  /** Records the PID of the real backend acquired by the production control-listener thread. */
  private static final class RecordingDataSource extends DelegatingDataSource {

    private final BlockingQueue<Integer> controlPids = new LinkedBlockingQueue<>();

    private RecordingDataSource(DriverManagerDataSource delegate) {
      super(delegate);
    }

    @Override
    public Connection getConnection() throws SQLException {
      Connection connection = super.getConnection();
      if (Thread.currentThread().getName().equals("postgresql-notification-control")) {
        try (Statement statement = connection.createStatement();
            ResultSet result = statement.executeQuery("select pg_backend_pid()")) {
          result.next();
          controlPids.add(result.getInt(1));
        } catch (SQLException error) {
          connection.close();
          throw error;
        }
      }
      return connection;
    }
  }
}
