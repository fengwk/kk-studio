package fun.fengwk.kkstudio.platform.storage.s3;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.configuration.S3StorageProperties;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * {@link S3StorageService} 单元测试.
 *
 * @author fengwk
 */
public class S3StorageServiceTest {

  @Test
  public void testObjectContentDefensivelyCopiesBytes() {
    byte[] source = new byte[] {1, 2, 3};
    S3ObjectContent content = new S3ObjectContent(source, "image/png");

    source[0] = 0;
    assertArrayEquals(new byte[] {1, 2, 3}, content.getBytes());
    content.getBytes()[1] = 0;
    assertArrayEquals(new byte[] {1, 2, 3}, content.getBytes());
  }

  @Test
  public void testPutObject() {
    TestContext context = newTestContext();
    try {
      PutObjectResponse response =
          context.storageService.putObject(
              "dir/demo.txt", new ByteArrayInputStream(new byte[] {1, 2, 3}), 3L, "text/plain");
      assertEquals("etag-demo", response.eTag());
    } finally {
      context.close();
    }
  }

  /** 显式 SHA-256 必须成为请求 header 参数，而非启用 SDK 自动计算的 trailer；无摘要的预览上传不带校验。 */
  @Test
  void serverUploadUsesExplicitSha256Header() {
    AtomicReference<PutObjectRequest> captured = new AtomicReference<>();
    S3StorageService service =
        newObservingStorageService(
            (proxy, method, args) -> {
              if (args != null && args.length > 0 && args[0] instanceof PutObjectRequest request) {
                captured.set(request);
              }
            });
    String checksum = Base64.getEncoder().encodeToString(new byte[32]);
    service.putObject(
        "staged/output.png", new ByteArrayInputStream(new byte[] {1}), 1, "image/png", checksum);
    assertEquals(checksum, captured.get().checksumSHA256());
    assertNull(captured.get().checksumAlgorithm());

    service.putObject("preview.webp", new ByteArrayInputStream(new byte[] {1}), 1, "image/webp");
    assertNull(captured.get().checksumSHA256());
    assertNull(captured.get().checksumAlgorithm());
  }

