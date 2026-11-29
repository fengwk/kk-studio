package fun.fengwk.kkstudio.platform.storage.s3;

import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.configuration.S3StorageProperties;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;

/**
 * S3 存储服务.
 *
 * <p>固定单一 bucket 的对象读写：上传（可选预计算 SHA-256）、存在性/元数据 HEAD（含 checksum mode）、对象复制、带预算的读取与幂等删除。 所有 key
 * 都先经过 {@link S3ObjectKeyNormalizer} 规范化，缺少非负 Content-Length 的响应直接失败。
 *
 * @author fengwk
 */
public class S3StorageService {

  private final S3StorageProperties properties;
  private final S3Client s3Client;
  private final Duration writeTimeout;

  public S3StorageService(S3StorageProperties properties, S3Client s3Client) {
    this.properties = Objects.requireNonNull(properties, "properties must not be null");
    this.s3Client = Objects.requireNonNull(s3Client, "s3Client must not be null");
    this.writeTimeout = validateWriteTimeout(properties.getWriteTimeout());
  }

  /** 单次服务端 S3 写操作（PUT/COPY）硬超时；对象清理据此推导最晚写入边界。 */
  public Duration writeTimeout() {
    return writeTimeout;
  }

  /** 无预计算 checksum 的上传；不会要求 SDK 生成 SHA-256 trailer。 */
  public PutObjectResponse putObject(
      String key, InputStream content, long contentLength, String contentType) {
    return putObject(key, content, contentLength, contentType, null, null);
  }

  public PutObjectResponse putObject(
      String key,
      InputStream content,
      long contentLength,
      String contentType,
      String checksumSHA256) {
    return putObject(key, content, contentLength, contentType, checksumSHA256, null);
  }

  public PutObjectResponse putObject(
      String key,
      InputStream content,
      long contentLength,
      String contentType,
      String checksumSHA256,
      ReadDeadline deadline) {
    Objects.requireNonNull(content, "content must not be null");
    Assert.isTrue(contentLength >= 0L, "contentLength must be greater than or equal to 0");
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    Duration callTimeout = resolveCallTimeout("PUT", normalizedKey, deadline);
    PutObjectRequest.Builder builder =
        PutObjectRequest.builder()
            .bucket(properties.getBucket())
            .key(normalizedKey)
            .overrideConfiguration(
                AwsRequestOverrideConfiguration.builder().apiCallTimeout(callTimeout).build());
    if (checksumSHA256 != null) {
      byte[] digest;
      try {
        digest = Base64.getDecoder().decode(checksumSHA256);
      } catch (IllegalArgumentException error) {
        throw new IllegalArgumentException("checksumSHA256 must be a Base64 SHA-256 digest", error);
      }
      Assert.isTrue(
          digest.length == 32 && Base64.getEncoder().encodeToString(digest).equals(checksumSHA256),
          "checksumSHA256 must be a Base64 SHA-256 digest");
      builder.checksumSHA256(checksumSHA256);
    }
    if (StringUtils.hasText(contentType)) {
      builder.contentType(contentType);
    }
    return s3Client.putObject(builder.build(), RequestBody.fromInputStream(content, contentLength));
  }

  public boolean exists(String key) {
    return exists(key, null);
  }

  public boolean exists(String key, ReadDeadline deadline) {
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    Duration callTimeout = resolveCallTimeout("HEAD", normalizedKey, deadline);
    try {
      s3Client.headObject(
          HeadObjectRequest.builder()
              .bucket(properties.getBucket())
              .key(normalizedKey)
              .overrideConfiguration(
                  AwsRequestOverrideConfiguration.builder().apiCallTimeout(callTimeout).build())
              .build());
      return true;
    } catch (NoSuchKeyException e) {
      return false;
    } catch (AwsServiceException e) {
      if (e.statusCode() == 404) {
        return false;
      }
      throw e;
    }
  }

  public S3ObjectMetadata headObject(String key) {
    return headObject(key, null);
  }

