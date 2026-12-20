package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class HarnessRealtimeConfigurationTest {

  /** 生产 resolver 运行 32 个虚拟线程任务、再排队 1024 个，之后拒绝提交。 */
  @Test
  void productionReferenceResolverRejectsBeyondCapacity() throws InterruptedException {
    ExecutorService resolver =
        HarnessRealtimeConfiguration.newReferenceResolver(ContextSnapshotFactory.builder().build());
    CountDownLatch started = new CountDownLatch(32);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger virtualWorkers = new AtomicInteger();
    Runnable blocked =
        () -> {
          if (Thread.currentThread().isVirtual()) {
            virtualWorkers.incrementAndGet();
          }
          started.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    try {
      for (int i = 0; i < 32; i++) {
        resolver.execute(blocked);
      }
      assertTrue(started.await(5, TimeUnit.SECONDS));
      assertEquals(32, virtualWorkers.get());
      for (int i = 0; i < 1024; i++) {
        resolver.execute(blocked);
      }
      assertThrows(RejectedExecutionException.class, () -> resolver.execute(blocked));
    } finally {
      resolver.shutdownNow();
      release.countDown();
    }
    assertTrue(resolver.awaitTermination(5, TimeUnit.SECONDS));
  }
}
