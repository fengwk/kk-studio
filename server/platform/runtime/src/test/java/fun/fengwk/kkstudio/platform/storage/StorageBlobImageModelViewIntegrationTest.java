package fun.fengwk.kkstudio.platform.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 原图零引用后的派生图释放由后台回收逐轮完成，并与视图登记按统一锁序并发。 */
class StorageBlobImageModelViewIntegrationTest extends PostgresSpringTestSupport {

  private static final UUID SOURCE = UUID.fromString("20000000-0000-4000-8000-000000000001");
  private static final UUID VIEW = UUID.fromString("10000000-0000-4000-8000-000000000001");
  private static final UUID CHAINED_VIEW = UUID.fromString("10000000-0000-4000-8000-000000000002");

  @Autowired private StorageBlobManager blobs;
  @Autowired private StorageBlobRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  // 本类手动驱动回收轮次，避免后台维护线程并发删除被测行。
  @MockitoBean private StorageMaintenance maintenance;

  private TransactionTemplate tx;

  @BeforeEach
  void setUp() {
    tx = new TransactionTemplate(transactionManager);
  }

  @Test
  void releaseLeavesDerivedViewsForSweepAndEachRoundReleasesOneLevel() {
    insertBlob(SOURCE, 1);
    insertBlob(CHAINED_VIEW, 1);
    insertBlob(VIEW, 1);
    insertView(SOURCE, CHAINED_VIEW);
    insertView(CHAINED_VIEW, VIEW);

    tx.executeWithoutResult(status -> assertTrue(blobs.release(SOURCE)));

    // 原图归零只更新自身行；派生关系与派生图引用在下一轮回收前保持不变。
    assertEquals(0L, refCount(SOURCE));
    assertEquals(1L, refCount(CHAINED_VIEW));
    assertEquals(1L, refCount(VIEW));
    assertEquals(1, viewCount(SOURCE));
    assertEquals(1, viewCount(CHAINED_VIEW));

    assertEquals(1, blobs.sweepDeleting());
    assertEquals(0, blobCount(SOURCE));
    assertEquals(0L, refCount(CHAINED_VIEW));
    assertEquals(1L, refCount(VIEW));
    assertEquals(0, viewCount(SOURCE));
    assertEquals(1, viewCount(CHAINED_VIEW));
    assertEquals(1, blobCount(CHAINED_VIEW));

    assertEquals(1, blobs.sweepDeleting());
    assertEquals(0, blobCount(CHAINED_VIEW));
    assertEquals(0L, refCount(VIEW));
    assertEquals(0, viewCount(CHAINED_VIEW));
    assertEquals(1, blobCount(VIEW));

    assertEquals(1, blobs.sweepDeleting());
    assertEquals(0, blobCount(VIEW));
  }

  @Test
  void viewHeldByAnotherOwnerIsReleasedOnceAndNotDeleted() {
    insertBlob(SOURCE, 1);
    insertBlob(VIEW, 2);
    insertView(SOURCE, VIEW);

    tx.executeWithoutResult(status -> assertTrue(blobs.release(SOURCE)));

    assertEquals(0L, refCount(SOURCE));
    assertEquals(2L, refCount(VIEW));
    assertEquals(1, viewCount(SOURCE));

    assertEquals(1, blobs.sweepDeleting());
    assertEquals(0, blobCount(SOURCE));
    assertEquals(0, viewCount(SOURCE));
    assertEquals(1L, refCount(VIEW));
    assertEquals(1, blobCount(VIEW));

    assertEquals(0, blobs.sweepDeleting());
    assertEquals(1L, refCount(VIEW));
    assertEquals(1, blobCount(VIEW));
  }

