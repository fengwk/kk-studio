package fun.fengwk.kkstudio.work;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link WorkDispatcherLifecycle} 的启停契约。
 *
 * <p>验证 start/stop 幂等、start 失败时关闭 dispatcher 并复位 running、停止时移交并等待已领取的任务，以及 phase 与自动启动契约。
 */
class WorkDispatcherLifecycleTest {

  private final BoundedWorkDispatcher<String> dispatcher = dispatcher();
  private final ExecutorService workers = Executors.newSingleThreadExecutor();

  @AfterEach
  void stopWorkers() {
    workers.shutdownNow();
  }

  /** start/stop 只委托一次，重复调用保持幂等。 */
  @Test
  void startsAndStopsIdempotently() {
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, workers);

    lifecycle.start();
    assertTrue(lifecycle.isRunning());
    lifecycle.start();
    lifecycle.stop();
    lifecycle.stop();

    assertFalse(lifecycle.isRunning());
    verify(dispatcher, times(1)).start();
    verify(dispatcher, times(1)).stop();
  }

  /** start 失败时关闭 dispatcher，并把 running 复位为 false。 */
  @Test
  void startFailureRollsBackAndResetsRunning() {
    doThrow(new RuntimeException("startup error")).when(dispatcher).start();
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, workers);

    RuntimeException error = assertThrows(RuntimeException.class, lifecycle::start);

    assertEquals("startup error", error.getMessage());
    verify(dispatcher).stop();
    assertFalse(lifecycle.isRunning());
  }

  /** 停止时先停止领取，再移交，并等到任务结束才返回；任务不会被中断。 */
  @Test
  void stopHandsOverAndWaitsForRunningTasks() throws Exception {
    Runnable handover = mock(Runnable.class);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    AtomicBoolean finished = new AtomicBoolean();
    WorkDispatcherLifecycle lifecycle =
        new WorkDispatcherLifecycle(
            dispatcher,
            workers,
            () -> {
              handover.run();
              finish.countDown();
            },
            Duration.ofSeconds(10));
    lifecycle.start();
    workers.execute(
        () -> {
          started.countDown();
          try {
            finish.await();
            finished.set(true);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });
    assertTrue(started.await(5, TimeUnit.SECONDS));

    lifecycle.stop();

    assertTrue(finished.get());
    assertTrue(workers.isTerminated());
    var order = inOrder(dispatcher, handover);
    order.verify(dispatcher).stop();
    order.verify(handover).run();
  }

  /** 到期仍未结束的任务被中断，停机不会无限等待。 */
  @Test
  void stopInterruptsTasksThatOutliveTheTimeout() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    WorkDispatcherLifecycle lifecycle =
        new WorkDispatcherLifecycle(dispatcher, workers, () -> {}, Duration.ofMillis(1));
    lifecycle.start();
    workers.execute(
        () -> {
          started.countDown();
          try {
            new CountDownLatch(1).await();
          } catch (InterruptedException expected) {
            interrupted.countDown();
          }
        });
    assertTrue(started.await(5, TimeUnit.SECONDS));

    lifecycle.stop();

    assertTrue(interrupted.await(5, TimeUnit.SECONDS));
  }

  /** 移交抛出异常时，仍在运行的任务照样被中断。 */
  @Test
  void failedHandoverStillInterruptsRunningTasks() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    IllegalStateException failure = new IllegalStateException("handover failed");
    WorkDispatcherLifecycle lifecycle =
        new WorkDispatcherLifecycle(
            dispatcher,
            workers,
            () -> {
              throw failure;
            });
    lifecycle.start();
    workers.execute(
        () -> {
          started.countDown();
          try {
            new CountDownLatch(1).await();
          } catch (InterruptedException expected) {
            interrupted.countDown();
          }
        });
    assertTrue(started.await(5, TimeUnit.SECONDS));

    assertSame(failure, assertThrows(IllegalStateException.class, lifecycle::stop));

    assertTrue(interrupted.await(5, TimeUnit.SECONDS));
  }

  /** 应用任务最后启动、最先停止，并允许容器自动启动。 */
  @Test
  void phaseAndAutoStartupMatchTheDispatcherContract() {
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, workers);

    assertEquals(Integer.MAX_VALUE, lifecycle.getPhase());
    assertTrue(lifecycle.isAutoStartup());
  }

  @SuppressWarnings("unchecked")
  private static BoundedWorkDispatcher<String> dispatcher() {
    return mock(BoundedWorkDispatcher.class);
  }
}
