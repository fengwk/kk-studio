package fun.fengwk.kkstudio.platform.storage.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.platform.storage.configuration.StorageMaintenanceProperties;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageObjectCleanupRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageObjectCleanupRepository.ClaimedCleanup;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 对象清理服务的有界退休与事务边界单元测试。
 *
 * <p>测试意图：验证认领参数由配置时长换算；截止前成功删除保留墓碑不退休；截止后成功删除按「先 S3 DELETE、后 CAS 删除墓碑」顺序执行；删除失败始终退避重试绝不删除墓碑；
 * 事务契约与非法配置均被严格拒绝。
 */
class StorageObjectCleanupServiceTest {

  private static final long INTERVAL_MILLIS = 7_200_000L;
  private static final long RETRY_MILLIS = 45_000L;

  @AfterEach
  void clearTransactionState() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  /** 测试意图：截止前认领（retireEligible=false）成功删除对象后保留墓碑、不触发退休也不额外改写重试时间。 */
  @Test
  void sweepBeforeRetireAfterDeletesObjectAndKeepsTombstone() {
    Instant retireAfter = Instant.parse("2026-11-29T16:00:00Z");
    StorageObjectCleanupRepository repository = mock(StorageObjectCleanupRepository.class);
    when(repository.claimDue(
            StorageObjectCleanupService.MAX_CLEANUP_BATCH, INTERVAL_MILLIS, RETRY_MILLIS))
        .thenReturn(
            List.of(
                new ClaimedCleanup("a", retireAfter, false),
                new ClaimedCleanup("b", retireAfter, false)));
    S3StorageService s3 = mock(S3StorageService.class);
    StorageObjectCleanupService service =
        new StorageObjectCleanupService(
            repository, s3, properties(Duration.ofHours(2), Duration.ofSeconds(45)));

    assertEquals(2, service.sweepOnce());

    verify(repository)
        .claimDue(StorageObjectCleanupService.MAX_CLEANUP_BATCH, INTERVAL_MILLIS, RETRY_MILLIS);
    verify(s3).deleteObjectIfExists("a");
    verify(s3).deleteObjectIfExists("b");
    verify(repository, never()).retireIfUnchanged(anyString(), any());
    verify(repository, never()).reschedule(anyString(), anyLong());
  }

  /** 测试意图：截止后认领（retireEligible=true）必须先执行 S3 DELETE，成功后再以认领时的 retireAfter CAS 退休墓碑。 */
  @Test
  void sweepAfterRetireAfterDeletesObjectThenRetiresTombstoneWithCas() {
    Instant retireAfter = Instant.parse("2026-11-29T12:00:00Z");
    StorageObjectCleanupRepository repository = mock(StorageObjectCleanupRepository.class);
    when(repository.claimDue(
            StorageObjectCleanupService.MAX_CLEANUP_BATCH, INTERVAL_MILLIS, RETRY_MILLIS))
        .thenReturn(List.of(new ClaimedCleanup("a", retireAfter, true)));
    S3StorageService s3 = mock(S3StorageService.class);
    StorageObjectCleanupService service =
        new StorageObjectCleanupService(
            repository, s3, properties(Duration.ofHours(2), Duration.ofSeconds(45)));

    assertEquals(1, service.sweepOnce());

    InOrder order = inOrder(s3, repository);
    order.verify(s3).deleteObjectIfExists("a");
    order.verify(repository).retireIfUnchanged("a", retireAfter);
    verify(repository, never()).reschedule(anyString(), anyLong());
  }

  /** 测试意图：即便已超过 retire_after，S3 DELETE 失败时也绝不删除墓碑，必须改到短重试退避。 */
  @Test
  void failedDeleteAfterRetireAfterNeverRetiresAndReschedulesShortRetry() {
    Instant retireAfter = Instant.parse("2026-11-29T12:00:00Z");
    StorageObjectCleanupRepository repository = mock(StorageObjectCleanupRepository.class);
    when(repository.claimDue(
            StorageObjectCleanupService.MAX_CLEANUP_BATCH, INTERVAL_MILLIS, RETRY_MILLIS))
        .thenReturn(List.of(new ClaimedCleanup("a", retireAfter, true)));
    S3StorageService s3 = mock(S3StorageService.class);
    doThrow(new IllegalStateException("S3 unavailable")).when(s3).deleteObjectIfExists("a");
    StorageObjectCleanupService service =
        new StorageObjectCleanupService(
            repository, s3, properties(Duration.ofHours(2), Duration.ofSeconds(45)));

    assertEquals(1, service.sweepOnce());

    verify(repository, never()).retireIfUnchanged(anyString(), any());
    verify(repository).reschedule("a", RETRY_MILLIS);
  }

