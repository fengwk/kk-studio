package fun.fengwk.kkstudio.web.events.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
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
                () ->
                    controlListener.get() && failControlPoll.get()
                        ? Duration.ZERO
                        : Duration.ofMillis(20),
                () -> {
                  reconnecting.countDown();
                  return Duration.ofMinutes(1);
                })) {
      bus.subscribe(CHANNEL, ignored -> {}, () -> controlListener.set(true));
      bus.subscribe("harness_realtime", ignored -> {}, realtimeReady::countDown);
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

  private static PostgresNotificationBus newBus(HikariDataSource dataSource) {
    return new PostgresNotificationBus(
        new JdbcTemplate(dataSource), () -> Duration.ofSeconds(5), () -> Duration.ofMillis(10));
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
