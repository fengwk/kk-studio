package fun.fengwk.kkstudio.platform.storage.service;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadInterruptedException;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.media.DeadlineBoundedBlobStream;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 最小的 Blob 内容读取边界服务。
 *
 * <p>短事务 retain 权威 blob 并取得元数据；事务外通过有时限的流从 S3 读取原始对象；关闭流后在独立短事务中 release。 任何 S3 / 网络 IO 均不在 DB
 * 事务中发生。
 *
 * @author fengwk
 */
public class StorageBlobContentService {

  private final StorageBlobManager blobManager;
  private final S3StorageService s3StorageService;
  private final PlatformTransactionManager transactionManager;

  public StorageBlobContentService(
      StorageBlobManager blobManager,
      S3StorageService s3StorageService,
      PlatformTransactionManager transactionManager) {
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.s3StorageService = Objects.requireNonNull(s3StorageService, "s3StorageService");
    this.transactionManager = Objects.requireNonNull(transactionManager, "transactionManager");
  }

  /**
   * 安全读取 ACTIVE blob 的原始内容与权威元数据。
   *
   * @param blobId 目标 blob ID
   * @param maxSizeBytes 最大允许读取字节数，必须为正数
   * @param deadline 覆盖 S3 握手与响应体消费的总预算
   * @return 权威 blob 内容与元数据
   * @throws DomainException 当 blob 不存在或已非 ACTIVE 时抛出
   * @throws IllegalArgumentException 当上限不为正数或 blob 大小超限时抛出
   * @throws StorageReadTimeoutException 读取超过截止时间
   * @throws StorageReadInterruptedException 读取被取消
   */
  public StorageBlobContent readBlobContent(Long blobId, long maxSizeBytes, ReadDeadline deadline) {
    if (maxSizeBytes <= 0) {
      throw new IllegalArgumentException("maxSizeBytes must be positive");
    }
    return withRetainedBlobStream(
        blobId,
        deadline,
        blob -> {
          if (blob.getSizeBytes() > maxSizeBytes) {
            throw new IllegalArgumentException(
                "blob size "
                    + blob.getSizeBytes()
                    + " bytes exceeds maximum allowed "
                    + maxSizeBytes
                    + " bytes");
          }
        },
        (blob, stream) ->
            new StorageBlobContent(
                blobId,
                readBoundedBytes(blobId, stream, maxSizeBytes),
                blob.getMediaType(),
                blob.getSizeBytes()));
  }

  private static byte[] readBoundedBytes(
      Long blobId, DeadlineBoundedBlobStream stream, long maxSizeBytes) {
    if (stream.contentLength() > maxSizeBytes) {
      throw new IllegalArgumentException("S3 object exceeds max input file size");
    }
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    byte[] buffer = new byte[(int) Math.min(maxSizeBytes, 8192)];
    long remaining = maxSizeBytes;
    try {
      while (remaining > 0) {
        int read = stream.read(buffer, 0, (int) Math.min(remaining, buffer.length));
        if (read == -1) {
          return output.toByteArray();
        }
        output.write(buffer, 0, read);
        remaining -= read;
      }
      // 恰好达到上限时仅探测 EOF，超限字节不写入缓冲区。
      if (stream.read() != -1) {
        throw new IllegalArgumentException("S3 object exceeds max input file size");
      }
      return output.toByteArray();
    } catch (IOException error) {
      throw new UncheckedIOException("Failed to read blob: " + blobId, error);
    }
  }

  /**
   * 在短事务 retain/release 之间提供原始对象流；consumer 在事务外执行，流不能逃逸回调。
   *
   * <p>{@code deadline} 由调用方在读取请求入口冻结，覆盖 S3 握手与响应体消费的总预算；到点或读取线程被中断时中止连接并抛出可区分的失败，不排空剩余响应体。
   *
   * @throws StorageReadTimeoutException 读取超过截止时间
   * @throws StorageReadInterruptedException 读取被取消
   */
  public <T> T withBlobStream(
      Long blobId, ReadDeadline deadline, Function<InputStream, T> consumer) {
    Objects.requireNonNull(consumer, "consumer");
    return withRetainedBlobStream(
        blobId, deadline, blob -> {}, (blob, stream) -> consumer.apply(stream));
  }

  private <T> T withRetainedBlobStream(
      Long blobId,
      ReadDeadline deadline,
      Consumer<StorageBlob> validate,
      BiFunction<StorageBlob, DeadlineBoundedBlobStream, T> consume) {
    Objects.requireNonNull(blobId, "blobId");
    Objects.requireNonNull(deadline, "deadline");
    StorageBlob blob = newTransactionTemplate().execute(status -> blobManager.retain(blobId));
    if (blob == null) {
      throw new IllegalStateException("blob retain returned null for " + blobId);
    }
    Throwable readError = null;
    try {
      validate.accept(blob);
      try (DeadlineBoundedBlobStream stream =
          DeadlineBoundedBlobStream.open(
              s3StorageService, StorageObjectKeys.blobOriginal(blobId), deadline)) {
        return consume.apply(blob, stream);
      }
    } catch (RuntimeException | Error e) {
      readError = e;
      throw e;
    } finally {
      // 读取取消不能打断归还引用所需的连接借用；清理结束后仍把中断交还调用方。
      boolean interrupted = Thread.interrupted();
      try {
        newTransactionTemplate()
            .execute(
                status -> {
                  if (!blobManager.release(blobId)) {
                    throw new IllegalStateException("blob release returned false for " + blobId);
                  }
                  return null;
                });
      } catch (RuntimeException | Error releaseError) {
        if (readError != null) {
          readError.addSuppressed(releaseError);
        } else {
          throw releaseError;
        }
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  private TransactionTemplate newTransactionTemplate() {
    TransactionTemplate template = new TransactionTemplate(transactionManager);
    template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return template;
  }
}
