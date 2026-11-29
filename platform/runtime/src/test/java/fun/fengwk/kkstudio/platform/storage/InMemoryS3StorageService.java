package fun.fengwk.kkstudio.platform.storage;

import static org.mockito.Mockito.mock;

import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import fun.fengwk.kkstudio.platform.storage.configuration.S3StorageProperties;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectContent;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectMetadata;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectStream;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 测试用内存 S3 实现：对象按 key 存字节与 content type，HEAD（含 checksum mode）如实报告存储内容的大小与 SHA-256， 使 complete
 * 的校验路径与真实对象存储行为一致。
 *
 * @author fengwk
 */
public class InMemoryS3StorageService extends S3StorageService {

  public InMemoryS3StorageService() {
    // 所有受测方法都被本假件覆盖；超类只要求有效的部署连接与客户端引用。
    super(new S3StorageProperties(), mock(S3Client.class));
  }

  private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
  private final Map<String, String> contentTypes = new ConcurrentHashMap<>();
  private final Map<String, String> putChecksums = new ConcurrentHashMap<>();
  private final List<NetworkCall> networkCalls = new CopyOnWriteArrayList<>();
  private final Map<String, RuntimeException> deleteFailures = new ConcurrentHashMap<>();
  private volatile Consumer<NetworkCall> networkCallObserver = ignored -> {};
  private volatile Runnable copyInFlightHook = () -> {};

  /** 清空全部对象（每个测试前调用）。 */
  public void clear() {
    objects.clear();
    contentTypes.clear();
    putChecksums.clear();
    networkCalls.clear();
    deleteFailures.clear();
    networkCallObserver = ignored -> {};
    copyInFlightHook = () -> {};
  }

  public void clearNetworkCalls() {
    networkCalls.clear();
  }

  public boolean hasObject(String key) {
    return objects.containsKey(key);
  }

  /** 当前全部对象 key 的快照：供「引用转移不复制字节」等断言逐对象比对。 */
  public Set<String> keys() {
    return Set.copyOf(objects.keySet());
  }

  /** 当前对象总数（回滚清理与泄漏断言用）。 */
  public int objectCount() {
    return objects.size();
  }

  public byte[] objectBytes(String key) {
    byte[] bytes = objects.get(key);
    return bytes == null ? null : bytes.clone();
  }

  public String putChecksumSHA256(String key) {
    return putChecksums.get(key);
  }

  public List<NetworkCall> networkCalls() {
    return List.copyOf(networkCalls);
  }

  public void failNextDelete(String key, RuntimeException error) {
    deleteFailures.put(key, error);
  }

  public void setNetworkCallObserver(Consumer<NetworkCall> networkCallObserver) {
    this.networkCallObserver = networkCallObserver;
  }

  /**
   * 在「服务端 COPY 已读取源对象、目标尚未写入」的飞行中窗口插入钩子（F01 会话终止复现专用）。
   *
   * <p>真实 S3 的 COPY 受理后源对象即使被删除也仍会完成写入；本钩子保留同样的飞行中语义， 使测试可以在写窗口内终止写者会话而不改变被复制的字节。
   */
  public void setCopyInFlightHook(Runnable hook) {
    this.copyInFlightHook = hook == null ? () -> {} : hook;
  }

  /** 模拟浏览器直传：直接写入 uploads/{uploadId}/original 对象。 */
  public void putDirect(String key, byte[] content, String contentType) {
    objects.put(key, content.clone());
    contentTypes.put(key, contentType);
  }

