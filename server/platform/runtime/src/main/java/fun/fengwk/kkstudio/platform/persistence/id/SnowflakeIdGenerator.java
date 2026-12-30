package fun.fengwk.kkstudio.platform.persistence.id;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.persistence.id.JdbcSnowflakeWorkerClient.Window;

import javax.sql.DataSource;

import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One per server JVM. Issuing an ID never performs database I/O. */
public final class SnowflakeIdGenerator implements IdGenerator, AutoCloseable {
  static final long EPOCH_MS = 1_767_225_600_000L; // 2026-01-01T00:00:00Z
  static final long TIME_LIMIT_MS = EPOCH_MS + (1L << 42);
  private static final int MAX_SEQUENCE = (1 << 9) - 1;
  private static final long WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
  private static final Logger log = LoggerFactory.getLogger(SnowflakeIdGenerator.class);

  private final JdbcSnowflakeWorkerClient worker;
  private final LongSupplier nanoTime;
  private final LongSupplier wallTime;
  private final ScheduledExecutorService maintenance =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("snowflake-worker").factory());

  private Lease lease;
  private long lastMs = -1;
  private int sequence;
  private boolean closed;

  SnowflakeIdGenerator(
      JdbcSnowflakeWorkerClient worker, LongSupplier nanoTime, LongSupplier wallTime) {
    this.worker = worker;
    this.nanoTime = nanoTime;
    this.wallTime = wallTime;
  }

  public static SnowflakeIdGenerator start(DataSource dataSource) throws SQLException {
    var generator =
        new SnowflakeIdGenerator(
            new JdbcSnowflakeWorkerClient(dataSource), System::nanoTime, System::currentTimeMillis);
    try {
      generator.refresh();
      synchronized (generator) {
        if (generator.activeLease(generator.nanoTime.getAsLong(), generator.wallTime.getAsLong())
            == null) {
          throw new IllegalStateException("No usable Snowflake worker window at startup");
        }
      }
      generator.maintenance.scheduleWithFixedDelay(generator::maintain, 15, 15, TimeUnit.SECONDS);
      return generator;
    } catch (SQLException | RuntimeException e) {
      generator.close();
      throw e;
    }
  }

  private void maintain() {
    try {
      refresh();
    } catch (SQLException e) {
      // Commit may be ambiguous. Keep only the old, already confirmed upper bound.
      log.warn("Snowflake worker refresh failed (SQL state {})", e.getSQLState());
    }
  }

  // Called serially by startup and the maintenance executor. JDBC must stay outside the monitor.
  void refresh() throws SQLException {
    long sentWall = wallTime.getAsLong();
    long sentNano = nanoTime.getAsLong();
    Lease previous;
    synchronized (this) {
      if (closed) {
        return;
      }
      previous = activeLease(sentNano, sentWall);
    }
    Window window = previous == null ? worker.claim() : worker.renew(previous.window());
    long receivedNano = nanoTime.getAsLong();
    synchronized (this) {
      long nowNano = nanoTime.getAsLong();
      long nowWall = wallTime.getAsLong();
      if (closed || activeLease(nowNano, nowWall) != previous) {
        return;
      }
      if (window == null
          || window.startMs() < EPOCH_MS
          || window.startMs() >= TIME_LIMIT_MS
          || window.workerId() < 0
          || window.workerId() >= 256) {
        lease = null;
        return;
      }
      Lease candidate = new Lease(window, sentNano, sentWall, receivedNano);
      lease = candidate.usable(nowNano, nowWall) ? candidate : null;
      if (previous == null) {
        lastMs = -1;
        sequence = 0;
      }
    }
  }

  @Override
  public long nextId() {
    long started = nanoTime.getAsLong();
    boolean waiting = false;
    while (true) {
      synchronized (this) {
        long now = nanoTime.getAsLong();
        if (waiting && now - started >= WAIT_NANOS) {
          throw new IllegalStateException("Snowflake sequence exhausted without a new millisecond");
        }
        Lease current = activeLease(now, wallTime.getAsLong());
        if (current == null) {
          throw new IllegalStateException("No usable Snowflake worker window");
        }
        long ms = Math.max(lastMs, current.timestamp(now));
        if (ms >= current.window().untilMs()) {
          throw new IllegalStateException("Snowflake timestamp exceeds the worker window");
        }
        if (ms >= TIME_LIMIT_MS) {
          throw new IllegalStateException("Snowflake timestamp exceeds the 42-bit range");
        }
        int next = ms == lastMs ? sequence + 1 : 0;
        long prefix = ((ms - EPOCH_MS) << 17) | ((long) current.window().workerId() << 9);
        if (prefix == 0 && next == 0) {
          next = 1;
        }
        if (next <= MAX_SEQUENCE) {
          lastMs = ms;
          sequence = next;
          return prefix | next;
        }
      }
      waiting = true;
      try {
        Thread.sleep(1);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted waiting for a Snowflake millisecond", e);
      }
    }
  }

  private Lease activeLease(long nano, long wall) {
    if (lease != null && !lease.usable(nano, wall)) {
      lease = null;
    }
    return lease;
  }

  @Override
  public void close() {
    synchronized (this) {
      closed = true;
      lease = null;
    }
    maintenance.shutdownNow();
    // Leave the committed upper bound intact for any successor.
  }

  private record Lease(Window window, long sentNano, long sentWall, long receivedNano) {
    boolean usable(long nano, long wall) {
      long durationMs = window.untilMs() - window.startMs();
      long elapsed = nano - sentNano;
      // Charge the entire round trip. A forward wall-clock jump (including host sleep on
      // clocks that omit suspend) can only shorten the window, never extend it.
      return elapsed >= 0
          && elapsed < TimeUnit.MILLISECONDS.toNanos(durationMs)
          && wall - sentWall < durationMs
          && timestamp(nano) < window.untilMs();
    }

    long timestamp(long nano) {
      return window.startMs() + TimeUnit.NANOSECONDS.toMillis(nano - receivedNano);
    }
  }
}
