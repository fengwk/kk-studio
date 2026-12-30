package fun.fengwk.kkstudio.web.events.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeHandler;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.web.events.ApplicationEventConfiguration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Real PostgreSQL and Hikari connection behavior for the notification bus. */
class PostgresqlNotificationLoopPostgresqlIntegrationTest {

  private static final String CHANNEL = "notification_bus_integration";
  private static final String APPLICATION_NAME = "notification-bus-integration";

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("kk_studio_notification_bus_test");

  static {
    POSTGRES.start();
  }

  @Test
  void closeAbortsRealHikariPollWithinOneSecondAfterNotification() throws Exception {
    CountDownLatch resynced = new CountDownLatch(1);
    CountDownLatch notificationReceived = new CountDownLatch(1);
    AtomicReference<String> payload = new AtomicReference<>();

    try (HikariDataSource dataSource = newDataSource()) {
      PostgresNotificationBus bus = newBus(dataSource);
      bus.subscribe(
          CHANNEL,
          value -> {
            payload.set(value);
            notificationReceived.countDown();
          },
          resynced::countDown);
      try {
        bus.start();
        assertTrue(resynced.await(5, TimeUnit.SECONDS), "listener must resync before polling");
        notify("before-close");
        assertTrue(notificationReceived.await(5, TimeUnit.SECONDS));
        assertEquals("before-close", payload.get());

        long closeStarted = System.nanoTime();
        bus.close();
        long closeElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStarted);
        assertTrue(
            closeElapsedMillis < 1_000,
            "abort must release the five-second PostgreSQL poll without waiting for timeout");
        assertFalse(bus.isRunning());
        try (Connection first = dataSource.getConnection();
            Connection second = dataSource.getConnection()) {
          assertNoSubscriptions(first);
          assertNoSubscriptions(second);
        }
      } finally {
        bus.close();
      }
    }
  }

  @Test
  void pollFailureAfterListenReturnsAnUnsubscribedConnectionToThePool() throws Exception {
    ThreadLocal<Boolean> controlListener = ThreadLocal.withInitial(() -> false);
    AtomicBoolean failControlPoll = new AtomicBoolean();
    CountDownLatch reconnecting = new CountDownLatch(1);
    CountDownLatch realtimeReady = new CountDownLatch(1);

    try (HikariDataSource dataSource = newDataSource();
        PostgresNotificationBus bus =
            new PostgresNotificationBus(
                new JdbcTemplate(dataSource),
                Set.of(PostgresqlRealtimeEventSource.CHANNEL),
                () ->
                    controlListener.get() && failControlPoll.get()
                        ? Duration.ZERO
                        : Duration.ofMillis(20),
                () -> {
                  reconnecting.countDown();
                  return Duration.ofMinutes(1);
                })) {
      bus.subscribe(CHANNEL, ignored -> {}, () -> controlListener.set(true));
      bus.subscribe(PostgresqlRealtimeEventSource.CHANNEL, ignored -> {}, realtimeReady::countDown);
      bus.start();

      // Hold the realtime checkout before releasing control, so the next borrower gets control.
      assertTrue(realtimeReady.await(5, TimeUnit.SECONDS));
      failControlPoll.set(true);
      assertTrue(reconnecting.await(5, TimeUnit.SECONDS));
      try (Connection connection = dataSource.getConnection()) {
        assertNoSubscriptions(connection);
      }
    }
  }

  @Test
  void idlePollExceedingDriverSocketTimeoutDoesNotReconnectAndReceivesNotification()
      throws Exception {
    AtomicInteger resyncs = new AtomicInteger();
    CountDownLatch firstResync = new CountDownLatch(1);
    CountDownLatch unexpectedResync = new CountDownLatch(1);
    CountDownLatch notificationReceived = new CountDownLatch(1);
    AtomicReference<String> payload = new AtomicReference<>();

    try (HikariDataSource dataSource = newDataSource()) {
      PostgresNotificationBus bus = newBus(dataSource);
      bus.subscribe(
          CHANNEL,
          value -> {
            payload.set(value);
            notificationReceived.countDown();
          },
          () -> {
            if (resyncs.incrementAndGet() == 1) {
              firstResync.countDown();
            } else {
              unexpectedResync.countDown();
            }
          });
      try {
        bus.start();
        assertTrue(firstResync.await(5, TimeUnit.SECONDS));
        assertEquals(1, resyncs.get());

        // The driver socket timeout is one second; the bus poll is five seconds.
        assertFalse(unexpectedResync.await(1500, TimeUnit.MILLISECONDS));
        assertTrue(bus.isRunning());

        notify("after-idle");
        assertTrue(notificationReceived.await(5, TimeUnit.SECONDS));
        assertEquals("after-idle", payload.get());
        assertEquals(1, resyncs.get());
      } finally {
        bus.close();
      }
    }
  }

  @Test
  void webRealtimeTopicsRecoverWhileControlDeliveryIsBlocked() throws Exception {
    var realtimePids = new LinkedBlockingQueue<Integer>();
    var resyncs = new LinkedBlockingQueue<String>();
    var realtimeEvents = new LinkedBlockingQueue<String>();
    var controlReady = new CountDownLatch(1);
    var controlBlocked = new CountDownLatch(1);
    var releaseControl = new CountDownLatch(1);
    var controlDelivered = new CountDownLatch(1);
    var settings =
        new StaticListableBeanFactory(
            Map.of(
                "snapshot", SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
                "handler", mock(SystemSettingsChangeHandler.class)));
    // Publishing and backend termination use a separate connection, not either LISTEN checkout.
    var jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    try (var pool = newDataSource();
        var bus =
            new ApplicationEventConfiguration()
                .notificationBus(
                    recordRealtimeBackends(pool, realtimePids),
                    settings.getBeanProvider(SystemSettingsSnapshot.class),
                    settings.getBeanProvider(SystemSettingsChangeHandler.class))) {
      bus.subscribe(
          CHANNEL,
          payload -> {
            if (payload.equals("hold")) {
              controlBlocked.countDown();
              awaitControlRelease(releaseControl);
            } else {
              controlDelivered.countDown();
            }
          },
          controlReady::countDown);
      String events = PostgresqlRealtimeEventSource.CHANNEL;
      String catchup = HarnessStreamCatchupService.CHANNEL;
      bus.subscribe(events, realtimeEvents::add, () -> resyncs.add(events));
      bus.subscribe(catchup, realtimeEvents::add, () -> resyncs.add(catchup));
      bus.start();
      try {
        assertTrue(controlReady.await(5, TimeUnit.SECONDS));
        int initialPid = take(realtimePids);
        assertEquals(Set.of(events, catchup), Set.of(take(resyncs), take(resyncs)));
        notify("hold");
        assertTrue(controlBlocked.await(5, TimeUnit.SECONDS));
        notify("queued");

        assertEquals(
            Boolean.TRUE,
            jdbc.queryForObject("select pg_terminate_backend(?)", Boolean.class, initialPid));
        assertNotEquals(initialPid, take(realtimePids));
        assertEquals(Set.of(events, catchup), Set.of(take(resyncs), take(resyncs)));
        jdbc.queryForList("select pg_notify(?, ?)", events, "event-after-reconnect");
        jdbc.queryForList("select pg_notify(?, ?)", catchup, "catchup-after-reconnect");
        assertEquals("event-after-reconnect", take(realtimeEvents));
        assertEquals("catchup-after-reconnect", take(realtimeEvents));
        assertEquals(1, controlDelivered.getCount());
      } finally {
        releaseControl.countDown();
      }
      assertTrue(controlDelivered.await(5, TimeUnit.SECONDS));
    }
  }

  private static DelegatingDataSource recordRealtimeBackends(
      HikariDataSource pool, BlockingQueue<Integer> pids) {
    return new DelegatingDataSource(pool) {
      @Override
      public Connection getConnection() throws SQLException {
        Connection connection = super.getConnection();
        if (Thread.currentThread().getName().equals("postgresql-notification-realtime")) {
          pids.add(connection.unwrap(PGConnection.class).getBackendPID());
        }
        return connection;
      }
    };
  }

  private static void awaitControlRelease(CountDownLatch release) {
    try {
      assertTrue(release.await(30, TimeUnit.SECONDS));
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("control callback interrupted", error);
    }
  }

  private static <T> T take(BlockingQueue<T> queue) throws InterruptedException {
    T value = queue.poll(5, TimeUnit.SECONDS);
    assertNotNull(value, "expected notification, resync or listener checkout");
    return value;
  }

  private static PostgresNotificationBus newBus(HikariDataSource dataSource) {
    return new PostgresNotificationBus(
        new JdbcTemplate(dataSource),
        Set.of(),
        () -> Duration.ofSeconds(5),
        () -> Duration.ofMillis(10));
  }

  private static HikariDataSource newDataSource() {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername(POSTGRES.getUsername());
    config.setPassword(POSTGRES.getPassword());
    // The bus runs independent control and realtime LISTEN connections concurrently.
    config.setMaximumPoolSize(2);
    config.setMinimumIdle(0);
    config.setConnectionTimeout(5_000);
    config.setPoolName("notification-bus-integration");
    config.addDataSourceProperty("ApplicationName", APPLICATION_NAME);
    config.addDataSourceProperty("connectTimeout", "1");
    config.addDataSourceProperty("socketTimeout", "1");
    return new HikariDataSource(config);
  }

  private static void assertNoSubscriptions(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet channels = statement.executeQuery("select pg_listening_channels()")) {
      assertFalse(channels.next(), "a business borrower must not inherit a listener subscription");
    }
  }

  private static void notify(String payload) throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement()) {
      statement.execute("select pg_notify('" + CHANNEL + "', '" + payload + "')");
    }
  }
}
