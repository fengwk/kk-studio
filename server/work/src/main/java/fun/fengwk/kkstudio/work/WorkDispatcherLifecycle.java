package fun.fengwk.kkstudio.work;

import org.springframework.context.SmartLifecycle;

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
 * <p>停止时先停止领取，再在时限内等待已领取的任务结束；到期仍未结束的任务被中断。
 */
public final class WorkDispatcherLifecycle implements SmartLifecycle {

  private static final long STOP_TIMEOUT_SECONDS = 10;

  private final BoundedWorkDispatcher<?> dispatcher;
  private final ExecutorService workerExecutor;
  private final ReentrantLock lifecycleLock = new ReentrantLock();
  private boolean running;

  public WorkDispatcherLifecycle(
      BoundedWorkDispatcher<?> dispatcher, ExecutorService workerExecutor) {
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.workerExecutor = Objects.requireNonNull(workerExecutor, "workerExecutor");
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
    try {
      workerExecutor.awaitTermination(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      workerExecutor.shutdownNow();
    }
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
