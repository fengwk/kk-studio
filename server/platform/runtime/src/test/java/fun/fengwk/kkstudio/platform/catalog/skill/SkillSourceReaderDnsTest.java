package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationResolver;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

class SkillSourceReaderDnsTest {
  private static final String URL = "https://skills.example.invalid/team/test.git";

  @Test
  void preservesUnexpectedResolverFailure(@TempDir Path root) {
    var failure = new CompletionException(new UnknownHostException());
    var resolver =
        new OutboundDestinationResolver(
            () -> new OutboundDestinationPolicy(""),
            host -> {
              throw failure;
            });
    var reader = new SkillSourceReader(resolver, root, 1024, Duration.ofSeconds(5), null);
    var error = assertThrows(IllegalStateException.class, () -> reader.read(URL, null, null));
    assertSame(failure, error.getCause());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retainsSlotsUntilBlockedLookupsFinish(boolean interrupt, @TempDir Path root)
      throws Exception {
    var started = new LinkedBlockingQueue<Thread>();
    var release = new Semaphore(0);
    var resolver =
        new OutboundDestinationResolver(
            () -> new OutboundDestinationPolicy(""),
            host -> {
              started.add(Thread.currentThread());
              release.acquireUninterruptibly();
              if (interrupt) {
                throw new UnknownHostException();
              }
              return new InetAddress[] {InetAddress.getByAddress(new byte[] {8, 8, 8, 8})};
            });
    var reader =
        new SkillSourceReader(
            resolver, root, 1024, interrupt ? Duration.ofSeconds(30) : Duration.ZERO, null);
    try {
      for (int round = 0; round < 2; round++) {
        var lookups = new ArrayList<Thread>();
        for (int i = 0; i < 4; i++) {
          var read =
              new FutureTask<>(
                  () -> {
                    var failure =
                        assertThrows(DomainException.class, () -> reader.read(URL, null, null));
                    assertEquals(interrupt, Thread.currentThread().isInterrupted());
                    return failure.reason();
                  });
          Thread caller = Thread.ofVirtual().start(read);
          Thread lookup = started.poll(5, TimeUnit.SECONDS);
          assertNotNull(lookup);
          lookups.add(lookup);
          if (interrupt) {
            caller.interrupt();
          }
          assertEquals(
              interrupt ? "SKILL_SOURCE_CANCELLED" : "SKILL_SOURCE_TIMEOUT",
              read.get(5, TimeUnit.SECONDS));
        }
        var busy = assertThrows(DomainException.class, () -> reader.read(URL, null, null));
        assertEquals("SKILL_SOURCE_BUSY", busy.reason());
        release.release(4);
        for (Thread lookup : lookups) {
          assertTrue(lookup.join(Duration.ofSeconds(5)));
        }
      }
    } finally {
      release.release(5);
    }
  }
}
