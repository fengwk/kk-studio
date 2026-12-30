package fun.fengwk.kkstudio.platform.harness.model;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;

import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Provider attempt 内联 Resource 的 Blob 内容读取：通过 {@link StorageBlobContentService} 有界读取原始字节并生成
 * attempt-only {@code data:<mime>;base64,...} 字符串；图片可按 {@link ImageInputTier} 在读取后立即缩小。
 *
 * <p>职责只有三件事：
 *
 * <ol>
 *   <li>有界读取：单文件字节上限、data URI 字符上限与调用方给定的上限都在读取前校验，读取后再次校验权威 blobId/MIME/元数据大小与
 *       实际字节长度，任何不一致都显式失败（绝不回退成截断内容）；
 *   <li>并发闸门：同一时刻最多 {@link Limits#maxConcurrentDownloads()} 个下载，缓存命中不占用闸门，等待被中断时保留中断标志并失败，
 *       失败路径释放许可；
 *   <li>缓存：以不可变 Blob 事实（{@code blobId + mime + size}）为 key 缓存 data URI，让重复出现的同一 Resource 与并发 miss
 *       合并为一次读取；超过单条目记账上限的大对象不进入缓存。
 * </ol>
 *
 * <p>本类不判断 ACTIVE 状态、不判断模态与 Provider 能力，也不产生任何 URL：状态与能力判定在每次 attempt 的 {@link
 * ProviderResourceMaterializer} 中完成，本类只负责已确认可读的 Blob。缓存条目是源数据的纯函数（同一 key 必有同一值），因此不需要失效通知，只受
 * 权重上限约束。
 */
final class ProviderInlineBlobReader {

  private static final String DATA_URI_PREFIX = "data:";
  private static final String DATA_URI_SUFFIX = ";base64,";

  /** data URI header 内的 MIME：只接受规范小写 type/subtype，无参数、无控制字符，避免拼出非法或可注入的 URI。 */
  private static final Pattern SAFE_MEDIA_TYPE =
      Pattern.compile("[a-z0-9!#$&^_.+-]{1,127}/[a-z0-9!#$&^_.+-]{1,127}");

  /** 单条缓存记录的保守记账开销：record key、String 对象头、base64 编码中间量与哈希表槽位。 */
  private static final long ENTRY_WEIGHT_OVERHEAD_BYTES = 256L;

  static final Semaphore DEFAULT_DOWNLOADS = new Semaphore(Limits.DEFAULT.maxConcurrentDownloads());

  private final StorageBlobContentService contentService;
  private final Limits limits;
  private final AsyncCache<BlobKey, ReadResult> cache;
  private final Semaphore downloads;

  /** 测试注入入口：limits 与 ticker 决定上限、缓存预算与过期时间，便于确定性验证边界。 */
  ProviderInlineBlobReader(StorageBlobContentService contentService, Limits limits, Ticker ticker) {
    this.contentService = Objects.requireNonNull(contentService, "contentService");
    this.limits = Objects.requireNonNull(limits, "limits");
    Objects.requireNonNull(ticker, "ticker");
    this.cache =
        Caffeine.newBuilder()
            .maximumWeight(limits.maxCacheWeightBytes())
            .weigher((BlobKey key, ReadResult result) -> result.weight())
            .ticker(ticker)
            .buildAsync();
    this.downloads =
        Limits.DEFAULT.equals(limits)
            ? DEFAULT_DOWNLOADS
            : new Semaphore(limits.maxConcurrentDownloads());
  }

  /**
   * 读取 blob 原始内容并生成内联 data URI（不做任何转换）。
   *
   * @param blobId 目标 blob（调用方已确认 ACTIVE）
   * @param mediaType 权威 MIME
   * @param sizeBytes 权威字节数
   * @param maxDataUriChars 本次允许生成的 data URI 字符上限，必须为正
   * @throws IllegalArgumentException 上限非正、MIME 或大小非法、声明大小超出上限时抛出
   * @throws IllegalStateException 权威内容与声明事实不一致、或读取被中断时抛出
   */
  String readDataUri(Long blobId, String mediaType, long sizeBytes, long maxDataUriChars) {
    Objects.requireNonNull(blobId, "blobId");
    long exactChars = requireInlineSize(mediaType, sizeBytes, maxDataUriChars);
    BlobKey key = new BlobKey(blobId, mediaType, sizeBytes);
    if (accountedWeight(exactChars) > limits.maxCacheEntryWeightBytes()) {
      // 大对象不进入缓存，避免单条目挤占缓存预算；仍走同一并发闸门与同一套校验。
      return load(key);
    }
    CompletableFuture<ReadResult> existing = cache.getIfPresent(key);
    if (existing != null) {
      return awaitRead(existing);
    }
    // 只在 Caffeine 的原子操作中登记 future；获胜调用方在锁外同步读取，取消仍作用于读取线程。
    CompletableFuture<ReadResult> pending = new CompletableFuture<>();
    existing = cache.asMap().putIfAbsent(key, pending);
    if (existing != null) {
      return awaitRead(existing);
    }
    try {
      String result = load(key);
      pending.complete(new ReadResult(result, null));
      return result;
    } catch (RuntimeException | Error failure) {
      cache.asMap().remove(key, pending);
      // 失败只交给本次读者，不保留条目，也不让 Caffeine 把预期取消记录为加载异常。
      pending.complete(new ReadResult(null, failure));
      throw failure;
    }
  }

  /** 已在下载闸门内取得并核实 Blob 身份的字节，编码后可回填现有的有界缓存。 */
  String encodeLoadedDataUri(
      Long blobId, String mediaType, long sizeBytes, long maxDataUriChars, byte[] bytes) {
    Objects.requireNonNull(blobId, "blobId");
    long exactChars = requireInlineSize(mediaType, sizeBytes, maxDataUriChars);
    if (bytes.length != sizeBytes) {
      throw new IllegalStateException("blob content length mismatch for " + blobId);
    }
    String result = encode(mediaType, bytes);
    if (accountedWeight(exactChars) <= limits.maxCacheEntryWeightBytes()) {
      // 持有许可时不等待已有的并发加载（加载者可能正等待同一个闸门）。
      cache
          .asMap()
          .putIfAbsent(
              new BlobKey(blobId, mediaType, sizeBytes),
              CompletableFuture.completedFuture(new ReadResult(result, null)));
    }
    return result;
  }

  private long requireInlineSize(String mediaType, long sizeBytes, long maxDataUriChars) {
    if (maxDataUriChars <= 0L) {
      throw new IllegalArgumentException("maxDataUriChars must be positive");
    }
    long exactChars = inlineChars(mediaType, sizeBytes);
    if (exactChars > maxDataUriChars) {
      throw new IllegalArgumentException(
          "inline data URI requires "
              + exactChars
              + " characters but only "
              + maxDataUriChars
              + " are allowed");
    }
    return exactChars;
  }

  long inlineChars(String mediaType, long sizeBytes) {
    String safeMediaType = requireSafeMediaType(mediaType);
    if (sizeBytes < 0L || sizeBytes > limits.maxBlobBytes()) {
      throw new IllegalArgumentException(
          "blob size "
              + sizeBytes
              + " bytes is outside the allowed inline range 0.."
              + limits.maxBlobBytes()
              + " bytes");
    }
    return estimatedDataUriChars(safeMediaType, sizeBytes);
  }

  /** 测试观测点：立即执行 Caffeine 的挂起维护，让权重淘汰结果可观测。 */
  void cleanUp() {
    cache.synchronous().cleanUp();
  }

  private String load(BlobKey key) {
    return withDownloadPermit(
        downloads,
        () -> {
          StorageBlobContent content =
              contentService.readBlobContent(
                  key.blobId(), limits.maxBlobBytes(), ReadDeadline.after(Duration.ofSeconds(30)));
          return encode(key.mediaType(), requireAuthoritativeBytes(key, content));
        });
  }

  private static String encode(String mediaType, byte[] bytes) {
    return DATA_URI_PREFIX
        + mediaType
        + DATA_URI_SUFFIX
        + Base64.getEncoder().encodeToString(bytes);
  }

  static <T> T withDownloadPermit(Semaphore downloads, Supplier<T> read) {
    try {
      downloads.acquire();
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while waiting for an inline blob read permit", error);
    }
    try {
      return read.get();
    } finally {
      downloads.release();
    }
  }

  private static String awaitRead(CompletableFuture<ReadResult> pending) {
    try {
      return pending.get().dataUriOrThrow();
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while waiting for an in-flight blob read", error);
    } catch (ExecutionException error) {
      throw new IllegalStateException("inline blob read failed", error.getCause());
    }
  }

  private record ReadResult(String dataUri, Throwable failure) {
    int weight() {
      return dataUri == null
          ? 0
          : (int) Math.min(Integer.MAX_VALUE, accountedWeight(dataUri.length()));
    }

    String dataUriOrThrow() {
      if (failure instanceof RuntimeException error) {
        throw error;
      }
      if (failure instanceof Error error) {
        throw error;
      }
      return dataUri;
    }
  }

  /** 校验权威内容与声明事实一致后返回原始字节；错误信息只包含 blobId 与大小，绝不回显内容。 */
  private static byte[] requireAuthoritativeBytes(BlobKey key, StorageBlobContent content) {
    if (!key.blobId().equals(content.getBlobId())) {
      throw new IllegalStateException("blob content identity mismatch for " + key.blobId());
    }
    if (content.getSizeBytes() != key.sizeBytes()) {
      throw new IllegalStateException(
          "blob metadata size mismatch for "
              + key.blobId()
              + ": expected "
              + key.sizeBytes()
              + " bytes but storage reports "
              + content.getSizeBytes());
    }
    if (!key.mediaType().equals(content.getMediaType())) {
      throw new IllegalStateException("blob media type mismatch for " + key.blobId());
    }
    byte[] bytes = content.getBytes();
    if (bytes.length != key.sizeBytes()) {
      throw new IllegalStateException(
          "blob content length mismatch for "
              + key.blobId()
              + ": expected "
              + key.sizeBytes()
              + " bytes but read "
              + bytes.length);
    }
    return bytes;
  }

  private static String requireSafeMediaType(String mediaType) {
    if (mediaType == null || !SAFE_MEDIA_TYPE.matcher(mediaType).matches()) {
      throw new IllegalArgumentException(
          "mediaType must be a canonical lowercase type/subtype without parameters");
    }
    return mediaType;
  }

  /** data URI 字符数：header 与 base64（每 3 字节 4 字符）之和，与 {@link Base64} 实际输出严格一致。 */
  static long estimatedDataUriChars(String mediaType, long sizeBytes) {
    if (sizeBytes < 0) {
      throw new IllegalArgumentException("inline blob size must not be negative");
    }
    long payloadChars = Math.multiplyExact(4L, Math.addExact(sizeBytes, 2L) / 3L);
    return Math.addExact(
        DATA_URI_PREFIX.length() + mediaType.length() + DATA_URI_SUFFIX.length(), payloadChars);
  }

  private static long accountedWeight(long valueChars) {
    return 2L * valueChars + ENTRY_WEIGHT_OVERHEAD_BYTES;
  }

  /** 不可变 Blob 事实：Long + MIME + 大小，任一变化都对应新的 key。 */
  private record BlobKey(Long blobId, String mediaType, long sizeBytes) {}

  /** 原图与实际提供给模型的显示尺寸，以及是否缩小。 */
  record ImageDimensions(
      int originalWidth,
      int originalHeight,
      int displayWidth,
      int displayHeight,
      boolean resized) {}

  /**
   * 可注入上限：默认值只是应用安全闸门，不代表任何 Provider 能力或供应商限制。
   *
   * @param maxBlobBytes 单文件原始字节上限，同时作为 {@link StorageBlobContentService} 的读取上限
   * @param maxCacheEntryWeightBytes 单条目记账上限，超过则不缓存
   * @param maxCacheWeightBytes 缓存总记账上限
   * @param maxConcurrentDownloads 同时在途的下载数（含不缓存的读取）
   */
  record Limits(
      long maxBlobBytes,
      long maxCacheEntryWeightBytes,
      long maxCacheWeightBytes,
      int maxConcurrentDownloads) {

    /** 单文件 100 MiB、单条目 8 MiB、总缓存 100 MiB、并发下载 2。 */
    static final Limits DEFAULT =
        new Limits(100L * 1024L * 1024L, 8L * 1024L * 1024L, 100L * 1024L * 1024L, 2);

    Limits {
      if (maxBlobBytes <= 0L) {
        throw new IllegalArgumentException("maxBlobBytes must be positive");
      }
      if (maxCacheEntryWeightBytes <= 0L) {
        throw new IllegalArgumentException("maxCacheEntryWeightBytes must be positive");
      }
      if (maxCacheWeightBytes <= 0L) {
        throw new IllegalArgumentException("maxCacheWeightBytes must be positive");
      }
      if (maxConcurrentDownloads <= 0) {
        throw new IllegalArgumentException("maxConcurrentDownloads must be positive");
      }
    }
  }
}