  public S3ObjectMetadata headObject(String key, ReadDeadline deadline) {
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    Duration callTimeout = resolveCallTimeout("HEAD", normalizedKey, deadline);
    HeadObjectResponse response =
        s3Client.headObject(
            HeadObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(normalizedKey)
                .overrideConfiguration(
                    AwsRequestOverrideConfiguration.builder().apiCallTimeout(callTimeout).build())
                .build());
    Long contentLength = response.contentLength();
    Assert.isTrue(
        contentLength != null && contentLength >= 0L,
        "S3 HEAD response must report a non-negative content length for key: " + normalizedKey);
    return new S3ObjectMetadata(contentLength, response.contentType(), response.eTag());
  }

  public S3ObjectMetadata headObjectWithChecksum(String key) {
    return headObjectWithChecksum(key, null);
  }

  public S3ObjectMetadata headObjectWithChecksum(String key, ReadDeadline deadline) {
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    Duration callTimeout = resolveCallTimeout("HEAD", normalizedKey, deadline);
    HeadObjectResponse response =
        s3Client.headObject(
            HeadObjectRequest.builder()
                .bucket(properties.getBucket())
                .key(normalizedKey)
                .checksumMode(ChecksumMode.ENABLED)
                .overrideConfiguration(
                    AwsRequestOverrideConfiguration.builder().apiCallTimeout(callTimeout).build())
                .build());
    Long contentLength = response.contentLength();
    Assert.isTrue(
        contentLength != null && contentLength >= 0L,
        "S3 HEAD response must report a non-negative content length for key: " + normalizedKey);
    return new S3ObjectMetadata(
        contentLength, response.contentType(), response.eTag(), response.checksumSHA256());
  }

  public void copyObject(String sourceKey, String targetKey) {
    copyObject(sourceKey, targetKey, null);
  }

  public void copyObject(String sourceKey, String targetKey, ReadDeadline deadline) {
    String normalizedSource = S3ObjectKeyNormalizer.normalize(sourceKey);
    String normalizedTarget = S3ObjectKeyNormalizer.normalize(targetKey);
    Duration callTimeout = resolveCallTimeout("COPY", normalizedTarget, deadline);
    s3Client.copyObject(
        CopyObjectRequest.builder()
            .sourceBucket(properties.getBucket())
            .sourceKey(normalizedSource)
            .destinationBucket(properties.getBucket())
            .destinationKey(normalizedTarget)
            .overrideConfiguration(
                AwsRequestOverrideConfiguration.builder().apiCallTimeout(callTimeout).build())
            .build());
  }

  public S3ObjectStream readObject(String key) {
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    return readObject(
        GetObjectRequest.builder().bucket(properties.getBucket()).key(normalizedKey).build(),
        normalizedKey);
  }

  public S3ObjectStream readObject(String key, ReadDeadline deadline) {
    Objects.requireNonNull(deadline, "deadline must not be null");
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    Duration remaining = deadline.remaining();
    if (remaining.isZero()) {
      throw new StorageReadTimeoutException(
          "S3 GET deadline exceeded before request for key: " + normalizedKey);
    }
    // 同步 getObject 的 apiCallTimeout 只覆盖到响应头返回，因此这里只用于约束握手；
    // 响应体的绝对截止由读取边界的看门狗在到点时 abort 响应流。
    GetObjectRequest request =
        GetObjectRequest.builder()
            .bucket(properties.getBucket())
            .key(normalizedKey)
            .overrideConfiguration(
                AwsRequestOverrideConfiguration.builder().apiCallTimeout(remaining).build())
            .build();
    return readObject(request, normalizedKey);
  }

  private S3ObjectStream readObject(GetObjectRequest request, String normalizedKey) {
    ResponseInputStream<GetObjectResponse> response = s3Client.getObject(request);
    Long contentLength = response.response().contentLength();
    if (contentLength == null || contentLength < 0L) {
      response.abort();
      throw new IllegalArgumentException(
          "S3 GET response must report a non-negative content length for key: " + normalizedKey);
    }
    return new S3ObjectStream(
        response,
        new S3ObjectMetadata(
            contentLength, response.response().contentType(), response.response().eTag()));
  }

