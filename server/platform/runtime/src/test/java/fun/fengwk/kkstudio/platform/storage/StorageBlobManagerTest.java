package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageObjectCleanupService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.time.Duration;
import java.util.List;

/** release 到零后的提交回调只做快速本地 wake，回滚不 wake，且绝不执行 S3。 */
class StorageBlobManagerTest {

  private static final Duration ORIGINAL_RETIRE_DELAY = Duration.ofMinutes(16);
  private static final Duration PREVIEW_RETIRE_DELAY = Duration.ofMinutes(10);

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void committedReleaseWakesWithoutS3AndWakeFailureDoesNotEscape() {
    Long blobId = nextId();
    StorageBlobRepository repository = deletingRepository(blobId);
    S3StorageService s3 = mock(S3StorageService.class);
    S3PresignService presign = mock(S3PresignService.class);
    StorageMaintenanceWakeup wakeup = mock(StorageMaintenanceWakeup.class);
    ObjectProvider<StorageMaintenanceWakeup> provider = provider(wakeup);
    StorageBlobManager manager = newManager(repository, s3, presign, provider);
    TransactionSynchronizationManager.initSynchronization();

    long started = System.nanoTime();
    assertTrue(manager.release(blobId));
    List<TransactionSynchronization> synchronizations =
        TransactionSynchronizationManager.getSynchronizations();
    synchronizations.forEach(TransactionSynchronization::afterCommit);
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

    verify(wakeup).wake();
    verify(s3, never()).deleteObject(anyString());
    assertTrue(elapsedMillis < 1_000, "commit callback must return quickly");

    when(provider.getObject()).thenThrow(new IllegalStateException("wake failed"));
    synchronizations.forEach(TransactionSynchronization::afterCommit);
  }

  @Test
  void releasingSourceToZeroLeavesImageModelViewsToSweep() {
    Long sourceBlobId = nextId();
    StorageBlobRepository repository = deletingRepository(sourceBlobId);
    StorageMaintenanceWakeup wakeup = mock(StorageMaintenanceWakeup.class);
    StorageBlobManager manager =
        newManager(
            repository,
            mock(S3StorageService.class),
            mock(S3PresignService.class),
            provider(wakeup));
    TransactionSynchronizationManager.initSynchronization();

    assertTrue(manager.release(sourceBlobId));

    verify(repository).releaseOnce(sourceBlobId);
    verify(repository, never()).deleteImageModelViews(any());
    verify(repository, never()).lockByIds(any());
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    verify(wakeup).wake();
  }

  @Test
  void deletingSweepDeletesViewsAndReleasesEachViewOnceAfterLockingAll() {
    Long blobId = nextId();
    Long viewOne = nextId();
    Long viewTwo = nextId();
    StorageBlobRepository repository = mock(StorageBlobRepository.class);
    when(repository.listDeletingIds(StorageBlobManager.MAX_SWEEP_BATCH))
        .thenReturn(List.of(blobId));
    when(repository.getById(blobId)).thenReturn(deletingBlob(blobId));
    when(repository.deleteImageModelViews(blobId)).thenReturn(List.of(viewOne, viewTwo));
    when(repository.deleteDeleting(blobId)).thenReturn(true);
    when(repository.releaseOnce(viewOne)).thenReturn(true);
    when(repository.releaseOnce(viewTwo)).thenReturn(true);
    when(repository.getById(viewOne)).thenReturn(deletingBlob(viewOne));
    when(repository.getById(viewTwo)).thenReturn(deletingBlob(viewTwo));
    StorageMaintenanceWakeup wakeup = mock(StorageMaintenanceWakeup.class);
    StorageBlobManager manager =
        new StorageBlobManager(
            repository,
            mock(S3StorageService.class),
            mock(S3PresignService.class),
            provider(wakeup),
            mock(StorageObjectCleanupService.class),
            ORIGINAL_RETIRE_DELAY,
            PREVIEW_RETIRE_DELAY,
            mock(PlatformTransactionManager.class));
    TransactionSynchronizationManager.initSynchronization();

    assertEquals(1, manager.sweepDeleting());

    InOrder order = inOrder(repository);
    order.verify(repository).deleteImageModelViews(blobId);
    order.verify(repository).lockByIds(List.of(viewOne, viewTwo));
    order.verify(repository).releaseOnce(viewOne);
    order.verify(repository).releaseOnce(viewTwo);
    order.verify(repository).deleteDeleting(blobId);
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    verify(wakeup, times(2)).wake();
  }

