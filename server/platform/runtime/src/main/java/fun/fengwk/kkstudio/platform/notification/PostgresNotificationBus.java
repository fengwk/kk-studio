package fun.fengwk.kkstudio.platform.notification;

import lombok.extern.slf4j.Slf4j;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import javax.sql.DataSource;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * PostgreSQL transport. Publishing joins the JDBC transaction; LISTEN uses dedicated connections.
 * Topics not selected for the realtime listener by the caller use the control listener.
 */
@Slf4j
public final class PostgresNotificationBus
    implements NotificationBus, SmartLifecycle, AutoCloseable {

  private static final Pattern TOPIC_PATTERN = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
  private static final int MAX_PAYLOAD_BYTES = 7999;
  private static final long SHUTDOWN_JOIN_MILLIS = 5_000;
  private static final String NOTIFY_SQL = "select pg_notify(?, ?)";
  private static final String NOTIFY_BATCH_SQL =
      "select pg_notify(?, payload) from unnest(?::text[]) with ordinality as t(payload, ord) order by ord";

  private final JdbcTemplate jdbc;
  private final DataSource dataSource;
  private final Set<String> realtimeTopics;
  private final Supplier<Duration> pollInterval;
  private final Supplier<Duration> reconnectBackoff;
  private final ControlCheck controlCheck;
  private final Listener control = new Listener("postgresql-notification-control");
  private final Listener realtime = new Listener("postgresql-notification-realtime");
  private final Object lifecycleLock = new Object();
  private volatile boolean running;
  private boolean closed;

  public PostgresNotificationBus(
      JdbcTemplate jdbc,
      Set<String> realtimeTopics,
      Supplier<Duration> pollInterval,
      Supplier<Duration> reconnectBackoff) {
    this(jdbc, realtimeTopics, pollInterval, reconnectBackoff, null);
  }

  /**
   * Runs a low-frequency check on the existing control listener, never on the realtime listener.
   */
  public PostgresNotificationBus(
      DataSource dataSource,
      Set<String> realtimeTopics,
      Supplier<Duration> pollInterval,
      Supplier<Duration> reconnectBackoff,
      Duration checkInterval,
      Runnable check) {
    this(
        new JdbcTemplate(dataSource),
        realtimeTopics,
        pollInterval,
        reconnectBackoff,
        new ControlCheck(
            TimeUnit.MILLISECONDS.toNanos(positiveMillis(checkInterval, "checkInterval")),
            Objects.requireNonNull(check, "check")));
  }

  private PostgresNotificationBus(
      JdbcTemplate jdbc,
      Set<String> realtimeTopics,
      Supplier<Duration> pollInterval,
      Supplier<Duration> reconnectBackoff,
      ControlCheck controlCheck) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.dataSource = Objects.requireNonNull(jdbc.getDataSource(), "dataSource");
    this.realtimeTopics = Set.copyOf(realtimeTopics);
    this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
    this.reconnectBackoff = Objects.requireNonNull(reconnectBackoff, "reconnectBackoff");
    this.controlCheck = controlCheck;
  }

  @Override
  public void publish(String topic, String payload) {
    requireTopic(topic);
    requirePayload(payload);
    PreparedStatementCallback<Void> notify =
        statement -> {
          statement.setString(1, topic);
          statement.setString(2, payload);
          statement.execute();
          return null;
        };
    jdbc.execute(NOTIFY_SQL, notify);
  }

  @Override
  public void publishAll(String topic, List<String> payloads) {
    requireTopic(topic);
    if (payloads.isEmpty()) {
      return;
    }
    String[] values = payloads.toArray(String[]::new);
    for (String payload : values) {
      requirePayload(payload);
    }
    PreparedStatementCallback<Void> notify =
        statement -> {
          Array array = statement.getConnection().createArrayOf("text", values);
          try {
            statement.setString(1, topic);
            statement.setArray(2, array);
            statement.execute();
          } finally {
            array.free();
          }
          return null;
        };
    jdbc.execute(NOTIFY_BATCH_SQL, notify);
  }

  @Override
  public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
    requireTopic(topic);
    Listener listener = realtimeTopics.contains(topic) ? realtime : control;
    listener.subscribers.add(
        new Subscriber(topic, Objects.requireNonNull(onMessage), Objects.requireNonNull(onResync)));
  }

  @Override
  public void start() {
    synchronized (lifecycleLock) {
      if (closed) {
        throw new IllegalStateException("notification bus is already closed");
      }
      if (running) {
        return;
      }
      if (control.isAlive() || realtime.isAlive()) {
        throw new IllegalStateException("notification bus threads have not exited");
      }
      running = true;
      try {
        control.start();
        realtime.start();
      } catch (RuntimeException | Error error) {
        running = false;
        control.interrupt();
        realtime.interrupt();
        throw error;
      }
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  /** 相位低于 HarnessRuntimeLifecycle：执行内核排空期间仍向在线客户端投递变更。 */
  @Override
  public int getPhase() {
    return Integer.MAX_VALUE - 2;
  }

  @Override
  public void stop() {
    shutdown(false);
  }

  @Override
  public void close() {
    shutdown(true);
  }

  private void shutdown(boolean permanent) {
    Thread controlThread;
    Thread realtimeThread;
    synchronized (lifecycleLock) {
      if (closed || (!running && !permanent)) {
        return;
      }
      closed = permanent;
      running = false;
      controlThread = control.thread;
      realtimeThread = realtime.thread;
      // Abort only while the listener still owns the checkout.
      abort(control.connection);
      abort(realtime.connection);
    }
    join(controlThread);
    join(realtimeThread);
  }

  private final class Listener {
    private final String name;
    private final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    // Written under lifecycleLock. Each generation fully exits before it can be restarted.
    private Thread thread;
    private Connection connection;

    Listener(String name) {
      this.name = name;
    }

    boolean isAlive() {
      return thread != null && thread.isAlive();
    }

    void start() {
      thread = Thread.ofPlatform().name(name).daemon(true).unstarted(this::run);
      thread.start();
    }

    void interrupt() {
      if (thread != null) {
        thread.interrupt();
      }
    }

    void run() {
      while (running && !Thread.currentThread().isInterrupted()) {
        try (Connection acquired = dataSource.getConnection()) {
          synchronized (lifecycleLock) {
            if (!running) {
              return;
            }
            connection = acquired;
          }
          try {
            acquired.setAutoCommit(true);
            PGConnection pg = acquired.unwrap(PGConnection.class);
            try {
              listen(acquired, pg);
            } finally {
              clearSubscriptions(acquired, pg);
            }
          } finally {
            synchronized (lifecycleLock) {
              connection = null;
            }
          }
        } catch (SQLException | RuntimeException error) {
          if (running) {
            log.warn("PostgreSQL notification connection lost ({}); reconnecting", name, error);
          }
        }
        if (running) {
          try {
            Thread.sleep(positiveMillis(reconnectBackoff.get(), "reconnectBackoff"));
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
        }
      }
    }

    void clearSubscriptions(Connection acquired, PGConnection pg) {
      // A pooled close does not reset session LISTEN state or discard queued notifications.
      try (Statement statement = acquired.createStatement()) {
        statement.execute("UNLISTEN *");
        pg.getNotifications();
      } catch (SQLException | RuntimeException error) {
        if (running) {
          log.warn("cannot clear PostgreSQL notification subscriptions ({})", name, error);
        }
        abort(acquired);
      }
    }

    void listen(Connection acquired, PGConnection pg) throws SQLException {
      Map<String, List<Subscriber>> active = new HashMap<>();
      int registered = 0;
      ControlCheck check = this == control ? controlCheck : null;
      long nextCheck = check == null ? 0 : System.nanoTime() + check.intervalNanos();
      while (running) {
        if (registered < subscribers.size()) {
          // Snapshot the append-only registrations. LISTEN must complete before the first resync.
          List<Subscriber> snapshot = List.copyOf(subscribers);
          List<Subscriber> additions = snapshot.subList(registered, snapshot.size());
          for (Subscriber subscriber : additions) {
            List<Subscriber> topic = active.get(subscriber.topic);
            if (topic == null) {
              try (Statement statement = acquired.createStatement()) {
                statement.execute("LISTEN \"" + subscriber.topic + "\"");
              }
              topic = new ArrayList<>();
              active.put(subscriber.topic, topic);
            }
            topic.add(subscriber);
          }
          for (Subscriber subscriber : additions) {
            if (!running) {
              return;
            }
            resync(subscriber);
          }
          registered = snapshot.size();
        }
        int millis = Math.toIntExact(positiveMillis(pollInterval.get(), "pollInterval"));
        if (check != null) {
          long remaining = nextCheck - System.nanoTime();
          if (remaining <= 0 && running) {
            try {
              check.callback().run();
            } catch (RuntimeException error) {
              log.warn("PostgreSQL notification control check failed", error);
            }
            remaining = check.intervalNanos();
            nextCheck = System.nanoTime() + remaining;
          }
          millis = (int) Math.min(millis, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        }
        PGNotification[] notifications = pg.getNotifications(millis);
        if (running && notifications != null) {
          deliver(notifications, active);
        }
      }
    }

    void deliver(PGNotification[] notifications, Map<String, List<Subscriber>> active) {
      Set<Subscriber> gaps = new LinkedHashSet<>();
      for (PGNotification notification : notifications) {
        for (Subscriber subscriber : active.getOrDefault(notification.getName(), List.of())) {
          if (!running) {
            return;
          }
          try {
            subscriber.onMessage.accept(notification.getParameter());
          } catch (RuntimeException error) {
            log.warn("PostgreSQL notification callback failed topic={}", subscriber.topic, error);
            gaps.add(subscriber);
          }
        }
      }
      for (Subscriber subscriber : gaps) {
        if (!running) {
          return;
        }
        resync(subscriber);
      }
    }
  }

  private static void resync(Subscriber subscriber) {
    try {
      subscriber.onResync.run();
    } catch (RuntimeException error) {
      log.warn("PostgreSQL notification resync callback failed topic={}", subscriber.topic, error);
    }
  }

  private static void requireTopic(String topic) {
    if (!TOPIC_PATTERN.matcher(Objects.requireNonNull(topic, "topic")).matches()) {
      throw new IllegalArgumentException("invalid PostgreSQL notification topic: " + topic);
    }
  }

  private static void requirePayload(String payload) {
    Objects.requireNonNull(payload, "payload");
    if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
      throw new IllegalArgumentException(
          "PostgreSQL notification payload exceeds 7999 UTF-8 bytes");
    }
  }

  private static long positiveMillis(Duration duration, String name) {
    Objects.requireNonNull(duration, name);
    if (duration.isZero() || duration.isNegative() || duration.getNano() % 1_000_000 != 0) {
      throw new IllegalArgumentException(name + " must be a positive whole number of milliseconds");
    }
    return duration.toMillis();
  }

  private static void abort(Connection connection) {
    if (connection == null) {
      return;
    }
    try {
      connection.abort(Runnable::run);
    } catch (SQLException | RuntimeException error) {
      log.warn("cannot abort PostgreSQL notification connection", error);
    }
  }

  private static void join(Thread thread) {
    if (thread == null || thread == Thread.currentThread()) {
      return;
    }
    thread.interrupt();
    try {
      thread.join(SHUTDOWN_JOIN_MILLIS);
      if (thread.isAlive()) {
        log.warn("PostgreSQL notification thread did not stop within {}ms", SHUTDOWN_JOIN_MILLIS);
      }
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    }
  }

  private record ControlCheck(long intervalNanos, Runnable callback) {}

  // Identity matters: distinct registrations may use the same callback instances.
  private static final class Subscriber {
    private final String topic;
    private final Consumer<String> onMessage;
    private final Runnable onResync;

    Subscriber(String topic, Consumer<String> onMessage, Runnable onResync) {
      this.topic = topic;
      this.onMessage = onMessage;
      this.onResync = onResync;
    }
  }
}
