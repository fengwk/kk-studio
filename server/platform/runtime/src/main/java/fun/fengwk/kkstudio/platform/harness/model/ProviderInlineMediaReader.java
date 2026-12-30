package fun.fengwk.kkstudio.platform.harness.model;

import com.github.benmanes.caffeine.cache.Ticker;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAudioBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDocumentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResourceBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderVideoBlock;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Provider attempt 内联媒体的读取与记账：把已判定可送达的 Resource 读成 attempt-only 媒体块，并让同一次 attempt 的所有 data URI
 * 共用一份字符预算。
 *
 * <p>本类不判断模态、位置能力与 ACTIVE 状态，这些判定由 {@link ProviderResourceMaterializer} 在调用前完成；这里只做单文件大小与 request
 * 预算校验、有界读取（{@link ProviderInlineBlobReader}）与块构造。预算按 attempt 记账：重复与嵌套引用同样计入，attempt 结束后不残留。
 */
final class ProviderInlineMediaReader {

  private final ProviderInlineBlobReader blobReader;
  private final ProviderImageModelViewService imageModelViewService;
  private final Supplier<ImageInputTier> defaultImageTier;

  ProviderInlineMediaReader(
      StorageBlobContentService blobContentService,
      Supplier<ImageInputTier> defaultImageTier,
      ProviderImageModelViewService imageModelViewService,
      ProviderInlineBlobReader.Limits limits,
      Ticker ticker) {
    this.blobReader = new ProviderInlineBlobReader(blobContentService, limits, ticker);
    this.defaultImageTier = Objects.requireNonNull(defaultImageTier, "defaultImageTier");
    this.imageModelViewService =
        Objects.requireNonNull(imageModelViewService, "imageModelViewService");
  }

  /** 一次 attempt 的独立字符预算。 */
  Budget newBudget(long maxChars) {
    return new Budget(maxChars);
  }

  /**
   * 仅在 model 模态与协议位置能力同时支持时才读取内容并构造媒体块。
   *
   * <p>调用方已完成位置能力判定；本方法只做单文件大小与 request 预算校验、有界读取与块构造。
   */
  ProviderContentBlock mediaBlock(
      ProviderResourceBlock resource,
      StorageBlob blob,
      ModelInputModality modality,
      Budget budget) {
    if (modality == ModelInputModality.IMAGE) {
      return image(resource, blob, budget).block();
    }
    long required = blobReader.inlineChars(blob.getMediaType(), blob.getSizeBytes());
    // 先按完整 Base64 长度记账再读取；读取器校验实际长度，任一失败都会终止整个 attempt 物化。
    budget.reserve(required);
    String source =
        blobReader.readDataUri(blob.getId(), blob.getMediaType(), blob.getSizeBytes(), required);
    return switch (modality) {
      case AUDIO -> new ProviderAudioBlock(blob.getMediaType(), source);
      case VIDEO -> new ProviderVideoBlock(blob.getMediaType(), source);
      case DOCUMENT -> new ProviderDocumentBlock(blob.getMediaType(), source);
      case TEXT, IMAGE -> null;
    };
  }

  /** 图片按冻结档位取得模型视图；已知大小先检查预算，冷缩放按实际产物记账。 */
  Projection image(ProviderResourceBlock resource, StorageBlob blob, Budget budget) {
    if (resource.displayWidth() != null) {
      long required = blobReader.inlineChars(blob.getMediaType(), blob.getSizeBytes());
      budget.reserve(required);
      String source =
          blobReader.readDataUri(blob.getId(), blob.getMediaType(), blob.getSizeBytes(), required);
      return new Projection(
          new ProviderImageBlock(blob.getMediaType(), source),
          new ProviderInlineBlobReader.ImageDimensions(
              resource.originalWidth(),
              resource.originalHeight(),
              resource.displayWidth(),
              resource.displayHeight(),
              !resource.originalWidth().equals(resource.displayWidth())
                  || !resource.originalHeight().equals(resource.displayHeight())));
    }
    // 未指定图片档位的媒体按系统设置的默认档位；显式档位保持冻结值。
    ImageInputTier tier =
        resource.imageTier() == null ? defaultImageTier.get() : resource.imageTier();
    if (tier.isOriginal()) {
      budget.check(blobReader.inlineChars(blob.getMediaType(), blob.getSizeBytes()));
    } else {
      // 缩放结果只能是非空 PNG/JPEG；未知是否缩放时只排除连最小输出都容不下的预算。
      long originalMinimum =
          ProviderInlineBlobReader.estimatedDataUriChars(
              blob.getMediaType(), Math.min(blob.getSizeBytes(), 1));
      long scaledMinimum = ProviderInlineBlobReader.estimatedDataUriChars("image/png", 1);
      budget.check(Math.min(originalMinimum, scaledMinimum));
    }
    ProviderImageModelViewService.ResolvedView resolved =
        imageModelViewService.resolveForInline(
            blob.getId(), blob.getMediaType(), blob.getSizeBytes(), tier, blobReader, budget);
    ProviderImageModelViewService.ModelView view = resolved.view();
    long required = blobReader.inlineChars(view.mediaType(), view.sizeBytes());
    budget.reserve(required);
    String source = resolved.dataUri();
    if (source == null) {
      source = blobReader.readDataUri(view.blobId(), view.mediaType(), view.sizeBytes(), required);
    }
    return new Projection(
        new ProviderImageBlock(view.mediaType(), source),
        new ProviderInlineBlobReader.ImageDimensions(
            view.originalWidth(),
            view.originalHeight(),
            view.displayWidth(),
            view.displayHeight(),
            view.resized()));
  }

  /** 单次 attempt 的内联字符预算：重复与嵌套引用同样计入，attempt 结束后不残留。 */
  static final class Budget {

    private final long maxChars;
    private long usedChars;

    private Budget(long maxChars) {
      this.maxChars = maxChars;
    }

    private void reserve(long chars) {
      check(chars);
      usedChars += chars;
    }

    void check(long chars) {
      if (chars > maxChars - usedChars) {
        throw new IllegalArgumentException(
            "request inline data URI payload must not exceed "
                + maxChars
                + " characters; requires at least "
                + chars
                + " more characters");
      }
    }
  }

  /** 已内联的图片与其权威缩放尺寸（用于模型可读标签）。 */
  record Projection(
      ProviderImageBlock block, ProviderInlineBlobReader.ImageDimensions dimensions) {}
}