  @Test
  void rolledBackReleaseDoesNotWake() {
    Long blobId = nextId();
    StorageMaintenanceWakeup wakeup = mock(StorageMaintenanceWakeup.class);
    StorageBlobManager manager =
        newManager(
            deletingRepository(blobId),
            mock(S3StorageService.class),
            mock(S3PresignService.class),
            provider(wakeup));
    TransactionSynchronizationManager.initSynchronization();

    assertTrue(manager.release(blobId));
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(
            synchronization ->
                synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

    verify(wakeup, never()).wake();
  }

  /** 测试意图：DELETING 清扫必须先在同一短事务内登记对象清理记录，提交之后才允许事务外删除对象； 否则对象删除与迟到写入之间会留下无事实残留。 */
  @Test
  void deletingSweepRegistersObjectKeysBeforeDeletingObjects() {
    Long blobId = nextId();
    StorageBlobRepository repository = mock(StorageBlobRepository.class);
    when(repository.listDeletingIds(StorageBlobManager.MAX_SWEEP_BATCH))
        .thenReturn(List.of(blobId));
    when(repository.getById(blobId)).thenReturn(deletingBlob(blobId));
    when(repository.deleteDeleting(blobId)).thenReturn(true);
    S3StorageService s3 = mock(S3StorageService.class);
    StorageObjectCleanupService cleanups = mock(StorageObjectCleanupService.class);
    StorageBlobManager manager =
        new StorageBlobManager(
            repository,
            s3,
            mock(S3PresignService.class),
            provider(mock(StorageMaintenanceWakeup.class)),
            cleanups,
            ORIGINAL_RETIRE_DELAY,
            PREVIEW_RETIRE_DELAY,
            mock(PlatformTransactionManager.class));

    assertEquals(1, manager.sweepDeleting());

    InOrder order = inOrder(cleanups, s3);
    order
        .verify(cleanups)
        .enqueueAfterDelay(StorageObjectKeys.blobPreview(blobId), PREVIEW_RETIRE_DELAY);
    order
        .verify(cleanups)
        .enqueueAfterDelay(StorageObjectKeys.blobOriginal(blobId), ORIGINAL_RETIRE_DELAY);
    order.verify(s3).deleteObjectIfExists(StorageObjectKeys.blobPreview(blobId));
    order.verify(s3).deleteObjectIfExists(StorageObjectKeys.blobOriginal(blobId));
    verify(repository).deleteDeleting(blobId);
  }

  /** 复核失败（已非 DELETING 或被并发 retain）时不得登记更不得删除任何对象。 */
  @Test
  void deletingSweepSkipsBlobThatIsNoLongerDeleting() {
    Long blobId = nextId();
    StorageBlobRepository repository = mock(StorageBlobRepository.class);
    when(repository.listDeletingIds(StorageBlobManager.MAX_SWEEP_BATCH))
        .thenReturn(List.of(blobId));
    StorageBlob active = new StorageBlob();
    active.setId(blobId);
    active.setRefCount(1L);
    when(repository.getById(blobId)).thenReturn(active);
    S3StorageService s3 = mock(S3StorageService.class);
    StorageObjectCleanupService cleanups = mock(StorageObjectCleanupService.class);
    StorageBlobManager manager =
        new StorageBlobManager(
            repository,
            s3,
            mock(S3PresignService.class),
            provider(mock(StorageMaintenanceWakeup.class)),
            cleanups,
            ORIGINAL_RETIRE_DELAY,
            PREVIEW_RETIRE_DELAY,
            mock(PlatformTransactionManager.class));

    assertEquals(0, manager.sweepDeleting());

    verify(cleanups, never()).enqueueAfterDelay(anyString(), any());
    verify(s3, never()).deleteObjectIfExists(anyString());
    verify(repository, never()).deleteDeleting(blobId);
  }

  private static StorageBlob deletingBlob(Long blobId) {
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setRefCount(0L);
    return blob;
  }

  private static StorageBlobManager newManager(
      StorageBlobRepository repository,
      S3StorageService s3,
      S3PresignService presign,
      ObjectProvider<StorageMaintenanceWakeup> provider) {
    return new StorageBlobManager(
        repository,
        s3,
        presign,
        provider,
        mock(StorageObjectCleanupService.class),
        ORIGINAL_RETIRE_DELAY,
        PREVIEW_RETIRE_DELAY,
        mock(PlatformTransactionManager.class));
  }

  private static StorageBlobRepository deletingRepository(Long blobId) {
    StorageBlobRepository repository = mock(StorageBlobRepository.class);
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setRefCount(0L);
    when(repository.releaseOnce(blobId)).thenReturn(true);
    when(repository.getById(blobId)).thenReturn(blob);
    return repository;
  }

  private static <T> ObjectProvider<T> provider(T value) {
    @SuppressWarnings("unchecked")
    ObjectProvider<T> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(value);
    return provider;
  }
}
