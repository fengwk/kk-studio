package fun.fengwk.kkstudio.platform.events;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Executes node-local post-commit work without inheriting the publisher's transaction. */
@Slf4j
@Component
public final class PostCommitDispatcher implements SmartLifecycle {
  private volatile ThreadPoolExecutor executor;

  @Override
  public synchronized void start() {
    if (executor == null) {
      executor =
          new ThreadPoolExecutor(
              1,
              1,
              0,
              TimeUnit.MILLISECONDS,
              new ArrayBlockingQueue<>(256),
              Thread.ofPlatform().daemon().name("post-commit-revocation").factory());
    }
  }

  @Override
  public boolean isRunning() {
    return executor != null;
  }

  // Start before event publishers and drain after they stop, while the DataSource is still open.
  @Override
  public int getPhase() {
    return Integer.MIN_VALUE;
  }

  public void submit(String listener, Runnable action) {
    ThreadPoolExecutor current = executor;
    if (current == null) {
      log.error("Post-commit listener {} rejected; not replayed (dispatcher stopped)", listener);
      return;
    }
    try {
      current.execute(
          () -> {
            try {
              action.run();
            } catch (RuntimeException error) {
              log.error("Post-commit listener {} failed; not replayed", listener, error);
            }
          });
    } catch (RejectedExecutionException error) {
      log.error("Post-commit listener {} rejected; not replayed", listener, error);
    }
  }

  @Override
  public void stop() {
    ThreadPoolExecutor current;
    synchronized (this) {
      current = executor;
      executor = null;
    }
    if (current == null) {
      return;
    }
    current.shutdown();
    try {
      if (!current.awaitTermination(5, TimeUnit.SECONDS)) {
        dropQueuedWork(current);
      }
    } catch (InterruptedException error) {
      dropQueuedWork(current);
      Thread.currentThread().interrupt();
    }
  }

  private static void dropQueuedWork(ThreadPoolExecutor current) {
    int dropped = current.shutdownNow().size();
    log.warn(
        "Dropped {} queued post-commit listener invocations on shutdown; not replayed", dropped);
  }
}
