package fun.fengwk.kkstudio.web.runtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.web.MillisecondDurations;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Periodically retires idle in-memory plugin instances without accessing the database. */
@Slf4j
public final class PluginCatalogIdleReaper implements SmartLifecycle, AutoCloseable {

  private static final long SHUTDOWN_JOIN_MILLIS = 5_000;

  private final PluginCatalogRuntime runtime;
  private final long intervalMillis;
  private final Object lifecycleLock = new Object();

  private volatile boolean running;
  private volatile boolean closed;

  /** Current executor; accessed only under lifecycleLock. */
  private ScheduledExecutorService executor;

  /** A stopped generation that is still draining; it must exit before another can start. */
  private ScheduledExecutorService retiredExecutor;

  public PluginCatalogIdleReaper(PluginCatalogRuntime runtime, Duration interval) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.intervalMillis = MillisecondDurations.requirePositiveWholeMillis(interval, "interval");
  }

  @Override
  public void start() {
    synchronized (lifecycleLock) {
      if (closed) {
        throw new IllegalStateException("plugin catalog idle reaper is already closed");
      }
      if (running) {
        return;
      }
      if (retiredExecutor != null) {
        if (!retiredExecutor.isTerminated()) {
          throw new IllegalStateException(
              "the previous idle reaper has not exited; restart is refused");
        }
        retiredExecutor = null;
      }
      ScheduledExecutorService created =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("plugin-catalog-idle-reaper").factory());
      executor = created;
      running = true;
      try {
        created.scheduleWithFixedDelay(
            () -> reapIdle(created), intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
      } catch (RuntimeException | Error error) {
        running = false;
        executor = null;
        retiredExecutor = created;
        created.shutdownNow();
        throw error;
      }
    }
  }

  @Override
  public void stop() {
    closeInternal(false);
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public void close() {
    closeInternal(true);
  }

  private void closeInternal(boolean permanentClose) {
    ScheduledExecutorService current;
    synchronized (lifecycleLock) {
      if (closed || (!running && !permanentClose)) {
        return;
      }
      if (permanentClose) {
        closed = true;
      }
      running = false;
      current = executor != null ? executor : retiredExecutor;
      executor = null;
      if (current != null) {
        retiredExecutor = current;
      }
    }
    if (current != null) {
      // Do not interrupt an in-flight reap or clear leased runtime entries during lifecycle stop.
      current.shutdown();
      awaitTermination(current);
    }
  }

  /** Wait without holding the lifecycle lock; a still-draining generation blocks restart. */
  private void awaitTermination(ScheduledExecutorService current) {
    try {
      if (!current.awaitTermination(SHUTDOWN_JOIN_MILLIS, TimeUnit.MILLISECONDS)) {
        log.warn(
            "plugin catalog idle reaper did not exit within {}ms; restart is refused until it does",
            SHUTDOWN_JOIN_MILLIS);
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
    }
  }

  private void reapIdle(ScheduledExecutorService generation) {
    synchronized (lifecycleLock) {
      if (executor != generation || !running) {
        return;
      }
    }
    runtime.reapIdle();
  }
}