  /** A 登记视图；B 释放原图最后引用并等待 A；C 与 A 同样登记同一视图（锁 {SOURCE, VIEW}）。 */
  @Test
  void releaseWaitingForViewRegistrationDoesNotDeadlock() throws Exception {
    insertBlob(SOURCE, 1);
    insertBlob(VIEW, 1);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      Future<?> registration =
          pool.submit(
              () ->
                  tx.executeWithoutResult(
                      status -> {
                        blobs.lockBlobs(List.of(SOURCE));
                        repository.insertImageModelView(
                            new StorageBlobRepository.ImageModelView(
                                SOURCE, ImageInputTier.P720, VIEW, 10, 10, 5, 5));
                        held.countDown();
                        await(release);
                      }));
      assertTrue(held.await(10, TimeUnit.SECONDS));
      Future<?> releaseSource =
          pool.submit(() -> tx.executeWithoutResult(status -> blobs.release(SOURCE)));
      awaitLockWaiters(1);
      Future<?> lockingConsumer =
          pool.submit(
              () -> tx.executeWithoutResult(status -> blobs.lockBlobs(List.of(SOURCE, VIEW))));
      awaitLockWaiters(2);
      release.countDown();
      await(registration);
      await(releaseSource);
      await(lockingConsumer);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  /** 两个回收者同时处理同一零引用原图时，关系删除的 returning 只交给一方，派生图引用只释放一次。 */
  @Test
  void concurrentSweepersReleaseViewExactlyOnce() throws Exception {
    insertBlob(SOURCE, 1);
    insertBlob(VIEW, 2);
    insertView(SOURCE, VIEW);
    tx.executeWithoutResult(status -> assertTrue(blobs.release(SOURCE)));

    try (Connection blocker = jdbc.getDataSource().getConnection()) {
      blocker.setAutoCommit(false);
      lockView(blocker, VIEW);
      int blockerPid = backendPid(blocker);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<Integer> first = pool.submit(blobs::sweepDeleting);
        awaitBlockedBy(blockerPid, 1);
        Future<Integer> second = pool.submit(blobs::sweepDeleting);
        awaitLockWaiters(2);
        blocker.rollback();
        await(first);
        await(second);
      } finally {
        pool.shutdownNow();
        blocker.rollback();
      }
    }

    assertEquals(1L, refCount(VIEW));
    assertEquals(1, blobCount(VIEW));
    assertEquals(0, viewCount(SOURCE));
    assertEquals(0, blobCount(SOURCE));
  }

  private void insertBlob(UUID id, long refCount) {
    jdbc.update(
        "insert into storage_blob(id, sha256, size_bytes, media_type, ref_count)"
            + " values (?, ?, 1, 'image/png', ?)",
        id,
        id.toString().replace("-", "") + "0".repeat(32),
        refCount);
  }

  private void insertView(UUID sourceBlobId, UUID viewBlobId) {
    jdbc.update(
        "insert into storage_image_model_view (source_blob_id, image_tier, view_blob_id,"
            + " original_width, original_height, display_width, display_height)"
            + " values (?, '720P', ?, 16, 16, 16, 16)",
        sourceBlobId,
        viewBlobId);
  }

  private long refCount(UUID blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, blobId);
  }

  private int blobCount(UUID blobId) {
    return jdbc.queryForObject(
        "select count(*) from storage_blob where id = ?", Integer.class, blobId);
  }

  private int viewCount(UUID sourceBlobId) {
    return jdbc.queryForObject(
        "select count(*) from storage_image_model_view where source_blob_id = ?",
        Integer.class,
        sourceBlobId);
  }

  private static void lockView(Connection connection, UUID viewId) throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement("select id from storage_blob where id = ? for update")) {
      statement.setObject(1, viewId);
      try (ResultSet ignored = statement.executeQuery()) {
        assertTrue(ignored.next());
      }
    }
  }

  private static int backendPid(Connection connection) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()");
        ResultSet result = statement.executeQuery()) {
      result.next();
      return result.getInt(1);
    }
  }

  private void awaitLockWaiters(int count) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    String sql =
        "select count(*) from pg_stat_activity where datname = current_database()"
            + " and state = 'active' and wait_event_type = 'Lock'";
    while (jdbc.queryForObject(sql, Long.class) < count) {
      assertTrue(System.nanoTime() < deadline, "timed out waiting for " + count + " lock waiters");
      Thread.onSpinWait();
    }
  }

  private void awaitBlockedBy(int blockerPid, int count) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    String sql =
        "select count(*) from pg_stat_activity where datname = current_database()"
            + " and state = 'active' and wait_event_type = 'Lock'"
            + " and ? = any(pg_blocking_pids(pid))";
    while (jdbc.queryForObject(sql, Long.class, blockerPid) < count) {
      assertTrue(
          System.nanoTime() < deadline,
          "timed out waiting for " + count + " queries blocked by backend " + blockerPid);
      Thread.onSpinWait();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for transaction release");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while waiting for transaction release", interrupted);
    }
  }

  private static <T> T await(Future<T> future) throws Exception {
    try {
      return future.get(30, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      throw new AssertionError(
          "concurrent storage transaction failed: "
              + (cause == null ? failure.toString() : cause.toString()),
          cause == null ? failure : cause);
    }
  }
}
