package fun.fengwk.kkstudio.platform.storage.media;

import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.StorageMediaTypes;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectMetadata;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.DeadlineBoundedBlobStream;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobPreviewService;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 基于 ffmpeg 的 Blob webp 预览生成器：{@code blobs/{blobId}/preview.webp} 只由本服务写入，已存在时幂等跳过。 */
public class FfmpegStorageBlobPreviewService implements StorageBlobPreviewService {

  private static final long MAX_PREVIEW_INPUT = 512L * 1024 * 1024;

  private final StorageMediaProperties properties;
  private final SystemSettingsSnapshot snapshot;
  private final S3StorageService storageService;
  private final MediaProcessRunner processRunner = new MediaProcessRunner();

  public FfmpegStorageBlobPreviewService(
      StorageMediaProperties properties,
      SystemSettingsSnapshot snapshot,
      S3StorageService storageService) {
    this.properties = Objects.requireNonNull(properties, "properties");
    requirePositiveOperationTimeout(properties.getOperationTimeout());
    this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    this.storageService = Objects.requireNonNull(storageService, "storageService");
  }

  /**
   * 在给定整体截止时间内确保 blob 存在预览对象（IMAGE/VIDEO 才生成；其它媒体类型直接跳过）。
   *
   * @return 是否需要生成（true = 已生成；false = 已存在或非图片/视频）
   */
  @Override
  public boolean ensurePreview(UUID blobId, String mediaType, ReadDeadline deadline) {
    Objects.requireNonNull(blobId, "blobId");
    Objects.requireNonNull(deadline, "deadline");
    if (!StorageMediaTypes.isPreviewable(mediaType)) {
      return false;
    }
    ReadDeadline effectiveDeadline =
        ReadDeadline.earlierOf(deadline, ReadDeadline.after(properties.getOperationTimeout()));
    String previewKey = StorageObjectKeys.blobPreview(blobId);
    if (storageService.exists(previewKey, effectiveDeadline)) {
      return false;
    }
    String originalKey = StorageObjectKeys.blobOriginal(blobId);
    S3ObjectMetadata originalHead = storageService.headObject(originalKey, effectiveDeadline);
    try (DeadlineBoundedBlobStream object =
        DeadlineBoundedBlobStream.open(storageService, originalKey, effectiveDeadline)) {
      if (object.contentLength() != originalHead.contentLength()) {
        throw new IllegalArgumentException("S3 GET metadata size does not match HEAD");
      }
      if (originalHead.contentLength() <= 0L || originalHead.contentLength() > MAX_PREVIEW_INPUT) {
        throw new IllegalArgumentException("preview input size is outside the supported range");
      }
      Files.createDirectories(properties.getTempDir());
      Path workDir = Files.createTempDirectory(properties.getTempDir(), "canvas-preview-");
      try {
        Path original = workDir.resolve("original");
        MediaScratchFiles.copyBounded(object, original, MAX_PREVIEW_INPUT);
        Path preview = renderPreview(original, workDir, effectiveDeadline);
        try (InputStream previewContent = Files.newInputStream(preview)) {
          storageService.putObject(
              previewKey,
              previewContent,
              Files.size(preview),
              "image/webp",
              null,
              effectiveDeadline);
        }
        return true;
      } finally {
        MediaScratchFiles.deleteRecursively(workDir);
      }
    } catch (IOException error) {
      throw new UncheckedIOException("failed to generate blob preview", error);
    }
  }

  private Path renderPreview(Path original, Path workDir, ReadDeadline deadline) {
    Duration remaining = deadline.remaining();
    if (remaining.toMillis() <= 0L) {
      throw new StorageReadTimeoutException("blob preview deadline exceeded before ffmpeg");
    }
    Duration configured = Duration.ofMillis(storageMedia().canvasMediaProcessTimeoutMillis());
    Duration processTimeout = remaining.compareTo(configured) < 0 ? remaining : configured;
    Path preview = workDir.resolve("preview.webp");
    Path stdout = workDir.resolve("ffmpeg.out");
    Path stderr = workDir.resolve("ffmpeg.err");
    List<String> command = new ArrayList<>();
    command.add(properties.getFfmpegBinary());
    command.addAll(List.of("-v", "error", "-nostdin", "-y", "-i", original.toString()));
    command.addAll(
        List.of(
            "-vf",
            "scale="
                + storageMedia().thumbnailMaxDimension()
                + ":"
                + storageMedia().thumbnailMaxDimension()
                + ":force_original_aspect_ratio=decrease",
            "-frames:v",
            "1",
            "-c:v",
            "libwebp",
            "-quality",
            Integer.toString(storageMedia().thumbnailQuality()),
            "-an"));
    command.add(preview.toString());
    processRunner.run(command, stdout, stderr, processTimeout);
    if (!MediaScratchFiles.isNonEmptyFile(preview)) {
      throw new IllegalArgumentException("ffmpeg did not create preview.webp");
    }
    return preview;
  }

  private SystemSettings.StorageMedia storageMedia() {
    return snapshot.get().storageMedia();
  }

  private static void requirePositiveOperationTimeout(Duration timeout) {
    Objects.requireNonNull(timeout, "operationTimeout");
    if (timeout.isZero() || timeout.isNegative()) {
      throw new IllegalArgumentException("operationTimeout must be positive");
    }
    long millis;
    try {
      millis = timeout.toMillis();
      timeout.toNanos();
    } catch (ArithmeticException error) {
      throw new IllegalArgumentException("operationTimeout is too large", error);
    }
    if (millis <= 0L) {
      throw new IllegalArgumentException("operationTimeout must be at least 1 millisecond");
    }
  }
}
