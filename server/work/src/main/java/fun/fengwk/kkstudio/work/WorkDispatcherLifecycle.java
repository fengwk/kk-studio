package fun.fengwk.kkstudio.work;

import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@link BoundedWorkDispatcher} 的 Spring 生命周期。
 *
 * <p>重复 start / stop 幂等。start 失败会关闭 dispatcher 并复位 running。start 与 stop 串行，避免并发交错。调度器本身不实现 Spring
 * 生命周期，避免被容器自动启动。
 *
 * <p>停止时先停止领取，再在时限内等待已领取的任务结束。等待期间反复调用 {@code handover}，让长时间运行的任务移交给其他节点；到期仍未结束的任务被中断。
 */
public final class WorkDispatcherLifecycle implements SmartLifecycle {

  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);
  private static final long HANDOVER_INTERVAL_MILLIS = 100;

  private final BoundedWorkDispatcher<?> dispatcher;
  private final ExecutorService workerExecutor;
  private final Runnable handover;
  private final Duration stopTimeout;
  private final ReentrantLock lifecycleLock = new ReentrantLock();
  private boolean running;

  /** 任务都能在停止时限内自行结束，不需要移交。 */
  public WorkDispatcherLifecycle(
      BoundedWorkDispatcher<?> dispatcher, ExecutorService workerExecutor) {
    this(dispatcher, workerExecutor, () -> {});
  }

  /**
   * @param handover 移交当前可以移交的任务；停止期间会被重复调用，暂时不能移交的任务由后续调用处理
   */
  public WorkDispatcherLifecycle(
      BoundedWorkDispatcher<?> dispatcher, ExecutorService workerExecutor, Runnable handover) {
    this(dispatcher, workerExecutor, handover, STOP_TIMEOUT);
  }

  WorkDispatcherLifecycle(
      BoundedWorkDispatcher<?> dispatcher,
      ExecutorService workerExecutor,
      Runnable handover,
      Duration stopTimeout) {
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.workerExecutor = Objects.requireNonNull(workerExecutor, "workerExecutor");
    this.handover = Objects.requireNonNull(handover, "handover");
    this.stopTimeout = Objects.requireNonNull(stopTimeout, "stopTimeout");
  }

  @Override
  public void start() {
    lifecycleLock.lock();
    try {
      if (running) {
        return;
      }
      running = true;
      try {
        dispatcher.start();
      } catch (RuntimeException failure) {
        dispatcher.stop();
        running = false;
        throw failure;
      }
    } finally {
      lifecycleLock.unlock();
    }
  }

  @Override
  public void stop() {
    lifecycleLock.lock();
    try {
      if (!running) {
        return;
      }
      dispatcher.stop();
      stopWorkers();
      running = false;
    } finally {
      lifecycleLock.unlock();
    }
  }

  private void stopWorkers() {
    workerExecutor.shutdown();
    long startedAt = System.nanoTime();
    try {
      do {
        handover.run();
        if (workerExecutor.awaitTermination(HANDOVER_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)) {
          return;
        }
      } while (System.nanoTime() - startedAt < stopTimeout.toNanos());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    workerExecutor.shutdownNow();
  }

  @Override
  public boolean isRunning() {
    lifecycleLock.lock();
    try {
      return running;
    } finally {
      lifecycleLock.unlock();
    }
  }

  @Override
  public boolean isAutoStartup() {
    return true;
  }

  /** 相位高于执行内核：应用任务会向内核提交回合并等待其结果，因此最后启动、最先停止。 */
  @Override
  public int getPhase() {
    return Integer.MAX_VALUE;
  }
}