  @Override
  public PutObjectResponse putObject(
      String key,
      InputStream content,
      long contentLength,
      String contentType,
      String checksumSHA256,
      ReadDeadline deadline) {
    requireNotExpired("PUT", key, deadline);
    record("putObject", key);
    try {
      byte[] bytes = content.readAllBytes();
      if (checksumSHA256 != null
          && !checksumSHA256.equals(Base64.getEncoder().encodeToString(sha256(bytes)))) {
        throw new IllegalArgumentException("S3 checksum mismatch");
      }
      objects.put(key, bytes);
      contentTypes.put(key, contentType);
      if (checksumSHA256 != null) {
        putChecksums.put(key, checksumSHA256);
      }
      return PutObjectResponse.builder().eTag("fake-etag").build();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public boolean exists(String key, ReadDeadline deadline) {
    requireNotExpired("HEAD", key, deadline);
    record("exists", key);
    return objects.containsKey(key);
  }

  @Override
  public S3ObjectMetadata headObject(String key, ReadDeadline deadline) {
    requireNotExpired("HEAD", key, deadline);
    record("headObject", key);
    return metadata(key, false);
  }

  @Override
  public S3ObjectMetadata headObjectWithChecksum(String key, ReadDeadline deadline) {
    requireNotExpired("HEAD", key, deadline);
    record("headObjectWithChecksum", key);
    return metadata(key, true);
  }

  private S3ObjectMetadata metadata(String key, boolean withChecksum) {
    byte[] bytes = objects.get(key);
    if (bytes == null) {
      throw NoSuchKeyException.builder().message("missing: " + key).build();
    }
    return new S3ObjectMetadata(
        bytes.length,
        contentTypes.get(key),
        "fake-etag",
        withChecksum ? Base64.getEncoder().encodeToString(sha256(bytes)) : null);
  }

  @Override
  public S3ObjectStream readObject(String key) {
    record("readObject", key);
    byte[] bytes = objects.get(key);
    if (bytes == null) {
      throw NoSuchKeyException.builder().message("missing: " + key).build();
    }
    GetObjectResponse response =
        GetObjectResponse.builder()
            .contentLength((long) bytes.length)
            .contentType(contentTypes.get(key))
            .build();
    return new S3ObjectStream(
        new ResponseInputStream<>(
            response, AbortableInputStream.create(new ByteArrayInputStream(bytes.clone()))),
        metadata(key, false));
  }

  @Override
  public S3ObjectStream readObject(String key, ReadDeadline deadline) {
    // 内存实现没有 S3 网络握手，直接复用无截止读取；响应体消费的绝对截止由读取边界看门狗负责。
    return readObject(key);
  }

  @Override
  public byte[] readObjectRange(String key, long offset, long length) {
    record("readObjectRange", key);
    byte[] bytes = objects.get(key);
    if (bytes == null) {
      throw NoSuchKeyException.builder().message("missing: " + key).build();
    }
    if (offset < 0 || length <= 0 || offset + length > bytes.length) {
      throw new IllegalArgumentException(
          "invalid range: offset=" + offset + ", length=" + length + ", size=" + bytes.length);
    }
    byte[] range = new byte[(int) length];
    System.arraycopy(bytes, (int) offset, range, 0, (int) length);
    return range;
  }

  @Override
  public void deleteObject(String key) {
    record("deleteObject", key);
    RuntimeException failure = deleteFailures.remove(key);
    if (failure != null) {
      throw failure;
    }
    objects.remove(key);
    contentTypes.remove(key);
  }

  @Override
  public void copyObject(String sourceKey, String targetKey, ReadDeadline deadline) {
    requireNotExpired("COPY", targetKey, deadline);
    record("copyObject", sourceKey + " -> " + targetKey);
    byte[] bytes = objects.get(sourceKey);
    if (bytes == null) {
      throw NoSuchKeyException.builder().message("missing source: " + sourceKey).build();
    }
    copyInFlightHook.run();
    objects.put(targetKey, bytes.clone());
    contentTypes.put(targetKey, contentTypes.get(sourceKey));
  }

  private static void requireNotExpired(String operation, String key, ReadDeadline deadline) {
    if (deadline != null && deadline.isExpired()) {
      throw ApiCallTimeoutException.builder()
          .message("S3 " + operation + " deadline exceeded before request for key: " + key)
          .build();
    }
  }

  @Override
  public byte[] download(String key) {
    record("download", key);
    byte[] bytes = objects.get(key);
    if (bytes == null) {
      throw NoSuchKeyException.builder().message("missing: " + key).build();
    }
    return bytes.clone();
  }

  @Override
  public S3ObjectContent download(String key, long maxSizeBytes) {
    byte[] bytes = download(key);
    if (bytes.length > maxSizeBytes) {
      throw new IllegalArgumentException("S3 object exceeds max input file size");
    }
    return new S3ObjectContent(bytes, contentTypes.get(key));
  }

  private void record(String operation, String key) {
    NetworkCall call =
        new NetworkCall(
            operation, key, TransactionSynchronizationManager.isActualTransactionActive());
    networkCalls.add(call);
    networkCallObserver.accept(call);
  }

  static byte[] sha256(byte[] content) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(content);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public record NetworkCall(String operation, String key, boolean transactionActive) {}
}