  /** 测试意图：失败后的退避写回或成功后的退休写回异常都不能中断本批次后续记录处理。 */
  @Test
  void repositoryErrorsDuringSettleNeverEscapeTheSweep() {
    Instant retireAfter = Instant.parse("2026-11-29T12:00:00Z");
    StorageObjectCleanupRepository repository = mock(StorageObjectCleanupRepository.class);
    when(repository.claimDue(
            StorageObjectCleanupService.MAX_CLEANUP_BATCH, INTERVAL_MILLIS, RETRY_MILLIS))
        .thenReturn(
            List.of(
                new ClaimedCleanup("a", retireAfter, true),
                new ClaimedCleanup("b", retireAfter, true)));
    when(repository.reschedule("a", RETRY_MILLIS))
        .thenThrow(new IllegalStateException("database unavailable"));
    when(repository.retireIfUnchanged("b", retireAfter))
        .thenThrow(new IllegalStateException("database unavailable"));
    S3StorageService s3 = mock(S3StorageService.class);
    doThrow(new IllegalStateException("S3 unavailable")).when(s3).deleteObjectIfExists("a");
    StorageObjectCleanupService service =
        new StorageObjectCleanupService(
            repository, s3, properties(Duration.ofHours(2), Duration.ofSeconds(45)));

    assertEquals(2, service.sweepOnce());

    verify(repository).reschedule("a", RETRY_MILLIS);
    verify(s3).deleteObjectIfExists("b");
    verify(repository).retireIfUnchanged("b", retireAfter);
  }

  /** 测试意图：两种入队入口都必须运行在活动事务中，且严格校验退休边界参数。 */
  @Test
  void enqueueRequiresAnActiveTransactionAndValidRetireBounds() {
    StorageObjectCleanupRepository repository = mock(StorageObjectCleanupRepository.class);
    StorageObjectCleanupService service =
        new StorageObjectCleanupService(repository, mock(S3StorageService.class), properties());
    Instant retireAfter = Instant.parse("2026-11-29T18:00:00Z");

    assertThrows(
        IllegalStateException.class,
        () -> service.enqueue("uploads/x/original", retireAfter),
        "a record must never be committed outside the fact it protects");
    assertThrows(
        IllegalStateException.class,
        () -> service.enqueueAfterDelay("blobs/x/original", Duration.ofMinutes(10)));
    verify(repository, never()).upsert(anyString(), any());
    verify(repository, never()).upsertAfterDelay(anyString(), anyLong());

    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);

    service.enqueue("uploads/x/original", retireAfter);
    verify(repository).upsert("uploads/x/original", retireAfter);

    service.enqueueAfterDelay("blobs/x/original", Duration.ofMinutes(10));
    verify(repository).upsertAfterDelay("blobs/x/original", 600_000L);

    service.enqueueAfterDelay("blobs/y/original", Duration.ZERO);
    verify(repository).upsertAfterDelay("blobs/y/original", 0L);

    assertThrows(NullPointerException.class, () -> service.enqueue("uploads/x/original", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.enqueueAfterDelay("blobs/x/original", Duration.ofSeconds(-1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.enqueueAfterDelay("blobs/x/original", Duration.ofNanos(1)));
  }

  @Test
  void sweepRefusesToRunInsideADatabaseTransaction() {
    StorageObjectCleanupService service =
        new StorageObjectCleanupService(
            mock(StorageObjectCleanupRepository.class), mock(S3StorageService.class), properties());

    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);

    assertThrows(
        IllegalStateException.class,
        service::sweepOnce,
        "object deletion is S3 I/O and must never run inside a database transaction");
  }

  @Test
  void rejectsUnsafeConfiguredDelays() {
    StorageObjectCleanupRepository repository = mock(StorageObjectCleanupRepository.class);
    S3StorageService s3 = mock(S3StorageService.class);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageObjectCleanupService(
                repository, s3, properties(Duration.ZERO, Duration.ofSeconds(45))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageObjectCleanupService(
                repository, s3, properties(Duration.ofNanos(1), Duration.ofSeconds(45))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageObjectCleanupService(
                repository,
                s3,
                properties(Duration.ofSeconds(Long.MAX_VALUE), Duration.ofSeconds(45))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StorageObjectCleanupService(
                repository, s3, properties(Duration.ofHours(2), Duration.ZERO)));
    assertThrows(
        NullPointerException.class, () -> new StorageObjectCleanupService(repository, s3, null));
  }

  private static StorageMaintenanceProperties properties() {
    return properties(Duration.ofHours(2), Duration.ofSeconds(30));
  }

  private static StorageMaintenanceProperties properties(
      Duration cleanupInterval, Duration retryDelay) {
    StorageMaintenanceProperties properties = new StorageMaintenanceProperties();
    properties.setObjectCleanupInterval(cleanupInterval);
    properties.setObjectCleanupRetryDelay(retryDelay);
    return properties;
  }
}
