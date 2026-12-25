package fun.fengwk.kkstudio.web.runtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;

import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Harness worker dispatcher 生命周期与节点优雅退出排空编排。
 *
 * <p>{@code workersEnabled=false} 时保持控制/查询平面可用，但仍先完成执行日志恢复；重复 start / stop 幂等。start 失败会尝试回滚
 * dispatcher，且 running 状态在任何失败路径都正确复位。stop 只有在底层 dispatcher 成功关闭后才开始排空；dispatcher.stop 异常时保持
 * running，允许再次停止；排空阶段失败会先关闭物理生命周期并保留锁，再上报首个异常。start 与 stop 串行，避免并发把状态和底层生命周期交错。
 *
 * <p>节点优雅关闭使用一个总 deadline（{@code drainTimeout + leaseDuration}），下层不各自开启新的 lease 窗口：
 *
 * <ol>
 *   <li>停止 claim 派发（{@link HarnessWorkDispatcher#stop()}）；
 *   <li>等待本地物理执行自然完成至 {@code drainTimeout}，期间不取消任何执行；
 *   <li>在隔离虚拟线程中把剩余工作移交给其他节点：各处理器先放弃所有权再中断本地 body，因此中断不会被当作任务结果。协调线程只等待同一个单调
 *       deadline；超时或中断时请求中断后台移交，但不把它当成物理退出或 REMOTE ACK；
 *   <li>以剩余预算等待被中断的本地 body 结束并落盘退出证明，再关闭物理生命周期；仍无法证明时保留 journal 锁到 JVM 退出。
 * </ol>
 */
@Slf4j
final class HarnessRuntimeLifecycle implements SmartLifecycle {

  private final boolean workersEnabled;
  private final HarnessWorkDispatcher dispatcher;
  private final LocalExecutionLifecycle executionLifecycle;
  private final DriverRegistry drivers;
  private final ToolProcessor toolProcessor;
  private final ShellJobProcessor shellJobProcessor;
  private final ObjectProvider<EnvironmentDaemonServer> daemonServerProvider;
  private final Duration drainTimeout;
  private final Supplier<Duration> leaseDurationProvider;

  private final ReentrantLock lifecycleLock = new ReentrantLock();
  private boolean started;
  private boolean running;

  /** {@code drainTimeout} 等待本地执行自然完成；关闭时使用当前租约时长作为剩余预算。 */
  HarnessRuntimeLifecycle(
      boolean workersEnabled,
      HarnessWorkDispatcher dispatcher,
      LocalExecutionLifecycle executionLifecycle,
      DriverRegistry drivers,
      ToolProcessor toolProcessor,
      ShellJobProcessor shellJobProcessor,
      ObjectProvider<EnvironmentDaemonServer> daemonServerProvider,
      Duration drainTimeout,
      Supplier<Duration> leaseDurationProvider) {
    this.workersEnabled = workersEnabled;
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.executionLifecycle = Objects.requireNonNull(executionLifecycle, "executionLifecycle");
    this.drivers = Objects.requireNonNull(drivers, "drivers");
    this.toolProcessor = Objects.requireNonNull(toolProcessor, "toolProcessor");
    this.shellJobProcessor = Objects.requireNonNull(shellJobProcessor);
    this.daemonServerProvider =
        Objects.requireNonNull(daemonServerProvider, "daemonServerProvider");
    Objects.requireNonNull(drainTimeout, "drainTimeout");
    this.leaseDurationProvider =
        Objects.requireNonNull(leaseDurationProvider, "leaseDurationProvider");
    if (drainTimeout.isNegative()) {
      throw new IllegalArgumentException("drainTimeout must not be negative");
    }
    this.drainTimeout = drainTimeout;
  }

  @Override
  public void start() {
    lifecycleLock.lock();
    try {
      if (!started) {
        executionLifecycle.start();
        started = true;
      }
      if (!workersEnabled || running) {
        return;
      }
      running = true;
      try {
        dispatcher.start();
      } catch (RuntimeException failure) {
        RuntimeException rollbackFailure = stopDispatcher();
        running = false;
        if (rollbackFailure != null) {
          failure.addSuppressed(rollbackFailure);
        }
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
      if (!started) {
        return;
      }
      if (running) {
        // 停止失败时保持 running，允许上层重试；此时不开始新的排空窗口。
        dispatcher.stop();
        running = false;
      }
      long stopStartedAt = System.nanoTime();
      Duration leaseDuration = Objects.requireNonNull(leaseDurationProvider.get(), "leaseDuration");
      if (leaseDuration.isNegative()) {
        throw new IllegalArgumentException("leaseDuration must not be negative");
      }
      long deadlineNanos = stopStartedAt + drainTimeout.plus(leaseDuration).toNanos();
      AtomicReference<Throwable> stopFailure = new AtomicReference<>();

      try {
        // 在运输层停止发送 CANCEL、ToolProcessor 标记失权之前，不能打断等待远端结果的 body。
        executionLifecycle.awaitDrain(drainTimeout);
      } catch (Throwable failure) {
        recordFailure(stopFailure, "await local execution drain", failure);
      }

      Thread handoverThread =
          Thread.ofVirtual()
              .name("harness-runtime-handover")
              .start(
                  () -> {
                    try {
                      drivers.handoverWork();
                      daemonServerProvider.ifAvailable(EnvironmentDaemonServer::drain);
                      shellJobProcessor.close();
                      toolProcessor.drain(remainingUntil(deadlineNanos));
                    } catch (Throwable failure) {
                      recordFailure(stopFailure, "handover", failure);
                    }
                  });

      awaitHandover(handoverThread, deadlineNanos);

      try {
        executionLifecycle.awaitDrain(remainingUntil(deadlineNanos));
      } catch (Throwable failure) {
        recordFailure(stopFailure, "await local execution drain after handover", failure);
      }
      try {
        executionLifecycle.close();
      } catch (Throwable failure) {
        recordFailure(stopFailure, "local execution lifecycle close", failure);
      } finally {
        started = false;
      }
      Throwable failure = stopFailure.get();
      if (failure != null) {
        throw propagate(failure);
      }
    } finally {
      lifecycleLock.unlock();
    }
  }

  /** 协调线程只等待后台移交到同一单调 deadline；超时或中断后请求中断，不阻塞。 */
  private void awaitHandover(Thread handoverThread, long deadlineNanos) {
    Duration remaining = remainingUntil(deadlineNanos);
    try {
      handoverThread.join(remaining);
    } catch (InterruptedException interruption) {
      Thread.currentThread().interrupt();
      log.warn(
          "harness runtime handover wait interrupted; phase=RUNTIME_HANDOVER;"
              + " remaining={}; the background handover is being interrupted",
          remaining);
      handoverThread.interrupt();
      return;
    }
    if (handoverThread.isAlive()) {
      log.warn(
          "harness runtime handover exceeded the shutdown deadline;"
              + " phase=RUNTIME_HANDOVER; remaining={}; the background handover is being"
              + " interrupted",
          remaining);
      handoverThread.interrupt();
    }
  }

  private static void recordFailure(
      AtomicReference<Throwable> stopFailure, String phase, Throwable failure) {
    stopFailure.compareAndSet(null, failure);
    log.error(
        "harness runtime stop stage failed; phase={}; exception={}",
        phase,
        failure.getClass().getSimpleName(),
        failure);
  }

  private static RuntimeException propagate(Throwable failure) {
    if (failure instanceof RuntimeException runtimeFailure) {
      return runtimeFailure;
    }
    if (failure instanceof Error error) {
      throw error;
    }
    return new IllegalStateException("harness runtime stop failed", failure);
  }

  private static Duration remainingUntil(long deadlineNanos) {
    long remainingNanos = deadlineNanos - System.nanoTime();
    return remainingNanos <= 0 ? Duration.ZERO : Duration.ofNanos(remainingNanos);
  }

  @Override
  public void stop(Runnable callback) {
    try {
      stop();
    } finally {
      callback.run();
    }
  }

  private RuntimeException stopDispatcher() {
    try {
      dispatcher.stop();
      return null;
    } catch (RuntimeException failure) {
      return failure;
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

  /** 相位低于应用任务调度：应用任务先停止领取并移交，内核再排空它们提交的回合。 */
  @Override
  public int getPhase() {
    return Integer.MAX_VALUE - 1;
  }
}