  /**
   * 读取对象的单个字节区间（HTTP Range）。
   *
   * <p>只接受显式 offset/length：调用方用归档索引定位目标条目的压缩数据，读取长度以索引为准，不读取整个对象。
   */
  public byte[] readObjectRange(String key, long offset, long length) {
    Assert.isTrue(offset >= 0L, "offset must be greater than or equal to 0");
    Assert.isTrue(length > 0L, "length must be greater than 0");
    Assert.isTrue(offset <= Long.MAX_VALUE - length, "range must not overflow");
    Assert.isTrue(length <= Integer.MAX_VALUE, "range length is too large");
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    GetObjectRequest request =
        GetObjectRequest.builder()
            .bucket(properties.getBucket())
            .key(normalizedKey)
            .range("bytes=" + offset + "-" + (offset + length - 1))
            .build();
    try (ResponseInputStream<GetObjectResponse> response = s3Client.getObject(request)) {
      byte[] data = response.readNBytes((int) length);
      Assert.isTrue(
          data.length == length, "S3 range response length mismatch for key: " + normalizedKey);
      return data;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read S3 object range: " + normalizedKey, e);
    }
  }

  public void deleteObject(String key) {
    String normalizedKey = S3ObjectKeyNormalizer.normalize(key);
    s3Client.deleteObject(
        DeleteObjectRequest.builder().bucket(properties.getBucket()).key(normalizedKey).build());
  }

  /**
   * 幂等删除：对象不存在（404）时静默成功，其它 S3 错误照常抛出。
   *
   * <p>新存储基础依赖该语义清理临时对象与两阶段删除的 blob 对象。
   */
  public void deleteObjectIfExists(String key) {
    try {
      deleteObject(key);
    } catch (NoSuchKeyException e) {
      // 对象已不存在，视为删除成功。
    } catch (AwsServiceException e) {
      if (e.statusCode() != 404) {
        throw e;
      }
    }
  }

  public byte[] download(String key) {
    try (S3ObjectStream object = readObject(key)) {
      return object.inputStream().readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read S3 object: " + key, e);
    }
  }

  public S3ObjectContent download(String key, long maxSizeBytes) {
    Assert.isTrue(maxSizeBytes >= 0L, "maxSizeBytes must be greater than or equal to 0");
    S3ObjectMetadata head = headObject(key);
    Assert.isTrue(head.contentLength() <= maxSizeBytes, "S3 object exceeds max input file size");
    try (S3ObjectStream object = readObject(key);
        ByteArrayOutputStream output =
            new ByteArrayOutputStream((int) Math.min(head.contentLength(), 8192L))) {
      byte[] buffer = new byte[8192];
      long total = 0L;
      int read;
      while ((read = object.inputStream().read(buffer)) != -1) {
        total += read;
        Assert.isTrue(total <= maxSizeBytes, "S3 object exceeds max input file size");
        output.write(buffer, 0, read);
      }
      return new S3ObjectContent(output.toByteArray(), object.metadata().contentType());
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read S3 object: " + key, e);
    }
  }

  private Duration resolveCallTimeout(
      String operation, String normalizedKey, ReadDeadline deadline) {
    if (deadline == null) {
      return writeTimeout;
    }
    Duration remaining = deadline.remaining();
    if (remaining.isZero()) {
      throw ApiCallTimeoutException.builder()
          .message(
              "S3 " + operation + " deadline exceeded before request for key: " + normalizedKey)
          .build();
    }
    return remaining.compareTo(writeTimeout) < 0 ? remaining : writeTimeout;
  }

  private static Duration validateWriteTimeout(Duration timeout) {
    Objects.requireNonNull(timeout, "writeTimeout must not be null");
    if (timeout.isZero() || timeout.isNegative()) {
      throw new IllegalArgumentException("writeTimeout must be positive");
    }
    long millis;
    try {
      millis = timeout.toMillis();
    } catch (ArithmeticException error) {
      throw new IllegalArgumentException("writeTimeout is too large", error);
    }
    if (millis <= 0L) {
      throw new IllegalArgumentException("writeTimeout must be at least 1 millisecond");
    }
    return timeout;
  }
}
