package fun.fengwk.kkstudio.platform.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@ExtendWith(OutputCaptureExtension.class)
class PostCommitDispatcherTest {
  private final ThreadPoolExecutor executor = new PostCommitConfiguration().postCommitExecutor();
  private final PostCommitDispatcher dispatcher = new PostCommitDispatcher(executor);

  @AfterEach
  void terminate() throws InterruptedException {
    dispatcher.shutdown();
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
  }

  @Test
  void runsInSubmissionOrderOnOneDedicatedThread() throws Exception {
    // The same worker runs accepted callbacks in FIFO order, not on the publisher thread.
    List<Integer> seen = new ArrayList<>();
    List<Thread> workers = new ArrayList<>();
    for (int order : List.of(20, 30, 40, 20, 30, 40)) {
      dispatcher.submit(
          "listener",
          () -> {
            seen.add(order);
            workers.add(Thread.currentThread());
          });
    }
    executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
    assertEquals(List.of(20, 30, 40, 20, 30, 40), seen);
    assertEquals(1, workers.stream().distinct().count());
    assertNotSame(Thread.currentThread(), workers.getFirst());
  }

  @Test
  void logsFailureAndContinuesWithoutRetry(CapturedOutput output) throws Exception {
    // A failed invocation is reported once and does not prevent the next invocation.
    AtomicInteger attempts = new AtomicInteger();
    CountDownLatch next = new CountDownLatch(1);
    dispatcher.submit(
        "broken",
        () -> {
          attempts.incrementAndGet();
          throw new IllegalStateException("test failure");
        });
    dispatcher.submit("next", next::countDown);
    assertTrue(next.await(5, TimeUnit.SECONDS));
    assertEquals(1, attempts.get());
    assertTrue(output.getAll().contains("listener broken failed; not replayed"));
  }

  @Test
  void rejectsOverflowAndDropsQueuedInvocationsOnShutdown(CapturedOutput output) throws Exception {
    // A blocked worker makes queue saturation, shutdown discards, and later rejections observable.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger unexpected = new AtomicInteger();
    dispatcher.submit(
        "running",
        () -> {
          started.countDown();
          try {
            release.await();
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          }
        });
    assertTrue(started.await(5, TimeUnit.SECONDS));
    int capacity = executor.getQueue().remainingCapacity();
    for (int i = 0; i < capacity; i++) {
      dispatcher.submit("queued", unexpected::incrementAndGet);
    }
    dispatcher.submit("overflow", unexpected::incrementAndGet);
    dispatcher.shutdown();
    dispatcher.submit("after shutdown", unexpected::incrementAndGet);
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    assertEquals(0, unexpected.get());
    assertTrue(output.getAll().contains("listener overflow rejected; not replayed"));
    assertTrue(
        output
            .getAll()
            .contains("Dropped " + capacity + " queued post-commit listener invocations"));
    assertTrue(output.getAll().contains("listener after shutdown rejected; not replayed"));
  }
}
