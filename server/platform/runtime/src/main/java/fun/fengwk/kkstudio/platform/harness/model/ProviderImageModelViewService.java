package fun.fengwk.kkstudio.platform.harness.model;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Creates and reuses the durable model-sized image blob for a source image and tier. */
@Component
public final class ProviderImageModelViewService {

  private static final String IMAGE_VIEW_NAME_PREFIX = "model-view-";
  private static final long MAX_UNSCALED_VIEWS = 10_000;

  private final StorageBlobContentService contentService;
  private final StorageBlobManager blobManager;
  private final StorageBlobRepository blobRepository;
  private final StorageUploadService uploadService;
  private final TransactionTemplate transactionTemplate;
  private final long maxBlobBytes;

  /** 无需缩放的结论没有持久行；源 Blob 不可变，缓存它可避免每次模型调用都重新下载整张图片。 */
  private final Cache<UnscaledKey, ModelView> unscaledViews =
      Caffeine.newBuilder().maximumSize(MAX_UNSCALED_VIEWS).build();

  public ProviderImageModelViewService(
      StorageBlobContentService contentService,
      StorageBlobManager blobManager,
      StorageBlobRepository blobRepository,
      StorageUploadService uploadService,
      PlatformTransactionManager transactionManager) {
    this.contentService = Objects.requireNonNull(contentService, "contentService");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.maxBlobBytes = ProviderInlineBlobReader.Limits.DEFAULT.maxBlobBytes();
  }

  /**
   * Returns a direct original view when no scaling is needed, otherwise persists a unique
   * model-view blob.
   */
  public ModelView resolve(
      Long sourceBlobId, String mediaType, long sizeBytes, ImageInputTier tier) {
    Objects.requireNonNull(sourceBlobId, "sourceBlobId");
    Objects.requireNonNull(mediaType, "mediaType");
    Objects.requireNonNull(tier, "tier");
    UnscaledKey key = new UnscaledKey(sourceBlobId, mediaType, sizeBytes, tier);
    ModelView unscaled = unscaledViews.getIfPresent(key);
    if (unscaled != null) {
      return unscaled;
    }
    if (!tier.isOriginal()) {
      StorageBlobRepository.ImageModelView stored =
          blobRepository.getImageModelView(sourceBlobId, tier);
      if (stored != null) {
        return storedView(stored);
      }
    }

    ProviderImageScaler.Scaled scaled =
        ProviderInlineBlobReader.withDownloadPermit(
            ProviderInlineBlobReader.DEFAULT_DOWNLOADS,
            () -> scaleSource(sourceBlobId, mediaType, sizeBytes, tier));
    if (!scaled.resized()) {
      ModelView view =
          new ModelView(
              sourceBlobId,
              mediaType,
              sizeBytes,
              scaled.originalWidth(),
              scaled.originalHeight(),
              scaled.width(),
              scaled.height(),
              false);
      unscaledViews.put(key, view);
      return view;
    }

    String filename = filename(sourceBlobId, tier, scaled.mediaType());
    StorageUploadService.StagedUpload staged =
        uploadService.stage(
            filename, scaled.mediaType(), new ByteArrayInputStream(scaled.bytes()), maxBlobBytes);
    try {
      return transactionTemplate.execute(
          status -> registerOrReuse(sourceBlobId, tier, scaled, staged));
    } catch (RuntimeException | Error failure) {
      try {
        uploadService.delete(staged.uploadId());
      } catch (RuntimeException | Error cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }

  private ProviderImageScaler.Scaled scaleSource(
      Long sourceBlobId, String mediaType, long sizeBytes, ImageInputTier tier) {
    StorageBlobContent content =
        contentService.readBlobContent(
            sourceBlobId, maxBlobBytes, ReadDeadline.after(Duration.ofSeconds(30)));
    if (!sourceBlobId.equals(content.getBlobId())
        || !mediaType.equals(content.getMediaType())
        || sizeBytes != content.getSizeBytes()
        || content.getBytes().length != sizeBytes) {
      throw new IllegalStateException("image source facts changed while creating a model view");
    }
    return ProviderImageScaler.scale(mediaType, content.getBytes(), tier, maxBlobBytes);
  }

  private ModelView registerOrReuse(
      Long sourceBlobId,
      ImageInputTier tier,
      ProviderImageScaler.Scaled scaled,
      StorageUploadService.StagedUpload staged) {
    StorageUploadService.ReadyUpload ready = uploadService.lockReady(staged.uploadId());
    if (!ready.blobId().equals(staged.blobId())) {
      throw new IllegalStateException("staged image model view changed its blob identity");
    }
    // 登记视图锁定原始行，随后的引用转移改动视图行。
    blobManager.lockBlobs(List.of(sourceBlobId, ready.blobId()));
    StorageBlobRepository.ImageModelView candidate =
        new StorageBlobRepository.ImageModelView(
            sourceBlobId,
            tier,
            ready.blobId(),
            scaled.originalWidth(),
            scaled.originalHeight(),
            scaled.width(),
            scaled.height());
    boolean inserted = blobRepository.insertImageModelView(candidate);
    if (inserted) {
      blobManager.retain(ready.blobId());
    }
    uploadService.delete(staged.uploadId());
    StorageBlobRepository.ImageModelView stored =
        inserted ? candidate : blobRepository.getImageModelView(sourceBlobId, tier);
    if (stored == null) {
      throw new IllegalStateException("image model view registration lost its durable row");
    }
    return storedView(stored);
  }

  private ModelView storedView(StorageBlobRepository.ImageModelView stored) {
    StorageBlob viewBlob = blobManager.getBlob(stored.viewBlobId());
    if (viewBlob == null || viewBlob.getState() != StorageBlobState.ACTIVE) {
      throw new IllegalStateException("durable image model view references a non-active blob");
    }
    return new ModelView(
        stored.viewBlobId(),
        viewBlob.getMediaType(),
        viewBlob.getSizeBytes(),
        stored.originalWidth(),
        stored.originalHeight(),
        stored.displayWidth(),
        stored.displayHeight(),
        true);
  }

  private static String filename(Long sourceBlobId, ImageInputTier tier, String mediaType) {
    String extension = "image/jpeg".equals(mediaType) ? ".jpg" : ".png";
    return IMAGE_VIEW_NAME_PREFIX + sourceBlobId + "-" + tier.wireName() + extension;
  }

  private record UnscaledKey(
      Long sourceBlobId, String mediaType, long sizeBytes, ImageInputTier tier) {}

  public record ModelView(
      Long blobId,
      String mediaType,
      long sizeBytes,
      int originalWidth,
      int originalHeight,
      int displayWidth,
      int displayHeight,
      boolean resized) {}
}
