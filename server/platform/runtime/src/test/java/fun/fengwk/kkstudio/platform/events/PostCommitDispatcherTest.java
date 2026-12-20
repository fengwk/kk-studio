package fun.fengwk.kkstudio.platform.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@ExtendWith(OutputCaptureExtension.class)
class PostCommitDispatcherTest {
  private final PostCommitDispatcher dispatcher = new PostCommitDispatcher();

  @AfterEach
  void terminate() {
    dispatcher.stop();
  }

  @Test
  void runsInSubmissionOrderOnOneDedicatedThread() {
    // The same worker runs accepted callbacks in FIFO order, not on the publisher thread.
    dispatcher.start();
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
    dispatcher.stop();
    assertEquals(List.of(20, 30, 40, 20, 30, 40), seen);
    assertEquals(1, workers.stream().distinct().count());
    assertNotSame(Thread.currentThread(), workers.getFirst());
  }

  @Test
  void logsFailureAndContinuesWithoutRetry(CapturedOutput output) throws Exception {
    // A failed invocation is reported once and does not prevent the next invocation.
    dispatcher.start();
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
  void logsRejectionBeforeStart(CapturedOutput output) {
    // A stopped dispatcher rejects without executing work or throwing to the caller.
    AtomicInteger attempts = new AtomicInteger();
    dispatcher.submit("before start", attempts::incrementAndGet);
    assertEquals(0, attempts.get());
    assertTrue(output.getAll().contains("listener before start rejected; not replayed"));
  }

  @Test
  void rejectsOverflowAndDropsQueuedInvocationsAfterTheShutdownBudget(CapturedOutput output)
      throws Exception {
    // A blocked worker forces queue saturation and timeout-driven discard on stop.
    dispatcher.start();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger unexpected = new AtomicInteger();
    dispatcher.submit(
        "running",
        () -> {
          started.countDown();
          try {
            release.await(15, TimeUnit.SECONDS);
          } catch (InterruptedException error) {
            interrupted.countDown();
            Thread.currentThread().interrupt();
          }
        });
    try {
      assertTrue(started.await(5, TimeUnit.SECONDS));
      for (int i = 0; i < 256; i++) {
        dispatcher.submit("queued", unexpected::incrementAndGet);
      }
      dispatcher.submit("overflow", unexpected::incrementAndGet);
      assertTrue(output.getAll().contains("listener overflow rejected; not replayed"));
      dispatcher.stop();
      assertTrue(interrupted.await(5, TimeUnit.SECONDS));
      assertEquals(0, unexpected.get());
      assertTrue(output.getAll().contains("Dropped 256 queued post-commit listener invocations"));
    } finally {
      release.countDown();
    }
  }

  @Test
  void restartsAfterDrainingQueuedWork() {
    // A normal stop completes accepted work, and the next start runs work on a new worker.
    List<Thread> workers = new ArrayList<>();
    dispatcher.start();
    dispatcher.submit("first", () -> workers.add(Thread.currentThread()));
    dispatcher.submit("second", () -> workers.add(Thread.currentThread()));
    dispatcher.stop();
    assertFalse(dispatcher.isRunning());
    assertEquals(2, workers.size());
    dispatcher.start();
    assertTrue(dispatcher.isRunning());
    dispatcher.submit("after restart", () -> workers.add(Thread.currentThread()));
    dispatcher.stop();
    assertEquals(3, workers.size());
    assertNotSame(workers.getFirst(), workers.getLast());
  }
}
