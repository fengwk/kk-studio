package fun.fengwk.kkstudio.platform.storage.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ContentDisposition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.storage.StorageMaintenanceWakeup;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * blob 生命周期与预签名入口（全局 Blob 存储的显式 owner API）。
 *
 * <p>{@link #retain} 与 {@link #release} 必须运行在事务中（Spring {@code MANDATORY} 传播）： retain 仅对 ACTIVE 行生效
 * （DELETING 为终态，不可再 retain），release 将引用减一，减到 0 时在同一事务内切换到 DELETING， 并在事务提交后只唤醒本地后台维护线程；后台按
 * 预览→原始→行的顺序回收 S3 对象并条件删除行。原图零引用后的首轮回收在短事务内删除派生视图关系并逐个释放派生图引用，归零的派生图在后续轮次回收。 计数 FK（{@code
 * storage_upload.blob_id -> storage_blob.id}）为 RESTRICT，不会围绕本管理器发生级联删除。
 *
 * <p>所有状态切换由条件 UPDATE 在数据库行锁上串行化，应用层不持有长事务。DELETING 是终态（retain 只在 ACTIVE 行生效），因此后台清扫先在最短短事务内复核状态/引用
 * 并把待删对象登记为耐久清理记录，提交后才在事务外幂等删除对象；即便对象删除失败或之后又被迟到写入重建，清理记录也会让后台最终收敛，DELETING 永不反转回 ACTIVE。
 *
 * @author fengwk
 */
@Slf4j
public class StorageBlobManager {

  /** DELETING 清扫批次上限：后台维护据此判断是否已排空。 */
  public static final int MAX_SWEEP_BATCH = 16;

  private final StorageBlobRepository blobRepository;
  private final S3StorageService s3StorageService;
  private final S3PresignService s3PresignService;
  private final ObjectProvider<StorageMaintenanceWakeup> maintenanceWakeups;
  private final StorageObjectCleanupService objectCleanupService;
  private final Duration blobOriginalRetireDelay;
  private final Duration blobPreviewRetireDelay;
  private final TransactionTemplate transactionTemplate;

  public StorageBlobManager(
      StorageBlobRepository blobRepository,
      S3StorageService s3StorageService,
      S3PresignService s3PresignService,
      ObjectProvider<StorageMaintenanceWakeup> maintenanceWakeups,
      StorageObjectCleanupService objectCleanupService,
      Duration blobOriginalRetireDelay,
      Duration blobPreviewRetireDelay,
      PlatformTransactionManager transactionManager) {
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
    this.s3StorageService = Objects.requireNonNull(s3StorageService, "s3StorageService");
    this.s3PresignService = Objects.requireNonNull(s3PresignService, "s3PresignService");
    this.maintenanceWakeups = Objects.requireNonNull(maintenanceWakeups, "maintenanceWakeups");
    this.objectCleanupService =
        Objects.requireNonNull(objectCleanupService, "objectCleanupService");
    this.blobOriginalRetireDelay =
        requirePositiveDuration(blobOriginalRetireDelay, "blobOriginalRetireDelay");
    this.blobPreviewRetireDelay =
        requirePositiveDuration(blobPreviewRetireDelay, "blobPreviewRetireDelay");
    this.transactionTemplate =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
  }

  /**
   * 事务内 retain：{@code ref_count + 1}。
   *
   * @return retain 后的 blob 行
   * @throws DomainException blob 不存在或已 DELETING
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public StorageBlob retain(UUID blobId) {
    Objects.requireNonNull(blobId, "blobId must not be null");
    if (!blobRepository.incrementRefCount(blobId)) {
      throw DomainException.notFound("blob", "unknown blob: " + blobId);
    }
    StorageBlob blob = blobRepository.getById(blobId);
    if (blob == null) {
      throw DomainException.notFound("blob", "unknown blob: " + blobId);
    }
    return blob;
  }

  /**
   * 事务内按 ID 升序锁定一组 Blob 行；空集合直接返回。
   *
   * <p>同一事务可能改动多个 Blob 的引用时，在取得业务行锁与上传行锁之后、首次改动引用之前，以全部目标调用一次。
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockBlobs(Collection<UUID> blobIds) {
    Objects.requireNonNull(blobIds, "blobIds must not be null");
    if (blobIds.isEmpty()) {
      return;
    }
    blobRepository.lockByIds(blobIds);
  }

  /**
   * 事务内 release：{@code ref_count - 1}，减到 0 时在提交后唤醒后台回收。
   *
   * @return true 表示本次调用释放了一个活跃引用；false 表示 blob 已 DELETING/不存在（幂等，调用方按已释放处理）
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean release(UUID blobId) {
    Objects.requireNonNull(blobId, "blobId must not be null");
    return releaseLocked(blobId);
  }

  private boolean releaseLocked(UUID blobId) {
    if (!blobRepository.releaseOnce(blobId)) {
      // 已 DELETING 或不存在：幂等视为已释放。
      return false;
    }
    // 读回引用计数，决定是否注册提交后清理。
    StorageBlob blob = blobRepository.getById(blobId);
    if (blob != null && blob.getState() == StorageBlobState.DELETING) {
      registerMaintenanceWakeup(blobId);
    }
    return true;
  }

  private void registerMaintenanceWakeup(UUID blobId) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              StorageMaintenanceWakeup wakeup = maintenanceWakeups.getObject();
              wakeup.wake();
            } catch (RuntimeException error) {
              // API 事务已经提交：本地唤醒只是低延迟提示，失败由 periodic poll 恢复且绝不向调用方冒泡。
              log.warn(
                  "storage maintenance wake failed for deleting blob {}: {}",
                  blobId,
                  error.getClass().getSimpleName());
            }
          }
        });
  }

  /** 读取 blob 行（不存在时返回 null；状态由调用方解释）。 */
  public StorageBlob getBlob(UUID blobId) {
    Objects.requireNonNull(blobId, "blobId must not be null");
    return blobRepository.getById(blobId);
  }

  /** 为 ACTIVE blob 生成原始内容 GET 预签名 URL（DELETING/不存在抛 404 语义异常）。 */
  public StoragePresignedUrlDTO presignOriginalUrl(UUID blobId) {
    return presignOriginalUrl(blobId, null);
  }

  /** 为 ACTIVE blob 签发原件 URL，并将指定的响应 Content-Disposition 纳入签名。 */
  public StoragePresignedUrlDTO presignOriginalUrl(UUID blobId, ContentDisposition disposition) {
    StorageBlob blob = requireActive(blobId);
    String key = StorageObjectKeys.blobOriginal(blobId);
    StoragePresignedUrlDTO signed =
        StoragePresignedUrls.from(
            disposition == null
                ? s3PresignService.presignDownload(key, null)
                : s3PresignService.presignDownload(key, null, disposition.toString()));
    signed.setMediaType(blob.getMediaType());
    signed.setSizeBytes(blob.getSizeBytes());
    return signed;
  }

  /** 为 ACTIVE blob 生成预览 GET 预签名 URL（DELETING/不存在抛 404 语义异常）。 */
  public StoragePresignedUrlDTO presignPreviewUrl(UUID blobId) {
    requireActive(blobId);
    return StoragePresignedUrls.from(
        s3PresignService.presignDownload(StorageObjectKeys.blobPreview(blobId), null));
  }

  /** 后台维护用：回收残留 DELETING blob 的 S3 对象并条件删除其行，返回处理行数。 */
  public int sweepDeleting() {
    int swept = 0;
    for (UUID blobId : blobRepository.listDeletingIds(StorageBlobManager.MAX_SWEEP_BATCH)) {
      try {
        if (!registerDeletingObjects(blobId)) {
          continue;
        }
        deleteObjects(blobId);
        blobRepository.deleteDeleting(blobId);
        swept++;
      } catch (RuntimeException error) {
        log.warn(
            "storage blob sweep failed for blob {}: {}", blobId, error.getClass().getSimpleName());
      }
    }
    return swept;
  }

  private StorageBlob requireActive(UUID blobId) {
    StorageBlob blob = blobRepository.getById(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw DomainException.notFound("blob", "unknown blob: " + blobId);
    }
    return blob;
  }

  /**
   * 短事务复核零引用、删除该 blob 的派生关系并逐个释放派生图，同时把该 blob 的两个对象登记为耐久清理记录；只有提交成功才允许事务外删除对象，
   * 因此对象删除不会与将来的迟到写入形成无事实残留，也不需要在 S3 I/O 期间持有事务。
   */
  private boolean registerDeletingObjects(UUID blobId) {
    Boolean registered =
        transactionTemplate.execute(
            status -> {
              StorageBlob blob = blobRepository.getById(blobId);
              if (blob == null || blob.getRefCount() != 0L) {
                return false;
              }
              List<UUID> viewBlobIds = blobRepository.deleteImageModelViews(blobId);
              if (!viewBlobIds.isEmpty()) {
                lockBlobs(viewBlobIds);
                for (UUID viewBlobId : viewBlobIds) {
                  if (!releaseLocked(viewBlobId)) {
                    throw new IllegalStateException(
                        "image model view reference could not be released: " + viewBlobId);
                  }
                }
              }
              objectCleanupService.enqueueAfterDelay(
                  StorageObjectKeys.blobPreview(blobId), blobPreviewRetireDelay);
              objectCleanupService.enqueueAfterDelay(
                  StorageObjectKeys.blobOriginal(blobId), blobOriginalRetireDelay);
              return true;
            });
    return Boolean.TRUE.equals(registered);
  }

  private void deleteObjects(UUID blobId) {
    // 先删预览再删原始：预览是最外层产物，原始对象保留到最后，行删除永远最后执行。
    s3StorageService.deleteObjectIfExists(StorageObjectKeys.blobPreview(blobId));
    s3StorageService.deleteObjectIfExists(StorageObjectKeys.blobOriginal(blobId));
  }

  private static Duration requirePositiveDuration(Duration value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isZero() || value.isNegative()) {
      throw new IllegalArgumentException(name + " must be positive");
    }
    return value;
  }
}
