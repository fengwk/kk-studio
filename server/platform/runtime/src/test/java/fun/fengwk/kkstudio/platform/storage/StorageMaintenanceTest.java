package fun.fengwk.kkstudio.platform.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.media.FfmpegStorageMediaProbe;
import fun.fengwk.kkstudio.platform.storage.media.StorageBlobPreviewService;
import fun.fengwk.kkstudio.platform.storage.media.StorageMediaProperties;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageObjectCleanupRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageMaintenanceProperties;
import fun.fengwk.kkstudio.platform.storage.service.StorageObjectCleanupService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadOperationLock;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptRepository;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Storage Maintenance 的 startup/poll/wake/close 生命周期与强依赖语义。 */
class StorageMaintenanceTest {

  private final TempUploadReceiptRepository tempReceipts = mock(TempUploadReceiptRepository.class);

  @Test
  void startupWakeAndFixedDelayPollDriveMaintenance() throws Exception {
    CountingUploadService uploads = new CountingUploadService(2);
    CountingBlobManager blobs = new CountingBlobManager(2);
    CountingObjectCleanupService cleanups = new CountingObjectCleanupService(2);
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads, blobs, cleanups, tempReceipts, properties(Duration.ofMillis(20)));
    try {
      maintenance.start();

      assertTrue(uploads.await(), "startup wake and periodic poll must both run");
      assertTrue(blobs.await());
      assertTrue(cleanups.await());
      assertTrue(maintenance.isRunning());
      maintenance.start();
    } finally {
      maintenance.close();
    }
  }

  /** 第二轮仅 Temp 回执清理满批，必须继续排空；等整个 drain 结束后断言不足一批时停止。 */
  @Test
  void startupWakeDrainsFullBlobAndTempUploadBatchesUntilIdle() throws Exception {
    StorageUploadService uploads = mock(StorageUploadService.class);
    Queue<Integer> uploadResults = new ArrayDeque<>(List.of(16, 5, 0));
    when(tempReceipts.deleteExpiredBatch())
        .thenReturn(0, TempUploadReceiptRepository.MAX_EXPIRY_BATCH, 0);
    CountDownLatch uploadCalls = new CountDownLatch(3);
    when(uploads.expireOnce())
        .thenAnswer(
            ignored -> {
              uploadCalls.countDown();
              return uploadResults.remove();
            });
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    Queue<Integer> blobResults = new ArrayDeque<>(List.of(16, 0, 0));
    CountDownLatch blobCalls = new CountDownLatch(3);
    when(blobs.sweepDeleting())
        .thenAnswer(
            ignored -> {
              blobCalls.countDown();
              return blobResults.remove();
            });
    StorageObjectCleanupService cleanups = mock(StorageObjectCleanupService.class);
    CountDownLatch cleanupCalls = new CountDownLatch(3);
    when(cleanups.sweepOnce())
        .thenAnswer(
            ignored -> {
              // Mockito 先记录调用再执行 Answer，因此信号发出时第三次调用已可验证。
              cleanupCalls.countDown();
              return 0;
            });
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads, blobs, cleanups, tempReceipts, properties(Duration.ofHours(1)));
    try {
      maintenance.start();

      assertTrue(uploadCalls.await(5, TimeUnit.SECONDS));
      assertTrue(blobCalls.await(5, TimeUnit.SECONDS));
      assertTrue(cleanupCalls.await(5, TimeUnit.SECONDS));
      // 同一单线程 executor 的屏障确认 drain 已自然退出，避免 close 掩盖多余批次。
      executor(maintenance).submit(() -> {}).get(5, TimeUnit.SECONDS);
    } finally {
      maintenance.close();
    }
    verify(uploads, times(3)).expireOnce();
    verify(blobs, times(3)).sweepDeleting();
    verify(cleanups, times(3)).sweepOnce();
    verify(tempReceipts, times(3)).deleteExpiredBatch();
  }

  /** 对象清理记录的全批次同样驱动 drain 继续，直到某一轮不足一个批次为止。 */
  @Test
  void fullObjectCleanupBatchesKeepDrainingUntilIdle() throws Exception {
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    Queue<Integer> cleanupResults = new ArrayDeque<>(List.of(16, 16, 2));
    CountDownLatch cleanupCalls = new CountDownLatch(3);
    StorageObjectCleanupService cleanups = mock(StorageObjectCleanupService.class);
    when(cleanups.sweepOnce())
        .thenAnswer(
            ignored -> {
              cleanupCalls.countDown();
              return cleanupResults.remove();
            });
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads, blobs, cleanups, tempReceipts, properties(Duration.ofHours(1)));
    try {
      maintenance.start();

      assertTrue(cleanupCalls.await(5, TimeUnit.SECONDS));
      // 最后一次 Answer 的信号只代表调用已记录；屏障才确认不足一批后不再 drain。
      executor(maintenance).submit(() -> {}).get(5, TimeUnit.SECONDS);
    } finally {
      maintenance.close();
    }
    verify(uploads, times(3)).expireOnce();
    verify(blobs, times(3)).sweepDeleting();
    verify(cleanups, times(3)).sweepOnce();
  }

  @Test
  void concurrentWakeRequestsAreCoalescedAndCloseIsIdempotent() throws Exception {
    BlockingUploadService uploads = new BlockingUploadService();
    CountingBlobManager blobs = new CountingBlobManager(2);
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads,
            blobs,
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)));
    try {
      maintenance.start();
      assertTrue(uploads.entered.await(5, TimeUnit.SECONDS));

      for (int i = 0; i < 100; i++) {
        maintenance.wake();
      }
      assertEquals(2, uploads.finished.getCount(), "首轮必须等全部唤醒发出后才可结束");
      uploads.release.countDown();
      assertTrue(uploads.finished.await(5, TimeUnit.SECONDS));
      executor(maintenance).submit(() -> {}).get(5, TimeUnit.SECONDS);
      assertEquals(2, uploads.calls.get());
    } finally {
      uploads.release.countDown();
      maintenance.close();
    }
    maintenance.close();
    assertFalse(maintenance.isRunning());
    int callsAfterClose = uploads.calls.get();
    maintenance.wake();
    assertEquals(callsAfterClose, uploads.calls.get(), "wake after close must be a no-op");
    assertThrows(IllegalStateException.class, maintenance::start);
  }

  @Test
  void rejectsNullDependenciesInConstructor() {
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    StorageObjectCleanupService cleanups = mock(StorageObjectCleanupService.class);
    StorageMaintenanceProperties props = properties(Duration.ofHours(1));
    assertThrows(
        NullPointerException.class,
        () -> new StorageMaintenance(null, blobs, cleanups, tempReceipts, props));
    assertThrows(
        NullPointerException.class,
        () -> new StorageMaintenance(uploads, null, cleanups, tempReceipts, props));
    assertThrows(
        NullPointerException.class,
        () -> new StorageMaintenance(uploads, blobs, null, tempReceipts, props));
    assertThrows(
        NullPointerException.class,
        () -> new StorageMaintenance(uploads, blobs, cleanups, tempReceipts, null));
  }

  /**
   * 测试意图：验证 SmartLifecycle 的 start/stop 可重复调用语义——stop 仅暂停后台维护并释放当前 executor， 之后仍可被 start 安全重启；只有
   * AutoCloseable.close 后才会永久关闭并拒绝 start。
   */
  @Test
  void stopSuspendsMaintenanceAndCanBeRestartedUntilClosed() throws Exception {
    CountingUploadService uploads = new CountingUploadService(1);
    CountingBlobManager blobs = new CountingBlobManager(1);
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads,
            blobs,
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)));
    try {
      maintenance.start();
      assertTrue(uploads.await());
      assertTrue(blobs.await());
      assertTrue(maintenance.isRunning());

      maintenance.stop();
      assertFalse(maintenance.isRunning());

      int callsBefore = uploads.calls.get();
      maintenance.wake();
      assertEquals(callsBefore, uploads.calls.get(), "wake while stopped must be a no-op");

      maintenance.start();
      assertTrue(maintenance.isRunning());

      maintenance.stop();
      assertFalse(maintenance.isRunning());
    } finally {
      maintenance.close();
    }
    assertThrows(
        IllegalStateException.class,
        maintenance::start,
        "start after close must throw IllegalStateException");
  }

  @Test
  void stopCallbackRunsAndServiceFailuresAreIsolated() throws Exception {
    StorageMaintenance stopped =
        new StorageMaintenance(
            mock(StorageUploadService.class),
            mock(StorageBlobManager.class),
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)));
    AtomicBoolean callbackRan = new AtomicBoolean();
    stopped.stop(() -> callbackRan.set(true));
    assertTrue(callbackRan.get());

    CountDownLatch uploadFailed = new CountDownLatch(1);
    StorageUploadService uploads = mock(StorageUploadService.class);
    when(uploads.expireOnce())
        .thenAnswer(
            ignored -> {
              uploadFailed.countDown();
              throw new IllegalStateException("upload failed");
            });
    CountDownLatch blobFailed = new CountDownLatch(1);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    when(blobs.sweepDeleting())
        .thenAnswer(
            ignored -> {
              blobFailed.countDown();
              throw new IllegalStateException("blob failed");
            });
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads,
            blobs,
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)));
    try {
      maintenance.start();
      assertTrue(uploadFailed.await(5, TimeUnit.SECONDS));
      assertTrue(blobFailed.await(5, TimeUnit.SECONDS));
      assertTrue(maintenance.isRunning());
    } finally {
      maintenance.close();
    }
  }

  @Test
  void drainFailureAndRejectedSubmissionAreContainedForLaterPolls() throws Exception {
    StorageUploadService failingUploads = mock(StorageUploadService.class);
    CountDownLatch failedDrain = new CountDownLatch(1);
    when(failingUploads.expireOnce())
        .thenAnswer(
            ignored -> {
              failedDrain.countDown();
              throw new IllegalStateException("drain failed");
            });
    StorageMaintenance failing =
        new StorageMaintenance(
            failingUploads,
            mock(StorageBlobManager.class),
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)));
    failing.start();
    try {
      assertTrue(failedDrain.await(5, TimeUnit.SECONDS));
      assertTrue(failing.isRunning(), "drain failure must not terminate the lifecycle");
    } finally {
      failing.close();
    }

    CountingUploadService uploads = new CountingUploadService(1);
    StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads,
            new CountingBlobManager(1),
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)));
    maintenance.start();
    assertTrue(uploads.await());
    ScheduledExecutorService owned = executor(maintenance);
    ScheduledExecutorService rejected = Executors.newSingleThreadScheduledExecutor();
    rejected.shutdownNow();
    setExecutor(maintenance, rejected);
    try {
      maintenance.wake();
      setExecutor(maintenance, null);
      maintenance.wake();
      assertTrue(maintenance.isRunning());
    } finally {
      setExecutor(maintenance, owned);
      maintenance.close();
    }
  }

  @Test
  void discardedQueuedWakeDoesNotBlockRestart() throws Exception {
    StorageUploadService uploads = mock(StorageUploadService.class);
    try (StorageMaintenance maintenance =
        new StorageMaintenance(
            uploads,
            mock(StorageBlobManager.class),
            mock(StorageObjectCleanupService.class),
            tempReceipts,
            properties(Duration.ofHours(1)))) {
      maintenance.start();
      ScheduledExecutorService first = executor(maintenance);
      CountDownLatch blocked = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      first.submit(
          () -> {
            blocked.countDown();
            release.await();
            return null;
          });
      assertTrue(blocked.await(5, TimeUnit.SECONDS));
      maintenance.wake();
      maintenance.stop();
      release.countDown();
      verify(uploads).expireOnce();
      maintenance.start();
      executor(maintenance).submit(() -> {}).get(5, TimeUnit.SECONDS);
      verify(uploads, times(2)).expireOnce();
    }
  }

  @Test
  void rejectsInvalidPollDurations() {
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    StorageObjectCleanupService cleanups = mock(StorageObjectCleanupService.class);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageMaintenance(
                uploads, blobs, cleanups, tempReceipts, properties(Duration.ZERO)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageMaintenance(
                uploads, blobs, cleanups, tempReceipts, properties(Duration.ofNanos(1))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageMaintenance(
                uploads,
                blobs,
                cleanups,
                tempReceipts,
                properties(Duration.ofSeconds(Long.MAX_VALUE))));
  }

  private static StorageMaintenanceProperties properties(Duration pollDelay) {
    StorageMaintenanceProperties properties = new StorageMaintenanceProperties();
    properties.setPollDelay(pollDelay);
    return properties;
  }

  private static ScheduledExecutorService executor(StorageMaintenance maintenance)
      throws ReflectiveOperationException {
    Field field = StorageMaintenance.class.getDeclaredField("executor");
    field.setAccessible(true);
    return (ScheduledExecutorService) field.get(maintenance);
  }

  private static void setExecutor(StorageMaintenance maintenance, ScheduledExecutorService executor)
      throws ReflectiveOperationException {
    Field field = StorageMaintenance.class.getDeclaredField("executor");
    field.setAccessible(true);
    field.set(maintenance, executor);
  }

  @SuppressWarnings("unchecked")
  private static ObjectProvider<StorageMaintenanceWakeup> wakeups() {
    return mock(ObjectProvider.class);
  }

  private static S3StorageService mockS3WithWriteTimeout() {
    S3StorageService s3 = mock(S3StorageService.class);
    when(s3.writeTimeout()).thenReturn(Duration.ofMinutes(2));
    return s3;
  }

  private static class CountingUploadService extends StorageUploadService {

    protected final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch latch;

    private CountingUploadService(int expectedCalls) {
      // 仅覆盖 expireOnce；其余方法不会被本测试触达，超类依赖用替身满足非空构造契约。
      super(
          mock(StorageUploadRepository.class),
          mock(StorageBlobRepository.class),
          mock(StorageBlobManager.class),
          mockS3WithWriteTimeout(),
          mock(S3PresignService.class),
          mock(FfmpegStorageMediaProbe.class),
          new StorageMediaProperties(),
          mock(StorageBlobPreviewService.class),
          mock(StorageObjectCleanupService.class),
          mock(StorageUploadOperationLock.class),
          wakeups(),
          SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
          new StorageMaintenanceProperties(),
          Clock.systemUTC(),
          mock(PlatformTransactionManager.class),
          TestIds::nextId);
      this.latch = new CountDownLatch(expectedCalls);
    }

    @Override
    public int expireOnce() {
      calls.incrementAndGet();
      latch.countDown();
      return 0;
    }

    private boolean await() throws InterruptedException {
      return latch.await(5, TimeUnit.SECONDS);
    }

    @Override
    public StorageUploadDTO reserve(StorageUploadReserveRequestDTO request, Long userId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public StorageUploadReadyDTO complete(Long uploadId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public StagedUpload stage(
        String filename, String mediaType, InputStream content, long maxBytes) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void delete(Long uploadId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ReadyUpload lockReady(Long uploadId) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class BlockingUploadService extends CountingUploadService {

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch finished = new CountDownLatch(2);

    private BlockingUploadService() {
      super(0);
    }

    @Override
    public int expireOnce() {
      int current = calls.incrementAndGet();
      if (current == 1) {
        entered.countDown();
        try {
          // 只由测试线程显式放行；断言失败时也会在 finally 中释放。
          release.await();
        } catch (InterruptedException ignored) {
          Thread.currentThread().interrupt();
          return 0;
        }
      }
      finished.countDown();
      return 0;
    }
  }

  private static final class CountingBlobManager extends StorageBlobManager {

    private final CountDownLatch latch;

    private CountingBlobManager(int expectedCalls) {
      // 仅覆盖 sweepDeleting；超类依赖用替身满足非空构造契约。
      super(
          mock(StorageBlobRepository.class),
          mock(S3StorageService.class),
          mock(S3PresignService.class),
          wakeups(),
          mock(StorageObjectCleanupService.class),
          Duration.ofMinutes(16),
          Duration.ofMinutes(10),
          mock(PlatformTransactionManager.class));
      this.latch = new CountDownLatch(expectedCalls);
    }

    @Override
    public int sweepDeleting() {
      latch.countDown();
      return 0;
    }

    private boolean await() throws InterruptedException {
      return latch.await(5, TimeUnit.SECONDS);
    }

    @Override
    public StorageBlob retain(Long blobId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean release(Long blobId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public StorageBlob getBlob(Long blobId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public StoragePresignedUrlDTO presignOriginalUrl(Long blobId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public StoragePresignedUrlDTO presignPreviewUrl(Long blobId) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class CountingObjectCleanupService extends StorageObjectCleanupService {

    private final CountDownLatch latch;

    private CountingObjectCleanupService(int expectedCalls) {
      // 仅覆盖 sweepOnce；超类依赖用替身满足非空构造契约。
      super(
          mock(StorageObjectCleanupRepository.class),
          mock(S3StorageService.class),
          new StorageMaintenanceProperties());
      this.latch = new CountDownLatch(expectedCalls);
    }

    @Override
    public void enqueue(String objectKey, Instant retireAfter) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void enqueueAfterDelay(String objectKey, Duration retireAfterDelay) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int sweepOnce() {
      latch.countDown();
      return 0;
    }

    private boolean await() throws InterruptedException {
      return latch.await(5, TimeUnit.SECONDS);
    }
  }
}
