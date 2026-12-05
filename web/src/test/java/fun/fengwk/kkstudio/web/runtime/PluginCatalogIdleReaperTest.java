package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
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
