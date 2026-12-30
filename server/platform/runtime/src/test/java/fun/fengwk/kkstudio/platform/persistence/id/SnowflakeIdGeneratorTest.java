package fun.fengwk.kkstudio.platform.persistence.id;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.persistence.id.JdbcSnowflakeWorkerClient.Window;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class SnowflakeIdGeneratorTest {
  private static final long EPOCH = SnowflakeIdGenerator.EPOCH_MS;
  private final JdbcSnowflakeWorkerClient client = mock(JdbcSnowflakeWorkerClient.class);
  private final AtomicLong nano = new AtomicLong();
  private final AtomicLong wall = new AtomicLong();

  @Test
  void sharedSequenceIsUniqueAndThe513thCallWaitsForAnotherMillisecond() throws Exception {
    long start = EPOCH + 9;
    when(client.claim()).thenReturn(window(17, start));
    var reads = new AtomicInteger();
    var waiting = new CountDownLatch(1);
    try (var generator =
            new SnowflakeIdGenerator(
                client,
                () -> {
                  if (Thread.currentThread().getName().equals("overflow")
                      && reads.incrementAndGet() == 3) {
                    waiting.countDown();
                  }
                  return nano.get();
                },
                wall::get);
        var pool = Executors.newFixedThreadPool(8);
        var overflow =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("overflow").factory())) {
      generator.refresh();
      var tasks = new ArrayList<Callable<Long>>();
      for (int i = 0; i < 512; i++) {
        tasks.add(generator::nextId);
      }
      var ids = new HashSet<Long>();
      long prefix = (9L << 17) | (17L << 9);
      for (var task : pool.invokeAll(tasks, 5, TimeUnit.SECONDS)) {
        long id = task.get();
        assertEquals(prefix, id & ~511L);
        assertTrue(ids.add(id));
      }
      var next = overflow.submit(generator::nextId);
      try {
        assertTrue(waiting.await(5, TimeUnit.SECONDS));
      } finally {
        nano.set(1_000_000);
      }
      assertEquals(prefix + (1L << 17), next.get(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void checksEpochZeroAndTheLastEncodableTimestamp() throws Exception {
    when(client.claim())
        .thenReturn(window(0, EPOCH), window(255, SnowflakeIdGenerator.TIME_LIMIT_MS - 1));
    try (var generator = generator()) {
      generator.refresh();
      assertEquals(1, generator.nextId());
    }
    try (var generator = generator()) {
      generator.refresh();
      for (int i = 0; i < 511; i++) {
        generator.nextId();
      }
      assertEquals((1L << 59) - 1, generator.nextId());
      nano.set(1_000_000);
      assertThrows(IllegalStateException.class, generator::nextId);
    }
  }

  @Test
  void subtractsRequestLatencyAndWallClockRollbackCannotExtendTheWindow() throws Exception {
    when(client.claim())
        .thenAnswer(
            call -> {
              nano.set(TimeUnit.SECONDS.toNanos(20));
              return window(0, EPOCH + 1);
            });
    try (var generator = generator()) {
      generator.refresh();
      assertEquals(1, generator.nextId() >>> 17);
      wall.set(-TimeUnit.DAYS.toMillis(1));
      nano.set(TimeUnit.MILLISECONDS.toNanos(44_999));
      assertEquals(25_000, generator.nextId() >>> 17);
      nano.set(TimeUnit.SECONDS.toNanos(45));
      assertThrows(IllegalStateException.class, generator::nextId);
    }
  }

  @Test
  void rejectedOrUnknownRenewalNeverPublishesANewUpperBound() throws Exception {
    Window old = window(0, EPOCH + 1);
    when(client.claim()).thenReturn(old);
    when(client.renew(old)).thenThrow(new SQLException("unknown commit")).thenReturn(null);
    try (var generator = generator()) {
      generator.refresh();
      long first = generator.nextId();
      assertThrows(SQLException.class, generator::refresh);
      assertEquals(first + 1, generator.nextId());
      generator.refresh();
      assertThrows(IllegalStateException.class, generator::nextId);
    }
  }

  @Test
  void renewalCompletingAfterExpiryOrCloseCannotReviveTheLease() throws Exception {
    Window old = window(0, EPOCH + 1);
    Window renewed = new Window(0, old.ownerToken(), EPOCH + 15_001, EPOCH + 60_001);
    when(client.claim()).thenReturn(old);
    try (var generator = generator()) {
      generator.refresh();
      when(client.renew(old))
          .thenAnswer(
              call -> {
                nano.set(TimeUnit.SECONDS.toNanos(45));
                return renewed;
              });
      generator.refresh();
      assertThrows(IllegalStateException.class, generator::nextId);
    }
    try (var generator = generator();
        var pool = Executors.newSingleThreadExecutor()) {
      var entered = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      generator.refresh();
      when(client.renew(old))
          .thenAnswer(
              call -> {
                entered.countDown();
                assertTrue(resume.await(5, TimeUnit.SECONDS));
                return renewed;
              });
      var pending =
          pool.submit(
              () -> {
                generator.refresh();
                return null;
              });
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertTrue(generator.nextId() > 0);
        generator.close();
      } finally {
        resume.countDown();
      }
      pending.get(5, TimeUnit.SECONDS);
      assertThrows(IllegalStateException.class, generator::nextId);
    }
  }

  private SnowflakeIdGenerator generator() {
    return new SnowflakeIdGenerator(client, nano::get, wall::get);
  }

  private static Window window(int worker, long start) {
    return new Window(
        worker, UUID.randomUUID(), start, start + JdbcSnowflakeWorkerClient.WINDOW_MS);
  }
}