  /** 非 SHA-256 的 Base64 输入必须在发出 PUT 前失败。 */
  @Test
  void rejectsInvalidExplicitSha256BeforePut() {
    AtomicInteger puts = new AtomicInteger();
    S3StorageService service =
        newObservingStorageService(
            (proxy, method, args) -> {
              if ("putObject".equals(method.getName())) {
                puts.incrementAndGet();
              }
            });
    for (String invalid :
        new String[] {"not-base64!", Base64.getEncoder().encodeToString(new byte[31]), "AA=="}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> service.putObject("file", new ByteArrayInputStream(new byte[1]), 1, null, invalid));
    }
    assertEquals(0, puts.get());
  }

  /** 内存 S3 必须像服务端一样拒绝与实际上传字节不符的摘要，且不留下对象。 */
  @Test
  void fakeRejectsChecksumMismatchWithoutStoringObject() {
    InMemoryS3StorageService fake = new InMemoryS3StorageService();
    String wrongChecksum = Base64.getEncoder().encodeToString(new byte[32]);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            fake.putObject(
                "bad", new ByteArrayInputStream(new byte[] {1}), 1, null, wrongChecksum));
    assertFalse(fake.hasObject("bad"));
  }

  @Test
  public void testExistsAndDownload() {
    TestContext context = newTestContext();
    try {
      assertTrue(context.storageService.exists("dir/demo.txt"));
      assertArrayEquals(new byte[] {1, 2, 3}, context.storageService.download("dir/demo.txt"));
    } finally {
      context.close();
    }
  }

  @Test
  public void testHeadReadAndDeleteUseStreamingApi() throws IOException {
    AtomicBoolean closed = new AtomicBoolean();
    TestContext context =
        newTestContext(
            methodName -> {
              if ("getObject".equals(methodName)) {
                return responseStream(new byte[] {1, 2, 3}, "image/png", closed);
              }
              return null;
            });
    try {
      S3ObjectMetadata metadata = context.storageService.headObject("dir/demo.png");
      assertEquals(3L, metadata.contentLength());

      try (S3ObjectStream object = context.storageService.readObject("dir/demo.png")) {
        assertEquals(1, object.inputStream().read());
        assertEquals("image/png", object.metadata().contentType());
      }
      assertTrue(closed.get());
      context.storageService.deleteObject("dir/demo.png");
    } finally {
      context.close();
    }
  }

  @Test
  public void testBoundedDownloadReturnsMetadata() {
    TestContext context = newTestContext();
    try {
      // 先 HEAD 再读取并复核字节长度，覆盖 ComfyUI 输入文件的大小边界。
      S3ObjectContent content = context.storageService.download("dir/demo.png", 3L);
      assertArrayEquals(new byte[] {1, 2, 3}, content.getBytes());
      content.getBytes()[0] = 0;
      assertArrayEquals(new byte[] {1, 2, 3}, content.getBytes());
      assertEquals("image/png", content.getContentType());
    } finally {
      context.close();
    }
  }

  @Test
  public void testBoundedDownloadRejectsOversizedObjectBeforeRead() {
    TestContext context =
        newTestContext(
            methodName ->
                "headObject".equals(methodName)
                    ? HeadObjectResponse.builder().contentLength(4L).build()
                    : null);
    try {
      assertThrows(
          IllegalArgumentException.class,
          () -> context.storageService.download("dir/demo.png", 3L));
    } finally {
      context.close();
    }
  }

  @Test
  public void testBoundedDownloadRejectsNegativeLimit() {
    TestContext context = newTestContext();
    try {
      assertThrows(
          IllegalArgumentException.class,
          () -> context.storageService.download("dir/demo.png", -1L));
    } finally {
      context.close();
    }
  }

  @Test
  public void testBoundedDownloadRejectsMissingHeadContentLength() {
    TestContext context =
        newTestContext(
            methodName ->
                "headObject".equals(methodName)
                    ? HeadObjectResponse.builder().contentLength(null).build()
                    : null);
    try {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class,
              () -> context.storageService.download("dir/demo.png", 1024L));
      assertTrue(
          error.getMessage().contains("non-negative content length"),
          "actual message: " + error.getMessage());
    } finally {
      context.close();
    }
  }

  @Test
  public void testBoundedDownloadRejectsNegativeHeadContentLength() {
    TestContext context =
        newTestContext(
            methodName ->
                "headObject".equals(methodName)
                    ? HeadObjectResponse.builder().contentLength(-1L).build()
                    : null);
    try {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class,
              () -> context.storageService.download("dir/demo.png", 1024L));
      assertTrue(
          error.getMessage().contains("non-negative content length"),
          "actual message: " + error.getMessage());
    } finally {
      context.close();
    }
  }

  @Test
  public void testExistsReturnsFalseForMissingKey() {
    TestContext context =
        newTestContext(
            methodName -> {
              if ("headObject".equals(methodName)) {
                throw NoSuchKeyException.builder().message("missing").build();
              }
              return null;
            });
    try {
      assertFalse(context.storageService.exists("missing.txt"));
    } finally {
      context.close();
    }
  }

  @Test
  public void testRejectInvalidArguments() {
    TestContext context = newTestContext();
    try {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              context.storageService.putObject(
                  "/", new ByteArrayInputStream(new byte[0]), 0L, null));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              context.storageService.putObject(
                  "demo.txt", new ByteArrayInputStream(new byte[0]), -1L, null));
      assertThrows(
          NullPointerException.class,
          () -> context.storageService.putObject("demo.txt", null, 0L, null));
    } finally {
      context.close();
    }
  }

  /** checksum mode HEAD 必须带上 x-amz-checksum-mode: ENABLED，并把响应校验和映射进元数据。 */
  @Test
  public void testHeadObjectWithChecksumRequestsChecksumMode() {
    AtomicReference<HeadObjectRequest> captured = new AtomicReference<>();
    S3StorageProperties properties = newS3Properties();
    S3StorageService service =
        new S3StorageService(
            properties,
            newNoopS3Client(
                methodName -> {
                  if ("headObject".equals(methodName)) {
                    return HeadObjectResponse.builder()
                        .contentLength(7L)
                        .contentType("image/png")
                        .checksumSHA256("YWJjZGVmZw==")
                        .build();
                  }
                  return null;
                },
                (proxy, method, args) -> {
                  if ("headObject".equals(method.getName())) {
                    captured.set((HeadObjectRequest) args[0]);
                  }
                }));
    S3ObjectMetadata metadata = service.headObjectWithChecksum("dir/demo.png");
    assertEquals(ChecksumMode.ENABLED, captured.get().checksumMode());
    assertEquals(7L, metadata.contentLength());
    assertEquals("YWJjZGVmZw==", metadata.checksumSha256());
    assertEquals("image/png", metadata.contentType());

    // 普通 HEAD 不带 checksum mode，也不返回校验和。
    captured.set(null);
    assertNull(service.headObject("dir/demo.png").checksumSha256());
    assertNull(captured.get().checksumMode());
  }

  /** copyObject 必须把源与目标都解析到固定 bucket 并原样下发。 */
  @Test
  public void testCopyObjectUsesFixedBucket() {
    AtomicReference<CopyObjectRequest> captured = new AtomicReference<>();
    S3StorageProperties properties = newS3Properties();
    S3StorageService service =
        new S3StorageService(
            properties,
            newNoopS3Client(
                methodName ->
                    "copyObject".equals(methodName) ? CopyObjectResponse.builder().build() : null,
                (proxy, method, args) -> {
                  if ("copyObject".equals(method.getName())) {
                    captured.set((CopyObjectRequest) args[0]);
                  }
                }));
    service.copyObject("uploads/u1/original", "blobs/b1/original");
    assertEquals("test-bucket", captured.get().sourceBucket());
    assertEquals("uploads/u1/original", captured.get().sourceKey());
    assertEquals("test-bucket", captured.get().destinationBucket());
    assertEquals("blobs/b1/original", captured.get().destinationKey());
    assertEquals(
        properties.getWriteTimeout(),
        captured.get().overrideConfiguration().orElseThrow().apiCallTimeout().orElseThrow());
  }

  /** 测试意图：PUT 与 COPY 必须施加显式硬超时（不超过 writeTimeout 且受调用方 ReadDeadline 约束），截止已过时拒绝发请求。 */
  @Test
  public void testPutAndCopyEnforceHardWriteDeadline() {
    AtomicReference<PutObjectRequest> capturedPut = new AtomicReference<>();
    AtomicReference<CopyObjectRequest> capturedCopy = new AtomicReference<>();
    AtomicInteger calls = new AtomicInteger();
    S3StorageProperties properties = newS3Properties();
    properties.setWriteTimeout(Duration.ofSeconds(45));
    S3StorageService service =
        new S3StorageService(
            properties,
            newNoopS3Client(
                methodName -> {
                  if ("putObject".equals(methodName)) {
                    return PutObjectResponse.builder().eTag("etag").build();
                  }
                  if ("copyObject".equals(methodName)) {
                    return CopyObjectResponse.builder().build();
                  }
                  return null;
                },
                (proxy, method, args) -> {
                  calls.incrementAndGet();
                  if ("putObject".equals(method.getName())) {
                    capturedPut.set((PutObjectRequest) args[0]);
                  } else if ("copyObject".equals(method.getName())) {
                    capturedCopy.set((CopyObjectRequest) args[0]);
                  }
                }));

    ReadDeadline tighter = ReadDeadline.after(Duration.ofSeconds(10));
    service.putObject(
        "uploads/u1/original",
        new ByteArrayInputStream(new byte[] {1}),
        1,
        "text/plain",
        null,
        tighter);
    Duration putTimeout =
        capturedPut.get().overrideConfiguration().orElseThrow().apiCallTimeout().orElseThrow();
    assertTrue(putTimeout.compareTo(Duration.ofSeconds(10)) <= 0);
    assertTrue(putTimeout.compareTo(Duration.ofSeconds(8)) > 0);

    service.copyObject(
        "uploads/u1/original", "blobs/b1/original", ReadDeadline.after(Duration.ofMinutes(5)));
    Duration copyTimeout =
        capturedCopy.get().overrideConfiguration().orElseThrow().apiCallTimeout().orElseThrow();
    assertEquals(
        Duration.ofSeconds(45),
        copyTimeout,
        "deadline larger than writeTimeout caps at writeTimeout");

    int callsBeforeExpiry = calls.get();
    ReadDeadline expired = ReadDeadline.after(Duration.ofMillis(1));
    sleepQuietly(15L);
    assertThrows(
        ApiCallTimeoutException.class,
        () ->
            service.putObject(
                "uploads/u2/original",
                new ByteArrayInputStream(new byte[] {1}),
                1,
                "text/plain",
                null,
                expired));
    assertThrows(
        ApiCallTimeoutException.class,
        () -> service.copyObject("uploads/u2/original", "blobs/b2/original", expired));
    assertEquals(callsBeforeExpiry, calls.get(), "expired deadline must not issue S3 write calls");
  }

  /** deleteObjectIfExists 对缺失对象（404/NoSuchKey）静默成功，其它 S3 错误原样抛出。 */
  @Test
  public void testDeleteObjectIfExistsIsIdempotent() {
    AtomicInteger deletedCalls = new AtomicInteger();
    S3StorageProperties properties = newS3Properties();
    S3StorageService service =
        new S3StorageService(
            properties,
            newNoopS3Client(
                methodName -> null,
                (proxy, method, args) -> {
                  if ("deleteObject".equals(method.getName())) {
                    if (deletedCalls.incrementAndGet() == 1) {
                      throw NoSuchKeyException.builder().message("missing").build();
                    }
                  }
                }));
    assertDoesNotThrow(() -> service.deleteObjectIfExists("missing/object.bin"));
    assertDoesNotThrow(() -> service.deleteObjectIfExists("missing/object.bin"));
    assertEquals(2, deletedCalls.get());
  }

  /** deleteObjectIfExists 只吞 404：非 404 的服务端错误必须向上抛出。 */
  @Test
  public void testDeleteObjectIfExistsRethrowsNon404Errors() {
    S3StorageProperties properties = newS3Properties();
    S3StorageService service =
        new S3StorageService(
            properties,
            newNoopS3Client(
                methodName -> null,
                (proxy, method, args) -> {
                  if ("deleteObject".equals(method.getName())) {
                    throw S3Exception.builder().message("forbidden").statusCode(403).build();
                  }
                }));
    assertThrows(S3Exception.class, () -> service.deleteObjectIfExists("forbidden.bin"));
  }

  private S3StorageProperties newS3Properties() {
    S3StorageProperties properties = new S3StorageProperties();
    properties.setEndpoint("https://example-account-id.r2.cloudflarestorage.com");
    properties.setRegion("auto");
    properties.setBucket("test-bucket");
    properties.setAccessKey("ACCESS_KEY");
    properties.setSecretKey("SECRET_KEY");
    return properties;
  }

  private TestContext newTestContext() {
    return newTestContext(methodName -> null);
  }

  /** 测试意图：带截止的读取把剩余预算写成请求级 apiCallTimeout（同步 getObject 只能约束响应头握手）。 */
  @Test
  public void testReadObjectAppliesRemainingBudgetAsApiCallTimeout() throws IOException {
    AtomicReference<GetObjectRequest> captured = new AtomicReference<>();
    S3StorageService storageService =
        newObservingStorageService(
            (proxy, method, args) -> {
              if (args != null && args.length > 0 && args[0] instanceof GetObjectRequest request) {
                captured.set(request);
              }
            });

    try (S3ObjectStream object =
        storageService.readObject("dir/demo.txt", ReadDeadline.after(Duration.ofSeconds(30L)))) {
      assertEquals(3L, object.metadata().contentLength());
    }

    assertNotNull(captured.get(), "必须发出 getObject 请求");
    Duration apiCallTimeout =
        captured.get().overrideConfiguration().orElseThrow().apiCallTimeout().orElseThrow();
    assertTrue(apiCallTimeout.compareTo(Duration.ofSeconds(30L)) <= 0);
    assertTrue(apiCallTimeout.compareTo(Duration.ofSeconds(29L)) > 0);
  }

  /** 测试意图：截止已过时不得发起 getObject，直接以读取超时失败。 */
  @Test
  public void testReadObjectRejectsExpiredDeadlineWithoutRequest() {
    AtomicBoolean getObjectCalled = new AtomicBoolean();
    S3StorageService storageService =
        newObservingStorageService(
            (proxy, method, args) -> {
              if ("getObject".equals(method.getName())) {
                getObjectCalled.set(true);
              }
            });
    ReadDeadline expiredDeadline = ReadDeadline.after(Duration.ofMillis(1L));
    sleepQuietly(20L);

    assertThrows(
        StorageReadTimeoutException.class,
        () -> storageService.readObject("dir/demo.txt", expiredDeadline));
    assertFalse(getObjectCalled.get(), "截止已过时不能发起 S3 请求");
  }

  /** 测试意图：SDK 握手超时按 SDK 异常原样抛出，由读取边界翻译为受管资源读取超时。 */
  @Test
  public void testReadObjectPropagatesSdkHandshakeTimeout() {
    S3StorageService storageService =
        new S3StorageService(
            newS3Properties(),
            newNoopS3Client(
                methodName -> {
                  if ("getObject".equals(methodName)) {
                    throw ApiCallTimeoutException.create(10L);
                  }
                  return null;
                }));

    assertThrows(
        ApiCallTimeoutException.class,
        () ->
            storageService.readObject("dir/demo.txt", ReadDeadline.after(Duration.ofSeconds(1L))));
  }

  /** 测试意图：GET 响应缺少非负 contentLength 时必须中止响应流并以非法响应失败，而不是返回未知长度的对象。 */
  @Test
  public void testReadObjectRejectsMissingContentLength() {
    S3StorageService storageService =
        new S3StorageService(
            newS3Properties(),
            newNoopS3Client(
                methodName -> {
                  if ("getObject".equals(methodName)) {
                    return new ResponseInputStream<>(
                        GetObjectResponse.builder().build(),
                        AbortableInputStream.create(new ByteArrayInputStream(new byte[0])));
                  }
                  return null;
                }));

    assertThrows(IllegalArgumentException.class, () -> storageService.readObject("dir/demo.txt"));
  }

  private S3StorageService newObservingStorageService(RequestObserver observer) {
    return new S3StorageService(newS3Properties(), newNoopS3Client(methodName -> null, observer));
  }

  private TestContext newTestContext(Function<String, Object> override) {
    return new TestContext(new S3StorageService(newS3Properties(), newNoopS3Client(override)));
  }

  private S3Client newNoopS3Client(Function<String, Object> override) {
    return newNoopS3Client(override, (proxy, method, args) -> {});
  }

  private S3Client newNoopS3Client(Function<String, Object> override, RequestObserver observer) {
    return (S3Client)
        Proxy.newProxyInstance(
            S3Client.class.getClassLoader(),
            new Class<?>[] {S3Client.class},
            (proxy, method, args) -> {
              observer.observe(proxy, method, args);
              Object overridden = override.apply(method.getName());
              if (overridden != null) {
                return overridden;
              }
              return switch (method.getName()) {
                case "close" -> null;
                case "putObject" -> PutObjectResponse.builder().eTag("etag-demo").build();
                case "headObject" -> HeadObjectResponse.builder().contentLength(3L).build();
                case "getObject" -> responseStream(
                    new byte[] {1, 2, 3}, "image/png", new AtomicBoolean());
                case "deleteObject" -> null;
                case "copyObject" -> CopyObjectResponse.builder().build();
                case "serviceName" -> "s3";
                case "toString" -> "noopS3Client";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
              };
            });
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @FunctionalInterface
  private interface RequestObserver {
    void observe(Object proxy, Method method, Object[] args);
  }

  private ResponseInputStream<GetObjectResponse> responseStream(
      byte[] bytes, String contentType, AtomicBoolean closed) {
    ByteArrayInputStream source =
        new ByteArrayInputStream(bytes) {
          @Override
          public void close() throws IOException {
            closed.set(true);
            super.close();
          }
        };
    return new ResponseInputStream<>(
        GetObjectResponse.builder()
            .contentLength((long) bytes.length)
            .contentType(contentType)
            .build(),
        AbortableInputStream.create(source));
  }

  private record TestContext(S3StorageService storageService) implements AutoCloseable {

    @Override
    public void close() {}
  }
}
