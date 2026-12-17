package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class PluginCatalogIdleReaperTest {

  @Test
  void periodicallyReapsIdleInstancesAndStopsScheduling() throws InterruptedException {
    PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);
    var tick = new AtomicReference<>(new CountDownLatch(1));
    doAnswer(
            invocation -> {
              tick.get().countDown();
              return null;
            })
        .when(runtime)
        .reapIdle();

    try (var reaper = new PluginCatalogIdleReaper(runtime, Duration.ofMillis(10))) {
      reaper.stop();
      reaper.start();
      reaper.start();
      assertTrue(tick.get().await(5, TimeUnit.SECONDS));
      reaper.stop();
      assertFalse(reaper.isRunning());
      tick.set(new CountDownLatch(1));
      reaper.start();
      assertTrue(tick.get().await(5, TimeUnit.SECONDS));
      reaper.close();
      assertFalse(reaper.isRunning());
    }
  }

  /** 调度线程启动失败时清理失败的调度器，不保留虚假的运行状态，且允许重启。 */
  @Test
  void cleansUpAfterFailedSchedulerStartup() {
    var rejected = new RejectedExecutionException("worker creation failed");
    try (var failedExecutor =
            new ScheduledThreadPoolExecutor(
                1,
                task -> {
                  throw rejected;
                });
        var nextExecutor = new ScheduledThreadPoolExecutor(1);
        var executors = mockStatic(Executors.class);
        var reaper =
            new PluginCatalogIdleReaper(mock(PluginCatalogRuntime.class), Duration.ofHours(1))) {
      executors
          .when(() -> Executors.newSingleThreadScheduledExecutor(any(ThreadFactory.class)))
          .thenReturn(failedExecutor, nextExecutor);

      assertSame(rejected, assertThrows(RejectedExecutionException.class, reaper::start));
      assertFalse(reaper.isRunning());
      assertTrue(failedExecutor.isTerminated());

      reaper.start();
      assertTrue(reaper.isRunning());
      assertEquals(1, nextExecutor.getQueue().size());
    }
  }

  /** 停止等待被中断时保留中断标记，且不在上一轮回收完成前启动新的调度。 */
  @Test
  void interruptedStopStillPreventsOverlappingReaps() throws InterruptedException {
    PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);
    var enteredReap = new CountDownLatch(1);
    var releaseReap = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              enteredReap.countDown();
              releaseReap.await();
              return null;
            })
        .when(runtime)
        .reapIdle();

    try (var reaper = new PluginCatalogIdleReaper(runtime, Duration.ofMillis(10))) {
      try {
        reaper.start();
        assertTrue(enteredReap.await(5, TimeUnit.SECONDS));
        Thread.currentThread().interrupt();
        try {
          reaper.stop();
          assertTrue(Thread.currentThread().isInterrupted(), "stop must preserve interruption");
        } finally {
          Thread.interrupted();
        }
        assertFalse(reaper.isRunning());
        var failure = assertThrows(IllegalStateException.class, reaper::start);
        assertEquals(
            "the previous idle reaper has not exited; restart is refused", failure.getMessage());
      } finally {
        releaseReap.countDown();
      }
    }
  }

  @Test
  void requiresAPositiveWholeMillisecondInterval() {
    PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);

    assertThrows(
        IllegalArgumentException.class, () -> new PluginCatalogIdleReaper(runtime, Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginCatalogIdleReaper(runtime, Duration.ofNanos(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginCatalogIdleReaper(runtime, Duration.ofSeconds(Long.MAX_VALUE)));
    assertThrows(NullPointerException.class, () -> new PluginCatalogIdleReaper(runtime, null));
  }

  @Test
  void closePreventsRestart() {
    PluginCatalogIdleReaper reaper =
        new PluginCatalogIdleReaper(mock(PluginCatalogRuntime.class), Duration.ofMillis(100));

    reaper.close();

    assertFalse(reaper.isRunning());
    assertThrows(IllegalStateException.class, reaper::start);
  }
}
