package fun.fengwk.kkstudio.web.events.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;

import javax.sql.DataSource;

import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

class PostgresqlNotificationLoopTest {

  private static final String TOPIC = "notification_bus_unit";

  @Test
  void coalescesFailedHandlerResyncAndIsolatesOtherSubscribers() throws Exception {
    FakeDataSource dataSource = new FakeDataSource();
    AtomicInteger failingMessages = new AtomicInteger();
    AtomicInteger failingResyncs = new AtomicInteger();
    AtomicInteger healthyResyncs = new AtomicInteger();
    List<String> healthyMessages = new CopyOnWriteArrayList<>();
    CountDownLatch initialResyncs = new CountDownLatch(2);
    CountDownLatch messagesReceived = new CountDownLatch(2);
    CountDownLatch failureResync = new CountDownLatch(1);
    PostgresNotificationBus bus =
        new PostgresNotificationBus(
            new JdbcTemplate(dataSource),
            Set.of(),
            () -> Duration.ofMillis(20),
            () -> Duration.ofMillis(1));
    bus.subscribe(
        TOPIC,
        ignored -> {
          failingMessages.incrementAndGet();
          throw new IllegalStateException("injected subscriber failure");
        },
        () -> {
          initialResyncs.countDown();
          failingResyncs.incrementAndGet();
          if (failingResyncs.get() > 1) {
            failureResync.countDown();
          }
          throw new IllegalStateException("injected resync failure");
        });
    bus.subscribe(
        TOPIC,
        payload -> {
          healthyMessages.add(payload);
          messagesReceived.countDown();
        },
        () -> {
          healthyResyncs.incrementAndGet();
          initialResyncs.countDown();
        });

    try {
      bus.start();
      assertTrue(initialResyncs.await(5, TimeUnit.SECONDS), "both subscribers must resync");
      FakeConnection control = dataSource.controlConnection.get();
      assertTrue(control != null, "control listener connection must be established");
      control.notifications.offer(
          new PGNotification[] {notification("first"), notification("second")});

      assertTrue(
          messagesReceived.await(5, TimeUnit.SECONDS), "healthy subscriber gets both events");
      assertTrue(failureResync.await(5, TimeUnit.SECONDS), "failed subscriber must resync");
      assertEquals(List.of("first", "second"), healthyMessages);
      assertEquals(2, failingMessages.get());
      assertEquals(2, failingResyncs.get(), "two failures in one poll batch trigger one resync");
      assertEquals(1, healthyResyncs.get(), "failure resync must not affect healthy subscriber");
    } finally {
      bus.close();
    }
  }

  private static PGNotification notification(String payload) {
    return new PGNotification() {
      @Override
      public String getName() {
        return TOPIC;
      }

      @Override
      public int getPID() {
        return 1;
      }

      @Override
      public String getParameter() {
        return payload;
      }
    };
  }

  private static Object defaultValue(Class<?> type) {
    if (!type.isPrimitive()) {
      return null;
    }
    if (type == boolean.class) {
      return false;
    }
    if (type == byte.class) {
      return (byte) 0;
    }
    if (type == short.class) {
      return (short) 0;
    }
    if (type == int.class) {
      return 0;
    }
    if (type == long.class) {
      return 0L;
    }
    if (type == float.class) {
      return 0F;
    }
    if (type == double.class) {
      return 0D;
    }
    if (type == char.class) {
      return '\0';
    }
    return null;
  }

  private static final class FakeDataSource implements DataSource {

    private final AtomicReference<FakeConnection> controlConnection = new AtomicReference<>();

    @Override
    public Connection getConnection() {
      FakeConnection connection = new FakeConnection();
      if (Thread.currentThread().getName().equals("postgresql-notification-control")) {
        controlConnection.set(connection);
      }
      return connection.connection;
    }

    @Override
    public Connection getConnection(String username, String password) {
      return getConnection();
    }

    @Override
    public PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {}

    @Override
    public void setLoginTimeout(int seconds) {}

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
      throw new SQLException("not a wrapper");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
      return false;
    }
  }

  private static final class FakeConnection {

    private final ArrayBlockingQueue<PGNotification[]> notifications = new ArrayBlockingQueue<>(8);
    private final PGConnection pgConnection;
    private final Connection connection;

    private FakeConnection() {
      pgConnection =
          (PGConnection)
              Proxy.newProxyInstance(
                  PGConnection.class.getClassLoader(),
                  new Class<?>[] {PGConnection.class},
                  (proxy, method, arguments) -> {
                    if (method.getName().equals("getNotifications")) {
                      try {
                        return notifications.poll((Integer) arguments[0], TimeUnit.MILLISECONDS);
                      } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new SQLException("notification poll interrupted", error);
                      }
                    }
                    return defaultValue(method.getReturnType());
                  });
      Statement statement =
          (Statement)
              Proxy.newProxyInstance(
                  Statement.class.getClassLoader(),
                  new Class<?>[] {Statement.class},
                  (proxy, method, arguments) ->
                      method.getName().equals("execute")
                          ? true
                          : defaultValue(method.getReturnType()));
      connection =
          (Connection)
              Proxy.newProxyInstance(
                  Connection.class.getClassLoader(),
                  new Class<?>[] {Connection.class},
                  (proxy, method, arguments) -> {
                    if (method.getName().equals("isWrapperFor")) {
                      return arguments[0] == PGConnection.class;
                    }
                    if (method.getName().equals("unwrap") && arguments[0] == PGConnection.class) {
                      return pgConnection;
                    }
                    if (method.getName().equals("createStatement")) {
                      return statement;
                    }
                    return defaultValue(method.getReturnType());
                  });
    }
  }
}
