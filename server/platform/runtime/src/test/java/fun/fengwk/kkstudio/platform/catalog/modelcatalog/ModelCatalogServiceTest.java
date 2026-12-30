package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.ModelCatalogFixtures.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogCandidateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogPageDTO;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** 6 小时缓存、single-flight、失败保留旧快照与游标分页的服务契约。 */
class ModelCatalogServiceTest {

  private static final String SERVICE_JSON = resource("service.json");
  private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

  private final ModelsDevCatalogParser parser = new ModelsDevCatalogParser();
  private final MutableClock clock = new MutableClock(START);

  @Test
  void cachesSnapshotUntilSixHourTtl() {
    AtomicInteger calls = new AtomicInteger();
    ModelCatalogService service =
        service(
            () -> {
              calls.incrementAndGet();
              return SERVICE_JSON;
            });

    ModelCatalogPageDTO first = service.page(null, null, 20);
    assertEquals(List.of("d1", "d2", "d3", "g1", "g2"), modelIds(first));
    assertFalse(first.isLoading());
    assertNull(first.getError());
    assertEquals(1, calls.get());

    service.page(null, null, 20);
    assertEquals(1, calls.get(), "fresh snapshot must not refetch");

    clock.advance(Duration.ofHours(6));
    ModelCatalogPageDTO refreshed = service.page(null, null, 20);
    assertEquals(2, calls.get(), "six-hour boundary is expired");
    assertEquals(List.of("d1", "d2", "d3", "g1", "g2"), modelIds(refreshed));
  }

  @Test
  void coalescesConcurrentFirstLoads() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ModelCatalogService service =
        service(
            () -> {
              calls.incrementAndGet();
              entered.countDown();
              await(release);
              return SERVICE_JSON;
            });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<ModelCatalogPageDTO> first = executor.submit(() -> service.page(null, null, 20));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      var second = waitingPage(service, executor);
      assertFalse(first.isDone());
      assertEquals(1, calls.get(), "concurrent loads must share one fetch");
      release.countDown();

      var page = first.get(5, TimeUnit.SECONDS);
      assertEquals(5, page.getItems().size());
      assertEquals(page, second.get(5, TimeUnit.SECONDS));
      assertEquals(1, calls.get());
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private static Future<ModelCatalogPageDTO> waitingPage(
      ModelCatalogService service, ExecutorService executor) {
    var reader = new AtomicReference<Thread>();
    var page =
        executor.submit(
            () -> {
              reader.set(Thread.currentThread());
              return service.page(null, null, 20);
            });
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (reader.get() == null
        || reader.get().getState() != Thread.State.WAITING
        || Arrays.stream(reader.get().getStackTrace())
            .noneMatch(
                frame ->
                    frame.getClassName().equals(ModelCatalogService.class.getName())
                        && frame.getMethodName().equals("page"))) {
      assertFalse(page.isDone());
      assertTrue(System.nanoTime() < deadline, "page reader did not wait for loading");
      Thread.onSpinWait();
    }
    assertFalse(page.isDone());
    return page;
  }

