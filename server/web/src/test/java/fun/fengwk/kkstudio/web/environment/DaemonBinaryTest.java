package fun.fengwk.kkstudio.web.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class DaemonBinaryTest {
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void stopsBlockedBuildBeforeReturning(boolean interrupt, @TempDir Path dir) throws Exception {
    var started = new CountDownLatch(1);
    var builder =
        spy(
            new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Blocked.class.getName()));
    var process = new AtomicReference<Process>();
    doAnswer(
            call -> {
              Process child = (Process) call.callRealMethod();
              process.set(child);
              started.countDown();
              return child;
            })
        .when(builder)
        .start();
    var task =
        new FutureTask<Void>(
            () -> {
              var failure =
                  assertThrows(
                      IllegalStateException.class,
                      () ->
                          DaemonBinary.runBuild(
                              builder,
                              dir.resolve("cli"),
                              interrupt ? Duration.ofSeconds(10) : Duration.ZERO));
              assertEquals(interrupt, Thread.currentThread().isInterrupted());
              if (interrupt) {
                assertInstanceOf(InterruptedException.class, failure.getCause());
              } else {
                assertTrue(failure.getMessage().contains("timed out"));
              }
              assertFalse(process.get().isAlive());
              assertFalse(Files.exists(builder.redirectOutput().file().toPath()));
              return null;
            });
    Thread thread = Thread.startVirtualThread(task);
    try {
      assertTrue(started.await(5, TimeUnit.SECONDS));
      if (interrupt) {
        thread.interrupt();
      }
      task.get(5, TimeUnit.SECONDS);
    } finally {
      thread.interrupt();
      thread.join(Duration.ofSeconds(5));
      if (process.get() != null) {
        assertTrue(process.get().destroyForcibly().waitFor(5, TimeUnit.SECONDS));
      }
    }
  }

  public static class Blocked {
    public static void main(String[] args) throws Exception {
      System.in.read();
    }
  }
}
