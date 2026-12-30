package fun.fengwk.kkstudio.work;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link WorkDispatcherLifecycle} 的启停契约。
 *
 * <p>验证启停幂等、启停失败语义、等待与中断 worker，以及 phase 与自动启动契约。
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

  /** 停止领取后等待已领取的任务自然结束。 */
  @Test
  void stopsClaimingAndWaitsForRunningTasks() throws Exception {
    ExecutorService executor = mock(ExecutorService.class, delegatesTo(workers));
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    AtomicBoolean finished = new AtomicBoolean();
    doAnswer(
            call -> {
              finish.countDown();
              return workers.awaitTermination(10, TimeUnit.SECONDS);
            })
        .when(executor)
        .awaitTermination(10, TimeUnit.SECONDS);
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, executor);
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
    var order = inOrder(dispatcher, executor);
    order.verify(dispatcher).stop();
    order.verify(executor).shutdown();
    order.verify(executor).awaitTermination(10, TimeUnit.SECONDS);
    order.verify(executor).shutdownNow();
  }

  /** 到期仍未结束的任务被中断，停机不会无限等待。 */
  @Test
  void stopInterruptsTasksThatOutliveTheTimeout() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    ExecutorService executor = mock(ExecutorService.class, delegatesTo(workers));
    doReturn(false).when(executor).awaitTermination(10, TimeUnit.SECONDS);
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, executor);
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
    verify(executor).awaitTermination(10, TimeUnit.SECONDS);
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void interruptedWaitPreservesInterruptAndForcesWorkerShutdown() throws Exception {
    ExecutorService executor = mock(ExecutorService.class, delegatesTo(workers));
    doThrow(new InterruptedException()).when(executor).awaitTermination(10, TimeUnit.SECONDS);
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, executor);
    lifecycle.start();

    try {
      lifecycle.stop();
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }

    verify(executor).shutdownNow();
    assertFalse(lifecycle.isRunning());
  }

  @Test
  void dispatcherStopFailurePropagatesAndLeavesWorkersForRetry() {
    IllegalStateException failure = new IllegalStateException("dispatcher stop failed");
    doThrow(failure).doNothing().when(dispatcher).stop();
    WorkDispatcherLifecycle lifecycle = new WorkDispatcherLifecycle(dispatcher, workers);
    lifecycle.start();

    assertSame(failure, assertThrows(IllegalStateException.class, lifecycle::stop));
    assertTrue(lifecycle.isRunning());
    assertFalse(workers.isShutdown());

    lifecycle.stop();
    assertFalse(lifecycle.isRunning());
    assertTrue(workers.isShutdown());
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