  @Test
  void pageWaitsForManualRefreshParsingAndRetainsSnapshotOnFailure() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var controlled = Mockito.spy(parser);
    var service = new ModelCatalogService(() -> SERVICE_JSON, controlled, clock);
    var first = service.page(null, null, 20);
    Mockito.doAnswer(
            call -> {
              entered.countDown();
              await(release);
              throw new CatalogPriceException("bad catalog");
            })
        .when(controlled)
        .parse(SERVICE_JSON);
    var executor = Executors.newSingleThreadExecutor();
    try {
      assertTrue(service.refresh().isLoading());
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      var page = waitingPage(service, executor);
      release.countDown();
      var failed = page.get(5, TimeUnit.SECONDS);
      assertFalse(failed.isLoading());
      assertNotNull(failed.getError());
      assertEquals(first.getItems(), failed.getItems());
      Mockito.verify(controlled, Mockito.times(2)).parse(SERVICE_JSON);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void failedRefreshKeepsPreviousSnapshotAndOriginalExpiry() {
    AtomicInteger calls = new AtomicInteger();
    ModelCatalogService service =
        service(
            () -> {
              if (calls.incrementAndGet() == 2) {
                throw new ModelCatalogFetchException("upstream boom");
              }
              return SERVICE_JSON;
            });

    ModelCatalogPageDTO first = service.page(null, null, 20);
    List<String> ids = modelIds(first);

    clock.advance(Duration.ofHours(6).plusSeconds(1));
    ModelCatalogPageDTO failed = service.page(null, null, 20);

    assertEquals(ids, modelIds(failed));
    assertTrue(failed.getError().contains("upstream boom"));
    assertFalse(failed.isLoading());
    assertEquals(2, calls.get());

    // 失败未更新缓存时间：当前距首次成功拉取约 11 小时（超过 6 小时 TTL，而距失败时刻仅 5 小时），必须再次请求上游。
    clock.advance(Duration.ofHours(5));
    ModelCatalogPageDTO retried = service.page(null, null, 20);
    assertEquals(3, calls.get(), "failed refresh must not extend the snapshot TTL");
    assertNull(retried.getError());
    assertEquals(ids, modelIds(retried));
  }

  @Test
  void pagesWithStableCursorAndBoundedQuery() {
    AtomicInteger calls = new AtomicInteger();
    ModelCatalogService service =
        service(
            () -> {
              calls.incrementAndGet();
              return SERVICE_JSON;
            });

    ModelCatalogPageDTO first = service.page(null, null, 2);
    assertEquals(List.of("d1", "d2"), modelIds(first));
    assertNotNull(first.getNextCursor());

    ModelCatalogPageDTO second = service.page(null, first.getNextCursor(), 2);
    assertEquals(List.of("d3", "g1"), modelIds(second));
    assertNotNull(second.getNextCursor());

    ModelCatalogPageDTO third = service.page(null, second.getNextCursor(), 2);
    assertEquals(List.of("g2"), modelIds(third));
    assertNull(third.getNextCursor());
    assertEquals(1, calls.get(), "pagination must reuse the cached snapshot");

    // 空白/大小写查询归一化；无效、旧 generation 与超长 cursor 都回到第一页。
    assertEquals(List.of("d1", "d2", "d3"), modelIds(service.page("  DELTA  ", null, 50)));
    assertEquals(List.of("d1", "d2"), modelIds(service.page(null, "not-base64", 2)));
    assertEquals(List.of("d1", "d2"), modelIds(service.page(null, cursor("0:1"), 2)));
    assertEquals(List.of("d1", "d2"), modelIds(service.page(null, "x".repeat(513), 2)));
    assertEquals(List.of(), modelIds(service.page("x".repeat(5000), null, 20)));

    // pageSize 边界：非正数回落到默认值，超过上限截到 50。
    assertEquals(5, service.page(null, null, 0).getItems().size());
    assertEquals(5, service.page(null, null, -1).getItems().size());
    assertEquals(5, service.page(null, null, 100).getItems().size());
  }

  @Test
  void recordsFetchFailureWithoutCrashing() {
    AtomicInteger calls = new AtomicInteger();
    ModelCatalogService service =
        service(
            () -> {
              calls.incrementAndGet();
              throw new ModelCatalogFetchException("v2 unavailable");
            });

    ModelCatalogPageDTO page = service.page(null, null, 20);
    assertEquals(List.of(), modelIds(page));
    assertTrue(page.getError().contains("v2 unavailable"));
    assertEquals(1, calls.get());
  }

  @Test
  void reportsUnexpectedLoadCompletionAndAllowsRefresh() {
    AtomicInteger calls = new AtomicInteger();
    ModelCatalogService service =
        service(
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw new AssertionError("private detail");
              }
              return SERVICE_JSON;
            });
    Logger logger = (Logger) LoggerFactory.getLogger(ModelCatalogService.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      ModelCatalogPageDTO page = service.page(null, null, 20);
      assertEquals(List.of(), modelIds(page));
      assertEquals(1, logs.list.size());
      ILoggingEvent event = logs.list.getFirst();
      assertEquals(Level.WARN, event.getLevel());
      assertTrue(event.getFormattedMessage().contains("model catalog load 1"));
      assertTrue(event.getFormattedMessage().contains("AssertionError"));
      assertFalse(event.getFormattedMessage().contains("private detail"));
      assertNull(event.getThrowableProxy());
      assertFalse(page.isLoading());
      assertEquals("catalog refresh failed", page.getError());
      assertEquals(1, calls.get());

      assertTrue(service.refresh().isLoading());
      ModelCatalogPageDTO refreshed = service.page(null, null, 20);
      assertEquals(List.of("d1", "d2", "d3", "g1", "g2"), modelIds(refreshed));
      assertFalse(refreshed.isLoading());
      assertNull(refreshed.getError());
      assertEquals(2, calls.get());
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  private ModelCatalogService service(ModelCatalogTransport transport) {
    return new ModelCatalogService(transport, parser, clock);
  }

  private static List<String> modelIds(ModelCatalogPageDTO page) {
    return page.getItems().stream().map(ModelCatalogCandidateDTO::getModelId).toList();
  }

  private static String cursor(String value) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for test latch");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for test latch", error);
    }
  }

  /** 可推进的 UTC clock，用于验证 6 小时 TTL 而不真实等待。 */
  private static final class MutableClock extends Clock {

    private final AtomicReference<Instant> current;

    private MutableClock(Instant start) {
      this.current = new AtomicReference<>(start);
    }

    void advance(Duration duration) {
      current.updateAndGet(instant -> instant.plus(duration));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current.get();
    }
  }
}
