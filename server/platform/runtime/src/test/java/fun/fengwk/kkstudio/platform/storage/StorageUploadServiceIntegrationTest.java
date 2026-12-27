package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.StorageUploadAssertions.assertStorageVerification;
import static fun.fengwk.kkstudio.platform.storage.StorageUploadAssertions.assertStorageVerificationCause;
import static fun.fengwk.kkstudio.platform.storage.StorageUploadAssertions.assertValidation;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.model.TestImages;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUrlMethod;
import fun.fengwk.kkstudio.platform.storage.media.FfmpegStorageMediaProbe;
import fun.fengwk.kkstudio.platform.storage.media.StorageBlobPreviewService;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadOperationLock;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageUpload;

import javax.sql.DataSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * 全局 Blob 存储上传契约的 PostgreSQL 集成测试（内存 S3 假件）。
 *
 * <p>覆盖 reserve 命中/未命中、checksum/size 校验、并发去重、retain/release 原语、过期 PENDING/READY 回收、DELETE durable
 * request 幂等，以及响应不泄露 bucket/key。
 *
 * @author fengwk
 */
@Import(StorageS3TestConfiguration.class)
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key",
      // 服务端 stage spool 的部署临时目录：与进程级 java.io.tmpdir 不同，从这里能否观察到 spool 证明该配置项控制落盘位置。
      "kk-studio.storage.media.temp-dir=target/storage-media-temp"
    })
class StorageUploadServiceIntegrationTest extends PostgresSpringTestSupport {

  /** 配置属性 kk-studio.storage.media.temp-dir 的预期值；测试直接用期望值而不是读回绑定后的对象。 */
  private static final Path MEDIA_TEMP_DIR = Path.of("target", "storage-media-temp");

  /** 服务端 stage spool 的文件名前缀，用于在目录快照中区分 spool 与其它临时文件。 */
  private static final String SPOOL_PREFIX = "storage-stage-";

  @Autowired private StorageUploadService storageUploadService;
  @Autowired private StorageBlobManager storageBlobManager;
  @Autowired private StorageUploadOperationLock storageUploadOperationLock;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private RecordingS3PresignService s3Presigner;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ObjectMapper objectMapper;

  // 本类显式驱动 expireOnce，禁用会异步消费相同 cleanup rows 的后台 maintenance。
  @MockitoBean private StorageMaintenance storageMaintenance;
  @MockitoBean private StorageBlobPreviewService blobPreviewService;
  @MockitoSpyBean private FfmpegStorageMediaProbe mediaProbe;
  // 用于在「行登记」与「写窗口」之间的精确窗口上做确定性交错（默认透传真实实现，每个测试后由 Spring 重置）。
  @MockitoSpyBean private StorageUploadRepository uploadRepository;

  private TransactionTemplate tx;

  @BeforeEach
  void resetS3AndBuildTransactionTemplate() {
    s3Storage.clear();
    s3Presigner.clear();
    tx = new TransactionTemplate(transactionManager);
  }

  @AfterEach
  void everyS3CallRunsOutsideDatabaseTransactions() {
    assertTrue(
        s3Storage.networkCalls().stream()
            .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive),
        "S3 calls must run outside database transactions: " + s3Storage.networkCalls());
  }

  // ------------------------------------------------------------------
  // reserve
  // ------------------------------------------------------------------

  @Test
  void imageProbeBoundsAreCheckedBeforeSigning() {
    String digest = sha256Hex(new byte[0]);
    for (long size : new long[] {0, 104857601}) {
      assertValidation(() -> reserve("a.png", "image/png", size, digest), "sizeBytes");
      assertValidation(
          () ->
              storageUploadService.reserveStaged(
                  reserveRequest("a.png", "image/png", size, digest)),
          "sizeBytes");
    }
    assertTrue(s3Presigner.records().isEmpty());
    pendingOf(reserve("a.png", "image/png", 104857600, digest));
    pendingOf(reserve("a.bin", "application/octet-stream", 104857601, digest));
  }

  @Test
  void emptyTempAndDirectUploadsVerifyContentWithoutGet() {
    byte[] empty = new byte[0];
    String digest = sha256Hex(empty);
    String mime = "application/octet-stream";
    StorageUploadPendingDTO pending = pendingOf(reserve("a.bin", mime, 0, digest));
    putUploadContent(pending.getId(), empty, mime);
    UUID id = UUID.fromString(pending.getId());
    UUID owner = StorageIntegrationSupport.ownerOf(jdbc, id);
    assertNotNull(storageUploadService.complete(id, owner).getBlobId());
    StorageUploadService.StagedUpload staged =
        storageUploadService.stageTemp("empty", mime, 0, digest, new ByteArrayInputStream(empty));
    assertArrayEquals(
        empty, s3Storage.objectBytes(StorageObjectKeys.blobOriginal(staged.blobId())));
    assertTrue(
        s3Storage.networkCalls().stream().noneMatch(call -> call.operation().equals("readObject")));
  }

  @Test
  void tempProbeReadFailureRequestsCleanupInsteadOfBinding() {
    byte[] content = {1};
    s3Storage.setNetworkCallObserver(
        call -> {
          if (call.operation().equals("readObject")) {
            throw new UncheckedIOException(new IOException("GET failed"));
          }
        });
    assertThrows(
        UncheckedIOException.class,
        () ->
            storageUploadService.stageTemp(
                "a.bin",
                "application/octet-stream",
                1,
                sha256Hex(content),
                new ByteArrayInputStream(content)));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where blob_id is null and cleanup_requested_at is not null",
            Integer.class));
  }

  @Test
  void serverStageRegistersAndCompletesRecoverableUploadOutsideTransaction() {
    // 服务端 staging 使用冻结内容的摘要上传；即使临时对象已删除，也能核对 PUT 时的 header。
    byte[] content = "staged".getBytes(StandardCharsets.UTF_8);

    StorageUploadService.StagedUpload staged =
        storageUploadService.stage(
            "result.txt", "text/plain", new ByteArrayInputStream(content), content.length);

    assertNotNull(staged.blobId());
    assertEquals(
        staged.blobId(),
        jdbc.queryForObject(
            "select blob_id from storage_upload where id = ?", UUID.class, staged.uploadId()));
    assertArrayEquals(
        content, s3Storage.objectBytes(StorageObjectKeys.blobOriginal(staged.blobId())));
    assertEquals(
        Base64.getEncoder().encodeToString(sha256(content)),
        s3Storage.putChecksumSHA256(StorageObjectKeys.uploadOriginal(staged.uploadId())));
  }

  @Test
  void serverStageGeneratesImagePreviewAfterBinding() throws Exception {
    // Tool 的服务端 staging 也必须经过统一预览入口，不能依赖后续业务消费补生成。
    byte[] content = tinyPng();

    StorageUploadService.StagedUpload staged =
        storageUploadService.stage(
            "tiny.png", "image/png", new ByteArrayInputStream(content), content.length);

    verify(blobPreviewService)
        .ensurePreview(eq(staged.blobId()), eq("image/png"), any(ReadDeadline.class));
  }

  @Test
  void stagedImageWithoutDeclaredDimensionsReturnsNullDtoDimensionsAndStoresProbeFacts()
      throws Exception {
    byte[] content = tinyPng();
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("staged.png");
    request.setMediaType("image/png");
    request.setSizeBytes((long) content.length);
    request.setSha256(sha256Hex(content));

    StorageUploadPendingDTO pending = pendingOf(storageUploadService.reserveStaged(request));
    assertNull(pending.getOriginalWidth());
    assertNull(pending.getOriginalHeight());
    assertNull(pending.getStoredWidth());
    assertNull(pending.getStoredHeight());
    putUploadContent(pending.getId(), content, "image/png");

    StorageUploadReadyDTO ready =
        readyOf(
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))));
    assertNull(ready.getOriginalWidth());
    assertNull(ready.getOriginalHeight());
    assertNull(ready.getStoredWidth());
    assertNull(ready.getStoredHeight());
    assertEquals("image/png", blobRow(ready.getBlobId()).mediaType());
    assertEquals(16L, blobRow(ready.getBlobId()).width());
    assertEquals(12L, blobRow(ready.getBlobId()).height());
    verify(mediaProbe).probe(any(), any(), any(ReadDeadline.class));
  }

  @Test
  void serverStageHoldsNoUploadOrBlobRowLockDuringObjectIo() {
    // 每次 S3 网络调用发生时，用独立 PG 连接 NOWAIT 锁定全部 upload/blob 行；任一调用方事务仍持锁都会立即失败。
    byte[] content = "lock-free-stage".getBytes(StandardCharsets.UTF_8);
    List<InMemoryS3StorageService.NetworkCall> observed = new ArrayList<>();
    s3Storage.setNetworkCallObserver(
        call -> {
          observed.add(call);
          assertAllStorageRowsLockableNowait();
        });

    StorageUploadService.StagedUpload staged =
        storageUploadService.stage(
            "result.txt", "text/plain", new ByteArrayInputStream(content), content.length);

    assertNotNull(staged.blobId());
    assertFalse(observed.isEmpty());
  }

  /**
   * 测试意图：服务端 stage 的 spool 必须落在 kk-studio.storage.media.temp-dir（这里配置为独立于 java.io.tmpdir 的目录），
   * 并在成功返回前被清理。
   */
  @Test
  void serverStageSpoolsUnderConfiguredMediaTempDirAndDeletesSpoolAfterSuccess() throws Exception {
    byte[] content = "staged-spool".getBytes(StandardCharsets.UTF_8);
    List<Path> spoolsBefore = spoolCandidates(MEDIA_TEMP_DIR);
    List<Path> tmpSpoolsBefore = spoolCandidates(javaIoTmpDir());
    SpoolObservingInputStream probe = new SpoolObservingInputStream(content, MEDIA_TEMP_DIR);

    StorageUploadService.StagedUpload staged =
        storageUploadService.stage("spool.txt", "text/plain", probe, content.length);

    assertSingleSpoolUnderMediaTempDirDeleted(spoolsBefore, tmpSpoolsBefore, probe);
    assertNotNull(staged.blobId());
  }

  /** 测试意图：spool 超过 maxBytes 时 stage 失败，但 spool 仍必须落在配置目录并在失败后被清理，不得泄漏临时文件。 */
  @Test
  void serverStageDeletesSpoolAfterContentExceedsLimit() throws Exception {
    byte[] content = "staged-over-limit".getBytes(StandardCharsets.UTF_8);
    long maxBytes = 4;
    List<Path> spoolsBefore = spoolCandidates(MEDIA_TEMP_DIR);
    List<Path> tmpSpoolsBefore = spoolCandidates(javaIoTmpDir());
    SpoolObservingInputStream probe = new SpoolObservingInputStream(content, MEDIA_TEMP_DIR);

    DomainException failure =
        assertThrows(
            DomainException.class,
            () ->
                storageUploadService.stage(
                    "spool.bin", "application/octet-stream", probe, maxBytes));

    assertEquals(DomainErrorCode.VALIDATION, failure.code());
    assertSingleSpoolUnderMediaTempDirDeleted(spoolsBefore, tmpSpoolsBefore, probe);
  }

  /**
   * 测试意图：stage 的写窗口锁必须早于 upload 行登记 —— 用 spied repository 把线程停在「行已提交、写窗口还没开始」的
   * 精确窗口：登记语句执行时锁已持有，登记提交后立刻把行改成过期事实并触发后台回收， 回收必须整轮跳过该行且不产生任何对象删除，随后 stage 仍能正常完成。
   */
  @Test
  void stageRegistersTheUploadRowInsideTheOperationLock() throws Exception {
    CountDownLatch registered = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    AtomicBoolean lockHeldBeforeRegistration = new AtomicBoolean();
    doAnswer(
            invocation -> {
              StorageUpload row = invocation.getArgument(0);
              try (StorageUploadOperationLock.Handle probe =
                  storageUploadOperationLock.tryAcquire(row.getId())) {
                lockHeldBeforeRegistration.set(probe == null);
              }
              Object inserted = invocation.callRealMethod();
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      registered.countDown();
                      awaitQuietly(resume);
                    }
                  });
              return inserted;
            })
        .when(uploadRepository)
        .insert(any());

    byte[] content = "staged-lock-window".getBytes(StandardCharsets.UTF_8);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<StorageUploadService.StagedUpload> staged =
          executor.submit(
              () ->
                  storageUploadService.stage(
                      "window.bin",
                      "application/octet-stream",
                      new ByteArrayInputStream(content),
                      content.length));
      assertTrue(
          registered.await(30, TimeUnit.SECONDS),
          "stage must register the row before the object write window");
      assertTrue(
          lockHeldBeforeRegistration.get(),
          "the upload lock must already be held before the row is registered");
      UUID uploadId = jdbc.queryForObject("select id from storage_upload", UUID.class);
      // 行登记刚提交：写窗口仍持有锁，后台清理拿到候选也必须跳过。
      assertNull(
          storageUploadOperationLock.tryAcquire(uploadId),
          "the registered row must already be protected by the upload lock");
      backdateUpload(uploadId.toString());

      assertEquals(0, storageUploadService.expireOnce(), "a lock-busy upload must be skipped");
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from storage_upload where id = ?", Integer.class, uploadId),
          "the registered anchor row must survive");
      assertNull(
          jdbc.queryForObject(
              "select cleanup_lease_token from storage_upload where id = ?",
              String.class,
              uploadId),
          "a skipped upload must not be claimed");
      assertTrue(
          s3Storage.networkCalls().stream()
              .noneMatch(call -> "deleteObject".equals(call.operation())),
          "a skipped cleanup must not delete any object");

      resume.countDown();
      ExecutionException failure =
          assertThrows(
              ExecutionException.class,
              () -> staged.get(30, TimeUnit.SECONDS),
              "an upload that expired while its write window was open must fail closed");
      assertStorageVerificationCause(failure);

      // 写窗口结束后：失败只留下耐久锚点（行 + 已 PUT 的临时对象），清理仍由后台在锁内完成。
      assertEquals(
          uploadId,
          jdbc.queryForObject("select id from storage_upload", UUID.class),
          "a failed stage must leave the registered row as the durable anchor");
      assertEquals(
          1,
          storageUploadService.expireOnce(),
          "the failed stage must leave exactly one durable cleanup candidate");
    } finally {
      executor.shutdownNow();
    }

    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));
    assertEquals(0, s3Storage.objectCount(), "no temp or candidate object may be orphaned");
    assertNoActiveBlobReferencesMissingObject();
  }

  /** 测试意图：行登记失败必须直接上抛且不触发任何对象 I/O —— 失败发生在写入任何对象之前，此时既没有需要清理的对象，也不该 按异常分支去删除确定性对象键。 */
  @Test
  void stageRegistrationFailureDoesNotRunObjectCleanup() {
    doReturn(false).when(uploadRepository).insert(any());
    byte[] content = "registration-failure".getBytes(StandardCharsets.UTF_8);

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                storageUploadService.stage(
                    "register-fails.bin",
                    "application/octet-stream",
                    new ByteArrayInputStream(content),
                    content.length));

    assertTrue(failure.getMessage().contains("insert storage upload failed"));
    assertEquals(
        List.of(),
        s3Storage.networkCalls(),
        "no object I/O may happen when the row registration fails");
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
  }

  @Test
  void serverStageRejectsActiveCallerTransactionBeforeAnyObjectIo() {
    // 禁止通过内部新事务掩盖调用方仍持锁的事实；拒绝发生在 PENDING 登记和 S3 I/O 之前。
    byte[] content = "staged".getBytes(StandardCharsets.UTF_8);
    int callsBefore = s3Storage.networkCalls().size();

    assertThrows(
        IllegalStateException.class,
        () ->
            tx.executeWithoutResult(
                status ->
                    storageUploadService.stage(
                        "result.txt",
                        "text/plain",
                        new ByteArrayInputStream(content),
                        content.length)));

    assertEquals(callsBefore, s3Storage.networkCalls().size());
  }

  @Test
  void reserveMissReturnsPendingWithChecksummedCreateOnlyPut() throws Exception {
    byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO upload = reserve("photo.png", "image/png", content.length, sha256Hex(content));
    StorageUploadPendingDTO pending = pendingOf(upload);

    assertEquals(StorageUrlMethod.PUT, pending.getPresignedPut().getMethod());
    assertEquals("*", pending.getPresignedPut().getHeaders().get("if-none-match"));
    assertEquals(
        Base64.getEncoder().encodeToString(sha256(content)),
        pending.getPresignedPut().getHeaders().get("x-amz-checksum-sha256"));

    RecordingS3PresignService.PresignRecord record =
        s3Presigner.records().get(s3Presigner.records().size() - 1);
    assertEquals("checksummedCreateOnly", record.kind());
    assertEquals(StorageObjectKeys.uploadOriginal(UUID.fromString(upload.getId())), record.key());
    assertEquals("image/png", record.contentType());

    // 响应必须不暴露 bucket 与对象物理 key。
    String json = objectMapper.writeValueAsString(upload);
    assertFalse(json.contains("\"bucket\""), "response must not expose bucket: " + json);
    assertFalse(json.contains("\"key\""), "response must not expose physical key: " + json);

    assertEquals(
        0,
        jdbc.queryForObject("select count(*) from storage_blob", Integer.class),
        "reserve miss must not create a blob row");
    UUID uploadUuid = UUID.fromString(upload.getId());
    assertNull(
        jdbc.queryForObject(
            "select blob_id from storage_upload where id = ?", UUID.class, uploadUuid),
        "PENDING upload must keep blob_id null");
    assertEquals(
        (long) content.length,
        jdbc.queryForObject(
            "select declared_size_bytes from storage_upload where id = ?", Long.class, uploadUuid),
        "declared size must be persisted exactly");
  }

  /** 测试意图：登记 upload 行之后签票失败时，必须为已创建的行登记耐久清理请求，不能让调用方无诊断地等 TTL。 */
  @Test
  void reservePresignFailureRegistersDurableCleanupForTheCreatedUpload() {
    s3Presigner.failNextCreateOnly(new IllegalStateException("kms unavailable"));

    assertThrows(
        IllegalStateException.class,
        () -> reserve("orphan.bin", "application/octet-stream", 1, sha256Hex(new byte[] {1})));

    // 调用方拿不到 uploadId：耐久清理请求必须落在这一行上，并随后台回收收敛，而不是裸等 TTL。
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where cleanup_requested_at is not null",
            Integer.class),
        "post-registration signing failure must persist a durable cleanup request");
    UUID uploadId =
        jdbc.queryForObject(
            "select id from storage_upload where cleanup_requested_at is not null", UUID.class);
    // 签票失败发生在任何对象写入之前：行内没有已绑定的 blob。
    assertNull(
        jdbc.queryForObject(
            "select blob_id from storage_upload where id = ?", UUID.class, uploadId));
    // 后台回收按清理请求幂等收敛该行。
    assertEquals(1, storageUploadService.expireOnce());
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
  }

  @Test
  void ownerlessStagingRequiresBytesEvenWithReadyStagingId() {
    // Ownerless uploads do not form a shared principal that can prove possession.
    byte[] content = "hello".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO staged =
        storageUploadService.reserveStaged(
            reserveRequest(
                "first.bin", "application/octet-stream", content.length, sha256Hex(content)));
    putUploadContent(staged.getId(), content, "application/octet-stream");
    StorageUploadReadyDTO source =
        readyOf(storageUploadService.complete(UUID.fromString(staged.getId())));
    StorageUploadReserveRequestDTO request =
        reserveRequest("copy.bin", "application/octet-stream", content.length, sha256Hex(content));
    request.setReuseUploadId(UUID.fromString(source.getId()));

    pendingOf(storageUploadService.reserveStaged(request));
    assertEquals(1L, blobRefCount(source.getBlobId()));
  }

  @Test
  void reuseRequiresMatchingBytesAndAnUnexpiredReadySource() {
    // An owned row is not proof until verified, and no longer proves possession after expiry.
    UUID userId = createUploadOwner();
    byte[] content = {1};
    String mediaType = "application/octet-stream";
    StorageUploadReserveRequestDTO request =
        reserveRequest("source.bin", mediaType, content.length, sha256Hex(content));
    StorageUploadPendingDTO source = pendingOf(storageUploadService.reserve(request, userId));
    UUID sourceId = UUID.fromString(source.getId());
    request.setReuseUploadId(sourceId);
    pendingOf(storageUploadService.reserve(request, userId));

    putUploadContent(source.getId(), content, mediaType);
    StorageUploadReadyDTO ready = readyOf(storageUploadService.complete(sourceId, userId));
    request.setSha256(sha256Hex(new byte[] {2}));
    pendingOf(storageUploadService.reserve(request, userId));
    request.setSha256(sha256Hex(content));
    request.setSizeBytes(2L);
    pendingOf(storageUploadService.reserve(request, userId));

    request.setSizeBytes(1L);
    backdateUpload(source.getId());
    pendingOf(storageUploadService.reserve(request, userId));
    assertEquals(1L, blobRefCount(ready.getBlobId()));
  }

  @Test
  void reuseRetriesImagePreviewWithoutBreakingReadyResult() throws Exception {
    // 免传预约也应在事务外幂等补生成上次失败的预览。
    UUID userId = createUploadOwner();
    byte[] content = tinyPng();
    StorageUploadReserveRequestDTO request =
        reserveRequest("tiny.png", "image/png", content.length, sha256Hex(content));
    StorageUploadDTO pending = storageUploadService.reserve(request, userId);
    putUploadContent(pending.getId(), content, "image/png");
    StorageUploadDTO first =
        storageUploadService.complete(UUID.fromString(pending.getId()), userId);
    UUID blobId = UUID.fromString(readyOf(first).getBlobId());

    doThrow(new IllegalStateException("preview failed"))
        .when(blobPreviewService)
        .ensurePreview(eq(blobId), eq("image/png"), any(ReadDeadline.class));
    request.setReuseUploadId(UUID.fromString(first.getId()));
    request.setFilename("tiny-copy.png");
    StorageUploadDTO duplicate =
        assertDoesNotThrow(() -> storageUploadService.reserve(request, userId));

    assertEquals(readyOf(first).getBlobId(), readyOf(duplicate).getBlobId());
    verify(blobPreviewService, times(2))
        .ensurePreview(eq(blobId), eq("image/png"), any(ReadDeadline.class));
  }

  @Test
  void reserveValidatesDeclarationsAndNormalizesSha256Case() throws Exception {
    assertValidation(() -> reserve("  ", "image/png", 1L, sha256Hex(new byte[] {1})), "filename");
    assertValidation(
        () -> reserve("a.png", "not-a-media-type", 1L, sha256Hex(new byte[] {1})), "mediaType");
    assertValidation(
        () -> reserve("a.png", "image/png", -1L, sha256Hex(new byte[] {1})), "sizeBytes");
    assertValidation(() -> reserve("a.png", "image/png", 1L, "xyz"), "sha256");
    StorageUploadReserveRequestDTO missingSize = new StorageUploadReserveRequestDTO();
    missingSize.setFilename("a.png");
    missingSize.setMediaType("image/png");
    missingSize.setSizeBytes(null);
    missingSize.setSha256(sha256Hex(new byte[] {1}));
    assertValidation(
        () ->
            storageUploadService.reserve(missingSize, StorageIntegrationSupport.createOwner(jdbc)),
        "sizeBytes");
    StorageUploadReserveRequestDTO missingImageMetadata = new StorageUploadReserveRequestDTO();
    missingImageMetadata.setFilename("a.png");
    missingImageMetadata.setMediaType("image/png");
    missingImageMetadata.setSizeBytes(1L);
    missingImageMetadata.setSha256(sha256Hex(new byte[] {1}));
    assertValidation(
        () ->
            storageUploadService.reserve(
                missingImageMetadata, StorageIntegrationSupport.createOwner(jdbc)),
        "all four");
    missingImageMetadata.setOriginalWidth(16);
    missingImageMetadata.setOriginalHeight(12);
    missingImageMetadata.setStoredHeight(12);
    assertValidation(
        () ->
            storageUploadService.reserve(
                missingImageMetadata, StorageIntegrationSupport.createOwner(jdbc)),
        "all four");

    missingImageMetadata.setStoredWidth(0);
    assertValidation(
        () ->
            storageUploadService.reserve(
                missingImageMetadata, StorageIntegrationSupport.createOwner(jdbc)),
        "must be positive");
    missingImageMetadata.setStoredWidth(17);
    assertValidation(
        () ->
            storageUploadService.reserve(
                missingImageMetadata, StorageIntegrationSupport.createOwner(jdbc)),
        "supported range");
    missingImageMetadata.setStoredWidth(16);
    missingImageMetadata.setOriginalWidth(4_000_000);
    assertValidation(
        () ->
            storageUploadService.reserve(
                missingImageMetadata, StorageIntegrationSupport.createOwner(jdbc)),
        "supported range");
    missingImageMetadata.setOriginalWidth(16);
    missingImageMetadata.setMediaType("image/svg+xml");
    assertValidation(
        () ->
            storageUploadService.reserve(
                missingImageMetadata, StorageIntegrationSupport.createOwner(jdbc)),
        "supported image MIME");

    byte[] content = new byte[] {7};
    StorageUploadDTO upload =
        reserve("case.png", " image/png ", content.length, sha256Hex(content).toUpperCase());
    assertEquals(
        "image/png", s3Presigner.records().get(0).contentType(), "media type must be normalized");
    String storedSha =
        jdbc.queryForObject(
            "select declared_sha256 from storage_upload where id = ?",
            String.class,
            UUID.fromString(upload.getId()));
    assertEquals(sha256Hex(content), storedSha, "sha256 must be stored lowercase");
  }

  // ------------------------------------------------------------------
  // complete
  // ------------------------------------------------------------------

  @Test
  void completeHappyPathMaterializesBlobWithProbedFacts() {
    byte[] content = "hello world".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("hello.txt", "text/plain", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "text/plain");

    StorageUploadReadyDTO ready =
        readyOf(
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))));

    BlobRow blob = blobRow(ready.getBlobId());
    assertEquals(sha256Hex(content), blob.sha256());
    assertEquals(content.length, blob.sizeBytes());
    assertEquals("text/plain", blob.mediaType());
    assertNull(blob.width(), "default probe records no dimensions");
    assertNull(blob.height());
    assertNull(blob.durationMs());
    assertEquals(1L, blob.refCount());
    assertEquals(StorageBlobState.ACTIVE, blob.state());

    String originalKey = StorageObjectKeys.blobOriginal(UUID.fromString(ready.getBlobId()));
    assertTrue(s3Storage.hasObject(originalKey), "complete must copy the original object");
    assertArrayEquals(content, s3Storage.objectBytes(originalKey));
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(pending.getId()))),
        "complete must delete the temp upload object");
  }

  @Test
  void completeProbesAndVerifiesBrowserUploadedImages() throws Exception {
    byte[] content = tinyPng();
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("scaled.png");
    request.setMediaType("image/png");
    request.setSizeBytes((long) content.length);
    request.setSha256(sha256Hex(content));
    request.setOriginalWidth(400);
    request.setOriginalHeight(300);
    request.setStoredWidth(16);
    request.setStoredHeight(12);
    StorageUploadPendingDTO pending =
        pendingOf(
            storageUploadService.reserve(request, StorageIntegrationSupport.createOwner(jdbc)));
    assertEquals(400, pending.getOriginalWidth());
    assertEquals(300, pending.getOriginalHeight());
    assertEquals(16, pending.getStoredWidth());
    assertEquals(12, pending.getStoredHeight());
    putUploadContent(pending.getId(), content, "image/png");

    StorageUploadReadyDTO ready =
        readyOf(
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))));

    assertEquals(400, ready.getOriginalWidth());
    assertEquals(16, ready.getStoredWidth());
    // storage_blob 仅保存服务端探针核实的存储对象宽高，绝不混入客户端声明的缩放前 originalWidth/Height。
    assertEquals(16L, blobRow(ready.getBlobId()).width());
    assertEquals(12L, blobRow(ready.getBlobId()).height());
    verify(mediaProbe).probe(any(), any(), any(ReadDeadline.class));
  }

  /** 完成与去重都按实际 JPEG 的显示尺寸核对，不接受未旋转的编码宽高。 */
  @Test
  void completeAndDedupeValidateJpegDisplayDimensions() throws Exception {
    byte[] content = TestImages.jpeg(16, 12, 6);
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("rotated.jpg");
    request.setMediaType("image/jpeg");
    request.setSizeBytes((long) content.length);
    request.setSha256(sha256Hex(content));
    request.setOriginalWidth(12);
    request.setOriginalHeight(16);
    request.setStoredWidth(16);
    request.setStoredHeight(12);
    StorageUploadPendingDTO wrong =
        pendingOf(
            storageUploadService.reserve(request, StorageIntegrationSupport.createOwner(jdbc)));
    putUploadContent(wrong.getId(), content, "image/jpeg");
    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(wrong.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(wrong.getId()))),
        "dimensions");

    request.setStoredWidth(12);
    request.setStoredHeight(16);
    UUID userId = createUploadOwner();
    StorageUploadPendingDTO pending = pendingOf(storageUploadService.reserve(request, userId));
    putUploadContent(pending.getId(), content, "image/jpeg");
    StorageUploadReadyDTO ready =
        readyOf(storageUploadService.complete(UUID.fromString(pending.getId()), userId));
    BlobRow blob = blobRow(ready.getBlobId());
    assertEquals(12L, blob.width());
    assertEquals(16L, blob.height());
    request.setReuseUploadId(UUID.fromString(ready.getId()));
    assertEquals(
        ready.getBlobId(), readyOf(storageUploadService.reserve(request, userId)).getBlobId());

    request.setStoredWidth(16);
    request.setStoredHeight(12);
    assertStorageVerification(() -> storageUploadService.reserve(request, userId), "dimensions");
  }

  /** 旋转 HEIC 只有真实 MIME 与主图显示尺寸可完成并命中去重。 */
  @Test
  void completeAndDedupeValidateHeicPrimaryDisplayDimensions() throws Exception {
    byte[] content;
    try (InputStream input = getClass().getResourceAsStream("media/rotated.heic")) {
      assertNotNull(input);
      content = input.readAllBytes();
    }
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("rotated.heic");
    request.setSizeBytes((long) content.length);
    request.setSha256(sha256Hex(content));
    request.setOriginalWidth(40);
    request.setOriginalHeight(80);
    request.setStoredWidth(40);
    request.setStoredHeight(80);
    request.setMediaType("image/heif");
    StorageUploadPendingDTO wrongMime =
        pendingOf(
            storageUploadService.reserve(request, StorageIntegrationSupport.createOwner(jdbc)));
    putUploadContent(wrongMime.getId(), content, "image/heif");
    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(wrongMime.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(wrongMime.getId()))),
        "MIME type");

    request.setMediaType("image/heic");
    request.setStoredWidth(80);
    request.setStoredHeight(40);
    StorageUploadPendingDTO wrongSize =
        pendingOf(
            storageUploadService.reserve(request, StorageIntegrationSupport.createOwner(jdbc)));
    putUploadContent(wrongSize.getId(), content, "image/heic");
    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(wrongSize.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(wrongSize.getId()))),
        "dimensions");

    request.setStoredWidth(40);
    request.setStoredHeight(80);
    UUID userId = createUploadOwner();
    StorageUploadPendingDTO pending = pendingOf(storageUploadService.reserve(request, userId));
    putUploadContent(pending.getId(), content, "image/heic");
    StorageUploadReadyDTO ready =
        readyOf(storageUploadService.complete(UUID.fromString(pending.getId()), userId));
    BlobRow blob = blobRow(ready.getBlobId());
    assertEquals(40L, blob.width());
    assertEquals(80L, blob.height());
    request.setReuseUploadId(UUID.fromString(ready.getId()));
    assertEquals(
        ready.getBlobId(), readyOf(storageUploadService.reserve(request, userId)).getBlobId());

    request.setStoredWidth(80);
    request.setStoredHeight(40);
    assertStorageVerification(() -> storageUploadService.reserve(request, userId), "dimensions");
  }

  @Test
  void completeRejectsBrowserImageWithSpoofedMimeOrStoredDimensions() throws Exception {
    // 伪造图片 MIME：把纯文本字节伪装成 PNG 上传，不得写入全局去重 storage_blob。
    byte[] fakePng = "not-an-image".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO spoofedMime =
        reserve("spoof.png", "image/png", fakePng.length, sha256Hex(fakePng));
    putUploadContent(spoofedMime.getId(), fakePng, "image/png");
    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(spoofedMime.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(spoofedMime.getId()))),
        "MIME type");
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));

    // 伪造存储宽高：真实对象是 16x12 PNG，但客户端谎报 storedWidth=2x2，必须以 STORAGE_VERIFICATION 拒绝。
    byte[] realPng = tinyPng();
    StorageUploadReserveRequestDTO wrongDimsRequest = new StorageUploadReserveRequestDTO();
    wrongDimsRequest.setFilename("wrong-dims.png");
    wrongDimsRequest.setMediaType("image/png");
    wrongDimsRequest.setSizeBytes((long) realPng.length);
    wrongDimsRequest.setSha256(sha256Hex(realPng));
    wrongDimsRequest.setOriginalWidth(2);
    wrongDimsRequest.setOriginalHeight(2);
    wrongDimsRequest.setStoredWidth(2);
    wrongDimsRequest.setStoredHeight(2);
    StorageUploadDTO wrongDims =
        storageUploadService.reserve(wrongDimsRequest, StorageIntegrationSupport.createOwner(jdbc));
    putUploadContent(wrongDims.getId(), realPng, "image/png");
    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(wrongDims.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(wrongDims.getId()))),
        "dimensions");
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));

    // 即使持有原件，免传也不能将已有的非图片 Blob 声明为图片。
    UUID userId = createUploadOwner();
    byte[] textBytes = "plain-blob".getBytes(StandardCharsets.UTF_8);
    StorageUploadReserveRequestDTO request =
        reserveRequest(
            "plain.bin", "application/octet-stream", textBytes.length, sha256Hex(textBytes));
    StorageUploadDTO plain = storageUploadService.reserve(request, userId);
    putUploadContent(plain.getId(), textBytes, "application/octet-stream");
    storageUploadService.complete(UUID.fromString(plain.getId()), userId);
    StorageUploadReserveRequestDTO disguise =
        reserveRequest("disguise.png", "image/png", textBytes.length, sha256Hex(textBytes));
    disguise.setReuseUploadId(UUID.fromString(plain.getId()));
    assertStorageVerification(() -> storageUploadService.reserve(disguise, userId), "MIME type");
  }

  @Test
  void completeRejectsMismatchedFactsOfBlobCreatedAfterReservation() throws Exception {
    byte[] content = tinyPng();
    String sha = sha256Hex(content);
    StorageUploadDTO pending = reserve("image.png", "image/png", content.length, sha);
    putUploadContent(pending.getId(), content, "image/png");

    // 模拟预约后另一事务提交了相同摘要、但与本次探针不符的媒体事实。
    UUID existingId = UUID.randomUUID();
    jdbc.update(
        "insert into storage_blob (id, sha256, size_bytes, media_type, width, height, ref_count)"
            + " values (?, ?, ?, 'image/png', 1, 1, 1)",
        existingId,
        sha,
        content.length);

    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))),
        "dimensions");
    assertNull(uploadBlobId(pending.getId()));
    assertEquals(1L, blobRefCount(existingId.toString()), "the failed retain must roll back");
  }

  @Test
  void completeGeneratesImagePreviewAndToleratesGeneratorFailureOnRetry() throws Exception {
    // 图片 Blob 绑定后立即生成 webp 预览；重试时生成器失败也不得破坏 READY 幂等结果。
    byte[] content = tinyPng();
    StorageUploadDTO pending = reserve("tiny.png", "image/png", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "image/png");

    StorageUploadDTO first =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    UUID blobId = UUID.fromString(readyOf(first).getBlobId());
    verify(blobPreviewService).ensurePreview(eq(blobId), eq("image/png"), any(ReadDeadline.class));

    doThrow(new IllegalStateException("preview failed"))
        .when(blobPreviewService)
        .ensurePreview(eq(blobId), eq("image/png"), any(ReadDeadline.class));
    StorageUploadDTO second =
        assertDoesNotThrow(
            () ->
                storageUploadService.complete(
                    UUID.fromString(pending.getId()),
                    StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))));

    assertEquals(readyOf(first).getBlobId(), readyOf(second).getBlobId());
    verify(blobPreviewService, times(2))
        .ensurePreview(eq(blobId), eq("image/png"), any(ReadDeadline.class));
  }

  @Test
  void completeRejectsChecksumMismatchAndKeepsPending() {
    byte[] declared = new byte[] {1, 2, 3};
    StorageUploadDTO pending =
        reserve("bad.bin", "application/octet-stream", 3, sha256Hex(declared));
    putUploadContent(pending.getId(), new byte[] {9, 9, 9}, "application/octet-stream");

    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))),
        "checksum");

    assertNull(uploadBlobId(pending.getId()), "mismatch must keep the upload PENDING");
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));
  }

  @Test
  void completeRejectsSizeMismatch() {
    byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("size.bin", "application/octet-stream", 5, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");

    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))),
        "size mismatch");
    assertNull(uploadBlobId(pending.getId()));
  }

  @Test
  void completeRejectsMissingObject() {
    StorageUploadDTO pending =
        reserve("void.bin", "application/octet-stream", 1, sha256Hex(new byte[] {1}));
    assertStorageVerification(
        () ->
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))),
        "object not found");
  }

  @Test
  void completeUnknownUploadThrowsNotFound() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                storageUploadService.complete(
                    UUID.randomUUID(), StorageIntegrationSupport.ownerOf(jdbc, UUID.randomUUID())));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("upload", error.resource());
  }

  /** 测试意图：绑定提交后的临时对象删除是尽力而为 —— 一次性删除失败不得否定已提交的 READY，遗留对象由上传行的过期/清理路径回收。 */
  @Test
  void completeKeepsReadyWhenPostCommitCleanupFails() {
    byte[] content = "keep-ready".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("keep-ready.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    String tempKey = StorageObjectKeys.uploadOriginal(UUID.fromString(pending.getId()));
    s3Storage.failNextDelete(tempKey, new IllegalStateException("temporary delete failure"));

    StorageUploadReadyDTO ready =
        readyOf(
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))));

    assertEquals(1L, blobRefCount(ready.getBlobId()));
    assertTrue(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(UUID.fromString(ready.getBlobId()))),
        "binding must still materialize the final object");
    assertTrue(
        s3Storage.hasObject(tempKey), "failed cleanup must leave the object for the sweeper");

    // 耐久锚点仍在：显式删除上传后，临时对象由清理路径幂等回收。
    storageUploadService.delete(UUID.fromString(ready.getId()));
    assertEquals(1, storageUploadService.expireOnce());
    assertFalse(
        s3Storage.hasObject(tempKey), "the upload row facts must drive later object cleanup");
  }

  @Test
  void completeIsIdempotentOnRetry() {
    byte[] content = "retry".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("retry.txt", "text/plain", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "text/plain");

    StorageUploadDTO first =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    StorageUploadDTO second =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));

    assertInstanceOf(StorageUploadReadyDTO.class, first);
    assertInstanceOf(StorageUploadReadyDTO.class, second);
    assertEquals(readyOf(first).getBlobId(), readyOf(second).getBlobId());
    assertEquals(
        1L, blobRefCount(readyOf(first).getBlobId()), "retry must not double-count references");
    assertEquals(1, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));
  }

  @Test
  void completeAfterDbFailureCrashWindowMaterializesFinalObjectBeforeBind() {
    byte[] content = "crash".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("crash.bin", "application/octet-stream", content.length, sha256Hex(content));
    UUID uploadUuid = UUID.fromString(pending.getId());
    putUploadContent(pending.getId(), content, "application/octet-stream");
    // 模拟 complete 在预复制最终对象后、DB 事务提交前失败：临时对象与候选对象都在，行仍 PENDING。
    UUID candidateUuid = candidateBlobIdOf(pending.getId());
    s3Storage.putDirect(
        StorageObjectKeys.blobOriginal(candidateUuid), content, "application/octet-stream");
    assertNull(uploadBlobId(pending.getId()), "crash window must leave the upload PENDING");

    StorageUploadDTO ready =
        storageUploadService.complete(
            uploadUuid, StorageIntegrationSupport.ownerOf(jdbc, uploadUuid));

    assertInstanceOf(StorageUploadReadyDTO.class, ready);
    assertEquals(
        candidateUuid.toString(),
        readyOf(ready).getBlobId(),
        "crash-window retry must bind the pre-copied candidate");
    assertTrue(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateUuid)),
        "final object must exist before the DB references it");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(uploadUuid)),
        "temp object must be cleaned after bind");
    assertNoActiveBlobReferencesMissingObject();
  }

  @Test
  void dedupLoserCleansUnusedCandidateObject() {
    byte[] content = "loser".getBytes(StandardCharsets.UTF_8);
    String sha = sha256Hex(content);
    StorageUploadDTO first =
        reserve("loser-a.bin", "application/octet-stream", content.length, sha);
    StorageUploadDTO second =
        reserve("loser-b.bin", "application/octet-stream", content.length, sha);
    putUploadContent(first.getId(), content, "application/octet-stream");
    putUploadContent(second.getId(), content, "application/octet-stream");
    UUID secondCandidate = candidateBlobIdOf(second.getId());
    // 模拟 second 此前 complete 预复制过候选对象（含未来媒体集成可能生成的候选预览）。
    s3Storage.putDirect(StorageObjectKeys.blobPreview(secondCandidate), content, "image/webp");

    StorageUploadDTO readyFirst =
        storageUploadService.complete(
            UUID.fromString(first.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(first.getId())));
    StorageUploadDTO readySecond =
        storageUploadService.complete(
            UUID.fromString(second.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(second.getId())));

    assertEquals(
        readyOf(readyFirst).getBlobId(),
        readyOf(readySecond).getBlobId(),
        "both must dedup to one blob");
    assertEquals(
        UUID.fromString(readyOf(readyFirst).getBlobId()),
        candidateBlobIdOf(first.getId()),
        "the first completer wins with its candidate");
    assertTrue(
        s3Storage.hasObject(
            StorageObjectKeys.blobOriginal(UUID.fromString(readyOf(readyFirst).getBlobId()))));
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(secondCandidate)),
        "dedup loser's unused candidate object must be cleaned");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobPreview(secondCandidate)),
        "dedup loser's unused candidate preview must be cleaned");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(second.getId()))),
        "dedup loser's temp object must be cleaned");
    assertNoActiveBlobReferencesMissingObject();
  }

  @Test
  void concurrentCompletesOfSamePendingUploadRetainExistingBlobExactlyOnce() throws Exception {
    byte[] content = "same-upload".getBytes(StandardCharsets.UTF_8);
    // 已有 ACTIVE blob（首传持有 1 个引用）。
    String existingBlobId = completeFirstUpload(content);
    // 同一内容的 PENDING 上传：两个线程并发 complete 它。
    StorageUploadDTO pending =
        reserve("once.bin", "application/octet-stream", content.length, sha256Hex(content));
    UUID uploadUuid = UUID.fromString(pending.getId());
    putUploadContent(pending.getId(), content, "application/octet-stream");
    // 模拟此前 complete 预复制过候选对象（含未来媒体集成可能生成的候选预览）。
    UUID candidateUuid = candidateBlobIdOf(pending.getId());
    s3Storage.putDirect(
        StorageObjectKeys.blobOriginal(candidateUuid), content, "application/octet-stream");
    s3Storage.putDirect(StorageObjectKeys.blobPreview(candidateUuid), content, "image/webp");

    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<StorageUploadDTO> a =
          executor.submit(
              () -> {
                start.await(30, TimeUnit.SECONDS);
                return storageUploadService.complete(
                    uploadUuid, StorageIntegrationSupport.ownerOf(jdbc, uploadUuid));
              });
      Future<StorageUploadDTO> b =
          executor.submit(
              () -> {
                start.await(30, TimeUnit.SECONDS);
                return storageUploadService.complete(
                    uploadUuid, StorageIntegrationSupport.ownerOf(jdbc, uploadUuid));
              });
      start.countDown();

      StorageUploadDTO readyA = a.get(30, TimeUnit.SECONDS);
      StorageUploadDTO readyB = b.get(30, TimeUnit.SECONDS);
      assertInstanceOf(StorageUploadReadyDTO.class, readyA);
      assertInstanceOf(StorageUploadReadyDTO.class, readyB);
      assertEquals(
          existingBlobId, readyOf(readyA).getBlobId(), "both must resolve to the existing blob");
      assertEquals(existingBlobId, readyOf(readyB).getBlobId());
    } finally {
      executor.shutdownNow();
    }

    assertEquals(
        2L,
        blobRefCount(existingBlobId),
        "one bound upload must add exactly one owner reference, never two");
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_blob where ref_count > 0", Integer.class));
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateBlobIdOf(pending.getId()))),
        "the never-bound candidate object must be cleaned");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobPreview(candidateBlobIdOf(pending.getId()))),
        "the never-bound candidate preview must be cleaned");
    assertNoActiveBlobReferencesMissingObject();
  }

  @Test
  void concurrentExpireSweepersDoNotDoubleProcessOrRelease() throws Exception {
    byte[] content = "sweepy".getBytes(StandardCharsets.UTF_8);
    String sha = sha256Hex(content);
    // 11 个 READY 上传提交相同字节后持有同一 Blob，10 个 PENDING 各占唯一内容。
    StorageUploadDTO first =
        reserve("sweep-first.bin", "application/octet-stream", content.length, sha);
    putUploadContent(first.getId(), content, "application/octet-stream");
    storageUploadService.complete(
        UUID.fromString(first.getId()),
        StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(first.getId())));
    List<String> uploadIds = new ArrayList<>();
    uploadIds.add(first.getId());
    for (int i = 0; i < 10; i++) {
      StorageUploadDTO pending =
          reserve(
              "sweep-p-" + i + ".bin",
              "application/octet-stream",
              1,
              sha256Hex(new byte[] {(byte) i}));
      putUploadContent(pending.getId(), new byte[] {(byte) i}, "application/octet-stream");
      uploadIds.add(pending.getId());
      StorageUploadDTO hit =
          uploadAndComplete("sweep-r-" + i + ".bin", "application/octet-stream", content);
      uploadIds.add(hit.getId());
    }
    // 全部建好后统一回拨过期时间，避免准备数据时提前进入过期状态。
    for (String id : uploadIds) {
      backdateUpload(id);
    }
    String blobId = readyBlobIdOf(first.getId());
    assertEquals(11L, blobRefCount(blobId), "11 READY uploads must hold 11 references");

    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    int processedA;
    int processedB;
    try {
      Future<Integer> a =
          executor.submit(
              () -> {
                start.await(30, TimeUnit.SECONDS);
                return storageUploadService.expireOnce();
              });
      Future<Integer> b =
          executor.submit(
              () -> {
                start.await(30, TimeUnit.SECONDS);
                return storageUploadService.expireOnce();
              });
      start.countDown();
      processedA = a.get(30, TimeUnit.SECONDS);
      processedB = b.get(30, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    assertEquals(
        21 - (processedA + processedB),
        jdbc.queryForObject("select count(*) from storage_upload", Integer.class),
        "each processed row must be finalized exactly once; a lock-busy row must stay for the next round");
    // 后台维护的语义：反复回收直到排空（本轮锁忙跳过的行会在后续轮次被继续处理）。
    int drained = 0;
    int round;
    while ((round = storageUploadService.expireOnce()) > 0) {
      drained += round;
    }
    assertEquals(
        21,
        processedA + processedB + drained,
        "every expired row must be cleaned exactly once across rounds");
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
    storageBlobManager.sweepDeleting();
    assertEquals(
        0,
        jdbc.queryForObject("select count(*) from storage_blob", Integer.class),
        "all 11 references must be released exactly once and the blob cleaned once");
    assertFalse(s3Storage.hasObject(StorageObjectKeys.blobOriginal(UUID.fromString(blobId))));
  }

  /**
   * 测试意图：后台清理绝不能删除正在 complete 写窗口内的证据。
   *
   * <p>complete 已通过校验并持锁执行对象复制时，把上传行改成过期状态（后台清理此时「想」清理它），随后触发的回收必须整轮跳过该行：不 claim、不删临时对象、
   * 不删行。complete 完成后（因行已过期而在 bind 处 fail-closed）上传行仍是耐久锚点，后台才能在锁内把临时对象、候选对象与行一起清掉 —— 不存在「行已被删、 copy
   * 落盘成孤儿」的交错。
   */
  @Test
  void maintenanceSkipsUploadWhoseCompleteHoldsTheOperationLock() throws Exception {
    byte[] content = "lock-interleaved".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("locked.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    UUID uploadId = UUID.fromString(pending.getId());
    UUID candidateId = candidateBlobIdOf(pending.getId());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);

    CountDownLatch copyEntered = new CountDownLatch(1);
    CountDownLatch copyRelease = new CountDownLatch(1);
    s3Storage.setNetworkCallObserver(
        call -> {
          if ("copyObject".equals(call.operation())) {
            copyEntered.countDown();
            awaitQuietly(copyRelease);
          }
        });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<StorageUploadDTO> completing =
          executor.submit(
              () ->
                  storageUploadService.complete(
                      uploadId, StorageIntegrationSupport.ownerOf(jdbc, uploadId)));
      assertTrue(
          copyEntered.await(30, TimeUnit.SECONDS),
          "complete must reach the S3 copy while holding the upload operation lock");
      // complete 仍持锁：把行改成过期事实，后台清理拿到候选也必须跳过。
      backdateUpload(pending.getId());

      assertEquals(0, storageUploadService.expireOnce(), "a lock-busy upload must be skipped");
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from storage_upload where id = ?", Integer.class, uploadId),
          "the upload row must survive as the durable anchor");
      assertNull(
          jdbc.queryForObject(
              "select cleanup_lease_token from storage_upload where id = ?",
              String.class,
              uploadId),
          "a skipped upload must not be claimed");
      assertTrue(s3Storage.hasObject(tempKey), "temp object must survive the write window");

      copyRelease.countDown();
      ExecutionException failure =
          assertThrows(
              ExecutionException.class,
              () -> completing.get(30, TimeUnit.SECONDS),
              "an upload that expired mid-write must fail closed instead of binding");
      assertStorageVerificationCause(failure);
    } finally {
      executor.shutdownNow();
    }

    // 写窗口结束后：失败只留下耐久锚点（行 + 已落盘候选对象），清理永远由后台在锁内完成。
    assertEquals(1, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
    assertTrue(s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateId)));
    assertEquals(1, storageUploadService.expireOnce());
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));
    assertEquals(0, s3Storage.objectCount(), "no candidate or temp object may be orphaned");
    assertNoActiveBlobReferencesMissingObject();
  }

  /** 测试意图：显式 delete（只标记 cleanup request 的短事务路径）与 complete 写窗口交错时，清理同样只能在写窗口结束后删证据。 */
  @Test
  void cleanupRequestedDuringCompleteWriteWindowKeepsDurableAnchorUntilMaintenanceRuns()
      throws Exception {
    byte[] content = "cleanup-interleaved".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve(
            "cleanup-locked.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    UUID uploadId = UUID.fromString(pending.getId());
    UUID candidateId = candidateBlobIdOf(pending.getId());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);

    CountDownLatch copyEntered = new CountDownLatch(1);
    CountDownLatch copyRelease = new CountDownLatch(1);
    s3Storage.setNetworkCallObserver(
        call -> {
          if ("copyObject".equals(call.operation())) {
            copyEntered.countDown();
            awaitQuietly(copyRelease);
          }
        });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<StorageUploadDTO> completing =
          executor.submit(
              () ->
                  storageUploadService.complete(
                      uploadId, StorageIntegrationSupport.ownerOf(jdbc, uploadId)));
      assertTrue(copyEntered.await(30, TimeUnit.SECONDS));
      // 消费方在写窗口内标记 cleanup request（不碰对象 I/O）：行立刻成为清理候选。
      storageUploadService.delete(uploadId);

      assertEquals(0, storageUploadService.expireOnce(), "a lock-busy upload must be skipped");
      assertNull(
          jdbc.queryForObject(
              "select cleanup_lease_token from storage_upload where id = ?",
              String.class,
              uploadId),
          "the skipped upload keeps only the durable cleanup request");
      assertTrue(s3Storage.hasObject(tempKey));

      copyRelease.countDown();
      ExecutionException failure =
          assertThrows(
              ExecutionException.class,
              () -> completing.get(30, TimeUnit.SECONDS),
              "cleanup was requested during the write window; complete must fail closed");
      assertStorageVerificationCause(failure);
    } finally {
      executor.shutdownNow();
    }

    assertTrue(s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateId)));
    assertEquals(1, storageUploadService.expireOnce());
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
    assertEquals(0, s3Storage.objectCount(), "the never-bound candidate object must be cleaned");
    assertNoActiveBlobReferencesMissingObject();
  }

  /**
   * 测试意图：真实 Spring 上下文必须装配由 {@code JdbcConnectionDetails} 派生的 PostgreSQL 操作锁（不是测试替身），并且该 bean 的
   * 会话锁语义与有界并发物理连接准入在容器内真实生效。
   */
  @Test
  void uploadOperationLockIsWiredToRealPostgresSessions() {
    assertInstanceOf(StorageUploadOperationLock.class, storageUploadOperationLock);
    UUID uploadId = UUID.randomUUID();
    try (StorageUploadOperationLock.Handle held = storageUploadOperationLock.tryAcquire(uploadId)) {
      assertNotNull(held, "a free upload key must be acquired through the wired bean");
      assertNull(storageUploadOperationLock.tryAcquire(uploadId));
    }
    try (StorageUploadOperationLock.Handle again =
        storageUploadOperationLock.tryAcquire(uploadId)) {
      assertNotNull(again, "closing the handle must release the session lock");
    }

    int limit = StorageUploadOperationLock.DEFAULT_MAX_CONCURRENT_CONNECTIONS;
    long salt = UUID.randomUUID().getMostSignificantBits();
    List<StorageUploadOperationLock.Handle> heldHandles = new ArrayList<>(limit);
    try {
      for (int i = 0; i < limit; i++) {
        StorageUploadOperationLock.Handle handle =
            storageUploadOperationLock.tryAcquire(new UUID(salt, i));
        assertNotNull(handle, "wired bean must admit up to default concurrent lock limit");
        heldHandles.add(handle);
      }
      assertNull(
          storageUploadOperationLock.tryAcquire(new UUID(salt, limit)),
          "wired bean must reject tryAcquire once bounded lock connections are saturated");
    } finally {
      for (StorageUploadOperationLock.Handle handle : heldHandles) {
        handle.close();
      }
    }
    try (StorageUploadOperationLock.Handle recovered =
        storageUploadOperationLock.tryAcquire(new UUID(salt, limit))) {
      assertNotNull(recovered, "closing handles must restore wired bean admission capacity");
    }
  }

  /** 让 S3 调用线程在测试控制的交错点上等待；超时即失败，避免无限挂起。 */
  private static void awaitQuietly(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for the storage interleaving latch");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }

  @Test
  void concurrentCompletesDedupIntoSingleActiveBlob() throws Exception {
    byte[] content = "dedup me".getBytes(StandardCharsets.UTF_8);
    String sha = sha256Hex(content);
    StorageUploadDTO first =
        reserve("dedup-a.bin", "application/octet-stream", content.length, sha);
    StorageUploadDTO second =
        reserve("dedup-b.bin", "application/octet-stream", content.length, sha);
    putUploadContent(first.getId(), content, "application/octet-stream");
    putUploadContent(second.getId(), content, "application/octet-stream");

    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<StorageUploadDTO> a =
          executor.submit(
              () -> {
                start.await(30, TimeUnit.SECONDS);
                return storageUploadService.complete(
                    UUID.fromString(first.getId()),
                    StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(first.getId())));
              });
      Future<StorageUploadDTO> b =
          executor.submit(
              () -> {
                start.await(30, TimeUnit.SECONDS);
                return storageUploadService.complete(
                    UUID.fromString(second.getId()),
                    StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(second.getId())));
              });
      start.countDown();

      StorageUploadDTO readyA = a.get(30, TimeUnit.SECONDS);
      StorageUploadDTO readyB = b.get(30, TimeUnit.SECONDS);
      assertInstanceOf(StorageUploadReadyDTO.class, readyA);
      assertInstanceOf(StorageUploadReadyDTO.class, readyB);
      assertEquals(
          readyOf(readyA).getBlobId(),
          readyOf(readyB).getBlobId(),
          "both uploads must resolve to one blob");
    } finally {
      executor.shutdownNow();
    }

    assertEquals(
        1,
        jdbc.queryForObject("select count(*) from storage_blob where ref_count > 0", Integer.class),
        "concurrent completes must dedup to a single ACTIVE blob");
    assertEquals(
        2L,
        blobRefCount(readyBlobIdOf(first.getId())),
        "both READY uploads must be counted as references");
    assertTrue(
        s3Storage.hasObject(
            StorageObjectKeys.blobOriginal(UUID.fromString(readyBlobIdOf(first.getId())))),
        "dedup winner's blob object must exist");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(first.getId()))));
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(second.getId()))));
    // 去重胜方的候选对象即最终对象必须保留，落败方的候选对象必须被清理（并发下胜者不确定）。
    UUID firstCandidate = candidateBlobIdOf(first.getId());
    UUID secondCandidate = candidateBlobIdOf(second.getId());
    UUID blobUuid = UUID.fromString(readyBlobIdOf(first.getId()));
    assertTrue(
        blobUuid.equals(firstCandidate) || blobUuid.equals(secondCandidate),
        "the resolved blob must be one of the two candidates");
    UUID winnerCandidate = blobUuid.equals(firstCandidate) ? firstCandidate : secondCandidate;
    UUID loserCandidate = blobUuid.equals(firstCandidate) ? secondCandidate : firstCandidate;
    assertTrue(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(winnerCandidate)),
        "dedup winner's candidate object must be kept");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(loserCandidate)),
        "dedup loser's unused candidate object must be cleaned");
    assertNoActiveBlobReferencesMissingObject();
  }

  // ------------------------------------------------------------------
  // retain / release primitives
  // ------------------------------------------------------------------

  @Test
  void retainAndReleaseDriveRefCountAndDeletingCleanup() {
    byte[] content = "lifecycle".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("lifecycle.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    StorageUploadDTO ready =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    UUID blobUuid = UUID.fromString(readyOf(ready).getBlobId());

    StorageBlob retained = tx.execute(status -> storageBlobManager.retain(blobUuid));
    assertEquals(2L, retained.getRefCount());
    assertEquals(2L, blobRefCount(readyOf(ready).getBlobId()));

    boolean releasedOnce = tx.execute(status -> storageBlobManager.release(blobUuid));
    assertTrue(releasedOnce);
    assertEquals(1L, blobRefCount(readyOf(ready).getBlobId()));

    // 生产顺序：owner（upload 行）先删除，再释放最后一个引用；FK RESTRICT 禁止反向顺序。
    storageUploadService.delete(UUID.fromString(ready.getId()));
    assertEquals(
        StorageBlobState.DELETING,
        blobRow(readyOf(ready).getBlobId()).state(),
        "commit must only persist DELETING and wake background maintenance");
    assertEquals(1, storageUploadService.expireOnce(), "upload cleanup must precede blob sweep");
    storageBlobManager.sweepDeleting();

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_blob where id = ?", Integer.class, blobUuid),
        "release to zero must mark DELETING and remove the row afterCommit");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(blobUuid)),
        "original object must be deleted after commit");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobPreview(blobUuid)),
        "preview object must be deleted after commit");
  }

  /** 测试意图：DELETE 已立即释放引用，但 upload 行仍引用着 DELETING blob，清扫必须整轮跳过且不产生 warn、对象删除或清理登记。 */
  @Test
  void sweepDeletingSkipsBlobStillReferencedByUploadRow() {
    byte[] content = "sweep".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("sweep.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    StorageUploadDTO ready =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    UUID uploadId = UUID.fromString(ready.getId());
    UUID blobUuid = UUID.fromString(readyOf(ready).getBlobId());
    String originalKey = StorageObjectKeys.blobOriginal(blobUuid);
    String previewKey = StorageObjectKeys.blobPreview(blobUuid);

    // 生产 DELETE 顺序：同一短事务先标记清理再立即释放引用；上传行留到 finalize（FK RESTRICT 禁止先删 blob 行）。
    storageUploadService.delete(uploadId);
    assertEquals(0L, blobRefCount(blobUuid.toString()));
    assertEquals(StorageBlobState.DELETING, blobRow(blobUuid.toString()).state());
    assertEquals(blobUuid, uploadBlobId(ready.getId()), "upload row must still reference the blob");

    s3Storage.clearNetworkCalls();
    Logger logger = (Logger) LoggerFactory.getLogger(StorageBlobManager.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    int swept;
    try {
      swept = storageBlobManager.sweepDeleting();
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }

    assertEquals(0, swept, "a blob still referenced by an upload row must not be swept");
    assertTrue(
        logs.list.isEmpty(),
        "skipping must not report a failed sweep: "
            + logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
    assertEquals(
        StorageBlobState.DELETING,
        blobRow(blobUuid.toString()).state(),
        "the skipped DELETING row must stay for a later sweep");
    assertTrue(s3Storage.hasObject(originalKey), "a skipped blob must keep its object");
    assertFalse(
        s3Storage.networkCalls().stream().anyMatch(call -> call.operation().equals("deleteObject")),
        "a skipped blob must not attempt object deletion: " + s3Storage.networkCalls());
    assertFalse(
        hasObjectCleanupRecord(originalKey), "a skipped blob must not register object cleanup");
    assertFalse(hasObjectCleanupRecord(previewKey));

    // upload 行 finalize（claim 已冻结后续绑定）之后，后续清扫才删对象并删行。
    assertEquals(1, storageUploadService.expireOnce(), "upload cleanup must precede blob sweep");
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?", Integer.class, uploadId),
        "the owner row must be finalized before the blob can be swept");
    assertEquals(
        1, storageBlobManager.sweepDeleting(), "sweep must clean up once the owner is gone");
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_blob where id = ?", Integer.class, blobUuid));
    assertFalse(s3Storage.hasObject(originalKey));
    assertTrue(
        hasObjectCleanupRecord(originalKey),
        "the durable tombstone must be registered before the blob row is removed");
  }

  @Test
  void sweepDeletingRetriesAfterObjectDeleteFailure() {
    byte[] content = "object-retry".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("object-retry.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    StorageUploadDTO ready =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    UUID blobId = UUID.fromString(readyOf(ready).getBlobId());
    storageUploadService.delete(UUID.fromString(ready.getId()));
    assertEquals(1, storageUploadService.expireOnce(), "upload cleanup must precede blob sweep");
    String originalKey = StorageObjectKeys.blobOriginal(blobId);
    s3Storage.failNextDelete(originalKey, new IllegalStateException("temporary delete failure"));

    assertEquals(0, storageBlobManager.sweepDeleting());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_blob where id = ? and ref_count = 0",
            Integer.class,
            blobId),
        "object failure must keep the durable DELETING fact");
    assertTrue(s3Storage.hasObject(originalKey));

    assertEquals(1, storageBlobManager.sweepDeleting());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_blob where id = ?", Integer.class, blobId));
    assertFalse(s3Storage.hasObject(originalKey));
  }

  @Test
  void releaseOnMissingOrDeletingIsIdempotentFalse() {
    boolean unknownReleased = tx.execute(status -> storageBlobManager.release(UUID.randomUUID()));
    assertFalse(unknownReleased, "release of an unknown blob must be idempotent false");

    UUID deletingBlob = insertRawBlob(0L);
    boolean deletingReleased = tx.execute(status -> storageBlobManager.release(deletingBlob));
    assertFalse(deletingReleased, "release of a DELETING blob must be idempotent false");
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_blob where id = ? and ref_count = 0",
            Integer.class,
            deletingBlob),
        "idempotent release must not mutate the DELETING row");
  }

  @Test
  void retainOnMissingOrDeletingThrowsNotFound() {
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> tx.execute(status -> storageBlobManager.retain(UUID.randomUUID())))
            .code());

    UUID deletingBlob = insertRawBlob(0L);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> tx.execute(status -> storageBlobManager.retain(deletingBlob)))
            .code());
  }

  // ------------------------------------------------------------------
  // expiry
  // ------------------------------------------------------------------

  @Test
  void expirePendingDeletesObjectThenRow() {
    StorageUploadDTO pending =
        reserve("stale.bin", "application/octet-stream", 3, sha256Hex(new byte[] {1, 2, 3}));
    putUploadContent(pending.getId(), new byte[] {1, 2, 3}, "application/octet-stream");
    // 模拟 complete 在预复制候选对象后、DB 事务提交前崩溃：候选对象残留。
    UUID candidateUuid = candidateBlobIdOf(pending.getId());
    s3Storage.putDirect(
        StorageObjectKeys.blobOriginal(candidateUuid),
        new byte[] {1, 2, 3},
        "application/octet-stream");
    s3Storage.putDirect(
        StorageObjectKeys.blobPreview(candidateUuid), new byte[] {1, 2, 3}, "image/webp");
    backdateUpload(pending.getId());

    assertEquals(1, storageUploadService.expireOnce());

    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(pending.getId()))),
        "PENDING expiry must delete the temp object first");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateUuid)),
        "PENDING expiry must also clean the unused candidate object");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobPreview(candidateUuid)),
        "PENDING expiry must also clean the unused candidate preview");
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?",
            Integer.class,
            UUID.fromString(pending.getId())),
        "PENDING expiry must remove the row after the object");
  }

  @Test
  void expireReadyDeletesUploadAndReleasesBlob() {
    byte[] content = "expiry".getBytes(StandardCharsets.UTF_8);
    String blobId = completeFirstUpload(content);
    StorageUploadDTO hit =
        uploadAndComplete("expiry-copy.bin", "application/octet-stream", content);
    assertEquals(2L, blobRefCount(blobId));
    backdateUpload(hit.getId());
    // 模拟 complete 在 DB 提交后、删除临时对象前崩溃：READY 上传残留临时对象。
    s3Storage.putDirect(
        StorageObjectKeys.uploadOriginal(UUID.fromString(hit.getId())),
        content,
        "application/octet-stream");
    // 命中上传的候选对象从未被绑定为最终 blob：残留的候选原始/预览必须被清理。
    UUID hitCandidate = candidateBlobIdOf(hit.getId());
    s3Storage.putDirect(
        StorageObjectKeys.blobOriginal(hitCandidate), content, "application/octet-stream");
    s3Storage.putDirect(StorageObjectKeys.blobPreview(hitCandidate), content, "image/webp");

    assertEquals(1, storageUploadService.expireOnce());

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?",
            Integer.class,
            UUID.fromString(hit.getId())));
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(hit.getId()))),
        "READY expiry must also clean the leftover temp object");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(hitCandidate)),
        "READY expiry must also clean the unused candidate object");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobPreview(hitCandidate)),
        "READY expiry must also clean the unused candidate preview");
    assertEquals(
        1L, blobRefCount(blobId), "READY expiry must release exactly the upload's reference");
    assertEquals(
        StorageBlobState.ACTIVE,
        blobRow(blobId).state(),
        "blob with remaining references must stay ACTIVE");
  }

  @Test
  void expireOnceBatchIsBoundedBySixteen() {
    String[] ids = new String[20];
    for (int i = 0; i < ids.length; i++) {
      StorageUploadDTO pending =
          reserve(
              "batch-" + i + ".bin",
              "application/octet-stream",
              1,
              sha256Hex(new byte[] {(byte) i}));
      ids[i] = pending.getId();
    }
    for (String id : ids) {
      backdateUpload(id);
    }
    assertEquals(16, storageUploadService.expireOnce(), "SKIP LOCKED batch must be capped at 16");
    assertEquals(4, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
  }

  // ------------------------------------------------------------------
  // delete
  // ------------------------------------------------------------------

  @Test
  void deletePendingRequestsDurableCleanupWithoutS3() {
    StorageUploadDTO pending =
        reserve("abort.bin", "application/octet-stream", 1, sha256Hex(new byte[] {1}));
    putUploadContent(pending.getId(), new byte[] {1}, "application/octet-stream");
    // 模拟 complete 在预复制候选对象后、DB 事务提交前崩溃：候选对象残留。
    UUID candidateUuid = candidateBlobIdOf(pending.getId());
    s3Storage.putDirect(
        StorageObjectKeys.blobOriginal(candidateUuid), new byte[] {1}, "application/octet-stream");
    s3Storage.putDirect(StorageObjectKeys.blobPreview(candidateUuid), new byte[] {1}, "image/webp");

    s3Storage.clearNetworkCalls();
    storageUploadService.delete(UUID.fromString(pending.getId()));

    assertFalse(
        s3Storage.networkCalls().stream().anyMatch(call -> call.operation().startsWith("delete")),
        "explicit delete must return without S3 cleanup");
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ? and cleanup_requested_at is not null",
            Integer.class,
            UUID.fromString(pending.getId())));
    assertTrue(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(pending.getId()))),
        "durable request must retain temp evidence until maintenance");
    assertEquals(1, storageUploadService.expireOnce());
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(pending.getId()))));
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateUuid)),
        "PENDING delete must also clean the unused candidate object");
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.blobPreview(candidateUuid)),
        "PENDING delete must also clean the unused candidate preview");
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_upload", Integer.class));
  }

  @Test
  void deleteReadyRequestsCleanupAndReleasesBlobOnce() {
    byte[] content = "ready-delete".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO firstPending =
        reserve(
            "ready-delete-first.bin",
            "application/octet-stream",
            content.length,
            sha256Hex(content));
    putUploadContent(firstPending.getId(), content, "application/octet-stream");
    StorageUploadDTO firstReady =
        storageUploadService.complete(
            UUID.fromString(firstPending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(firstPending.getId())));
    StorageUploadDTO ready =
        uploadAndComplete("ready-delete-hit.bin", "application/octet-stream", content);
    assertEquals(readyOf(firstReady).getBlobId(), readyOf(ready).getBlobId());
    // 模拟 complete 在 DB 提交后、删除临时对象前崩溃：临时对象残留。
    s3Storage.putDirect(
        StorageObjectKeys.uploadOriginal(UUID.fromString(ready.getId())), content, "text/plain");
    UUID candidateUuid = candidateBlobIdOf(ready.getId());
    s3Storage.putDirect(
        StorageObjectKeys.blobOriginal(candidateUuid), content, "application/octet-stream");
    s3Storage.putDirect(StorageObjectKeys.blobPreview(candidateUuid), content, "image/webp");

    s3Storage.clearNetworkCalls();
    storageUploadService.delete(UUID.fromString(ready.getId()));

    assertEquals(
        2,
        jdbc.queryForObject("select count(*) from storage_upload", Integer.class),
        "READY delete must retain the cleanup evidence row");
    assertEquals(
        1L,
        blobRefCount(readyOf(ready).getBlobId()),
        "READY delete must release the upload reference exactly once");
    assertFalse(
        s3Storage.networkCalls().stream().anyMatch(call -> call.operation().startsWith("delete")),
        "READY delete must return without S3 cleanup");
    assertEquals(1, storageUploadService.expireOnce());
    assertFalse(
        s3Storage.hasObject(StorageObjectKeys.uploadOriginal(UUID.fromString(ready.getId()))),
        "maintenance must clean the leftover temp object");
    assertFalse(s3Storage.hasObject(StorageObjectKeys.blobOriginal(candidateUuid)));
    assertFalse(s3Storage.hasObject(StorageObjectKeys.blobPreview(candidateUuid)));
    assertEquals(
        1,
        jdbc.queryForObject("select count(*) from storage_upload", Integer.class),
        "the other upload must remain after the requested row is finalized");
    assertEquals(
        1L,
        blobRefCount(readyOf(ready).getBlobId()),
        "finalizing an explicit request must not release its blob a second time");
    storageUploadService.delete(UUID.fromString(firstReady.getId()));
    assertEquals(1, storageUploadService.expireOnce());
    storageBlobManager.sweepDeleting();
    assertEquals(
        0,
        jdbc.queryForObject("select count(*) from storage_blob", Integer.class),
        "last reference release must delete the blob row afterCommit");
    assertFalse(
        s3Storage.hasObject(
            StorageObjectKeys.blobOriginal(UUID.fromString(readyOf(ready).getBlobId()))));
  }

  @Test
  void deleteMissingIsIdempotentNotFound() {
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> storageUploadService.delete(UUID.randomUUID()))
            .code());
    StorageUploadDTO pending =
        reserve("gone.bin", "application/octet-stream", 1, sha256Hex(new byte[] {1}));
    storageUploadService.delete(UUID.fromString(pending.getId()));
    assertDoesNotThrow(
        () -> storageUploadService.delete(UUID.fromString(pending.getId())),
        "repeat delete must not release or clean twice");
  }

  // ------------------------------------------------------------------
  // READY consumption
  // ------------------------------------------------------------------

  @Test
  void lockReadyRequiresCallerTransactionAndReturnsAuthoritativeFacts() {
    byte[] content = "consume".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        reserve("authoritative.txt", "text/plain", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "text/plain");
    StorageUploadDTO ready =
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    UUID uploadId = UUID.fromString(ready.getId());

    assertThrows(
        IllegalTransactionStateException.class,
        () ->
            storageUploadService.lockReady(
                uploadId, StorageIntegrationSupport.ownerOf(jdbc, uploadId)),
        "lockReady must not release its row lock before the caller transfers ownership");

    StorageUploadService.ReadyUpload facts =
        tx.execute(
            status ->
                storageUploadService.lockReady(
                    uploadId, StorageIntegrationSupport.ownerOf(jdbc, uploadId)));
    assertEquals(UUID.fromString(readyOf(ready).getBlobId()), facts.blobId());
    assertEquals("authoritative.txt", facts.filename());
  }

  // ------------------------------------------------------------------
  // blob presigned URLs
  // ------------------------------------------------------------------

  @Test
  void blobPresignEndpointsRequireActiveBlobAndHideBucketKey() throws Exception {
    byte[] content = "presign".getBytes(StandardCharsets.UTF_8);
    String blobId = completeFirstUpload(content);
    UUID blobUuid = UUID.fromString(blobId);

    StoragePresignedUrlDTO original = storageBlobManager.presignOriginalUrl(blobUuid);
    assertEquals(StorageUrlMethod.GET, original.getMethod());
    assertTrue(original.getUrl().contains("blobs/" + blobId + "/original"));
    assertEquals("application/octet-stream", original.getMediaType());
    assertEquals((long) content.length, original.getSizeBytes());
    StoragePresignedUrlDTO preview = storageBlobManager.presignPreviewUrl(blobUuid);
    assertTrue(preview.getUrl().contains("blobs/" + blobId + "/preview.webp"));

    for (StoragePresignedUrlDTO url : List.of(original, preview)) {
      String json = objectMapper.writeValueAsString(url);
      assertFalse(json.contains("\"bucket\""), "blob URL response must not expose bucket: " + json);
      assertFalse(
          json.contains("\"key\""), "blob URL response must not expose physical key: " + json);
    }

    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> storageBlobManager.presignOriginalUrl(UUID.randomUUID()))
            .code());

    UUID deletingBlob = insertRawBlob(0L);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> storageBlobManager.presignPreviewUrl(deletingBlob),
                "DELETING blob must not issue presigned URLs")
            .code());
  }

  // ------------------------------------------------------------------
  // helpers
  // ------------------------------------------------------------------

  private StorageUploadDTO reserve(String filename, String mediaType, long size, String sha256) {
    return storageUploadService.reserve(
        reserveRequest(filename, mediaType, size, sha256),
        StorageIntegrationSupport.createOwner(jdbc));
  }

  private StorageUploadReserveRequestDTO reserveRequest(
      String filename, String mediaType, long size, String sha256) {
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename(filename);
    request.setMediaType(mediaType);
    request.setSizeBytes(size);
    request.setSha256(sha256);
    String normalizedMediaType = mediaType.trim();
    if (normalizedMediaType.startsWith("image/")) {
      request.setOriginalWidth(16);
      request.setOriginalHeight(12);
      request.setStoredWidth(16);
      request.setStoredHeight(12);
    }
    return request;
  }

  private UUID createUploadOwner() {
    UUID userId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'x', 'USER')",
        userId,
        "owner-" + userId.toString().substring(0, 8));
    return userId;
  }

  private void putUploadContent(String uploadId, byte[] content, String contentType) {
    s3Storage.putDirect(
        StorageObjectKeys.uploadOriginal(UUID.fromString(uploadId)), content, contentType);
  }

  private void assertAllStorageRowsLockableNowait() {
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute("select id from storage_upload for update nowait");
      statement.execute("select id from storage_blob for update nowait");
      connection.rollback();
    } catch (SQLException error) {
      throw new AssertionError("storage rows were locked during S3 I/O", error);
    }
  }

  /** 完成一次新上传并返回 blob id（blob ref_count = 1）。 */
  private String completeFirstUpload(byte[] content) {
    return uploadAndComplete("first.bin", "application/octet-stream", content).getBlobId();
  }

  private StorageUploadReadyDTO uploadAndComplete(
      String filename, String mediaType, byte[] content) {
    StorageUploadDTO pending = reserve(filename, mediaType, content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, mediaType);
    return readyOf(
        storageUploadService.complete(
            UUID.fromString(pending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId()))));
  }

  /** 断言上传已 READY 并返回其子类型。 */
  private static StorageUploadReadyDTO readyOf(StorageUploadDTO upload) {
    return assertInstanceOf(StorageUploadReadyDTO.class, upload);
  }

  /** 断言上传仍 PENDING 并返回其子类型。 */
  private static StorageUploadPendingDTO pendingOf(StorageUploadDTO upload) {
    return assertInstanceOf(StorageUploadPendingDTO.class, upload);
  }

  /** 进程级临时目录；stage spool 不得落在这里。 */
  private static Path javaIoTmpDir() {
    return Path.of(System.getProperty("java.io.tmpdir"));
  }

  /** 目录下匹配 stage spool 命名的文件快照；目录不存在时为空。 */
  private static List<Path> spoolCandidates(Path directory) throws IOException {
    if (!Files.isDirectory(directory)) {
      return List.of();
    }
    try (Stream<Path> files = Files.list(directory)) {
      return files
          .filter(file -> file.getFileName().toString().startsWith(SPOOL_PREFIX))
          .sorted()
          .toList();
    }
  }

  /** 只保留观察窗口内新增的 spool，排除先前测试或运行遗留的文件。 */
  private static List<Path> newSpoolCandidates(List<Path> before, List<Path> during) {
    return during.stream().filter(file -> !before.contains(file)).toList();
  }

  /**
   * 断言观察窗口内恰好新增一个 spool 落在配置目录，且 stage 返回后它已被清理（删除失败会记日志，测试环境无删除失败）。 落盘位置不匹配时把 java.io.tmpdir 里新增的
   * spool 一并报告，直接暴露实际落盘目录。
   */
  private void assertSingleSpoolUnderMediaTempDirDeleted(
      List<Path> spoolsBefore, List<Path> tmpSpoolsBefore, SpoolObservingInputStream probe) {
    List<Path> spooled = newSpoolCandidates(spoolsBefore, probe.spooledInConfiguredDir());
    assertEquals(
        1,
        spooled.size(),
        "stage spool must be created under "
            + MEDIA_TEMP_DIR
            + " (kk-studio.storage.media.temp-dir); java.io.tmpdir picked up "
            + newSpoolCandidates(tmpSpoolsBefore, probe.spooledInTmpDir()));
    for (Path spool : spooled) {
      assertFalse(Files.exists(spool), "stage must clean up its spool: " + spool);
    }
  }

  private static byte[] tinyPng() throws IOException {
    try (InputStream input =
        StorageUploadServiceIntegrationTest.class.getResourceAsStream(
            "/fun/fengwk/kkstudio/platform/storage/media/tiny.png")) {
      assertNotNull(input);
      return input.readAllBytes();
    }
  }

  private void backdateUpload(String uploadId) {
    jdbc.update(
        "update storage_upload set created_at = current_timestamp - interval '2 days' where id = ?",
        UUID.fromString(uploadId));
  }

  private String readyBlobIdOf(String uploadId) {
    return jdbc.queryForObject(
            "select blob_id from storage_upload where id = ?",
            UUID.class,
            UUID.fromString(uploadId))
        .toString();
  }

  private UUID candidateBlobIdOf(String uploadId) {
    return jdbc.queryForObject(
        "select candidate_blob_id from storage_upload where id = ?",
        UUID.class,
        UUID.fromString(uploadId));
  }

  /** 不变式：任何 ACTIVE blob 行都必须存在其原始对象 —— DB 绝不引用缺失的最终对象。 */
  private void assertNoActiveBlobReferencesMissingObject() {
    List<UUID> activeBlobIds =
        jdbc.query(
            "select id from storage_blob where ref_count > 0",
            (rs, rowNum) -> rs.getObject(1, UUID.class));
    for (UUID blobId : activeBlobIds) {
      assertTrue(
          s3Storage.hasObject(StorageObjectKeys.blobOriginal(blobId)),
          "ACTIVE blob " + blobId + " references a missing original object");
    }
  }

  private UUID uploadBlobId(String uploadId) {
    return jdbc.queryForObject(
        "select blob_id from storage_upload where id = ?", UUID.class, UUID.fromString(uploadId));
  }

  private boolean hasObjectCleanupRecord(String objectKey) {
    return jdbc.queryForObject(
            "select count(*) from storage_object_cleanup where key = ?", Integer.class, objectKey)
        > 0;
  }

  private long blobRefCount(String blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, UUID.fromString(blobId));
  }

  private BlobRow blobRow(String blobId) {
    return jdbc.query(
        "select sha256, size_bytes, media_type, width, height, duration_ms, ref_count"
            + " from storage_blob where id = ?",
        rs -> {
          rs.next();
          long refCount = rs.getLong("ref_count");
          return new BlobRow(
              rs.getString("sha256"),
              rs.getLong("size_bytes"),
              rs.getString("media_type"),
              nullableLong(rs.getObject("width")),
              nullableLong(rs.getObject("height")),
              nullableLong(rs.getObject("duration_ms")),
              refCount,
              refCount > 0 ? StorageBlobState.ACTIVE : StorageBlobState.DELETING);
        },
        UUID.fromString(blobId));
  }

  private static Long nullableLong(Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  private UUID insertRawBlob(long refCount) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into storage_blob (id, sha256, size_bytes, media_type, ref_count)"
            + " values (?, ?, 1, 'image/png', ?)",
        id,
        "f".repeat(64),
        refCount);
    return id;
  }

  private static String sha256Hex(byte[] content) {
    return HexFormat.of().formatHex(InMemoryS3StorageService.sha256(content));
  }

  private static byte[] sha256(byte[] content) {
    return InMemoryS3StorageService.sha256(content);
  }

  private record BlobRow(
      String sha256,
      long sizeBytes,
      String mediaType,
      Long width,
      Long height,
      Long durationMs,
      long refCount,
      StorageBlobState state) {}

  /**
   * 在首次 read(byte[], int, int) 时拍摄 spool 目录快照：此时 stage 已创建 spool、还没走到 finally 清理，
   * 所以快照反映的就是它真实的落盘目录；随后照常返回内容字节。
   */
  private static final class SpoolObservingInputStream extends ByteArrayInputStream {

    private final Path configuredDir;
    private List<Path> spooledInConfiguredDir;
    private List<Path> spooledInTmpDir;

    private SpoolObservingInputStream(byte[] content, Path configuredDir) {
      super(content);
      this.configuredDir = configuredDir;
    }

    @Override
    public synchronized int read(byte[] buffer, int offset, int length) {
      if (spooledInConfiguredDir == null) {
        try {
          spooledInConfiguredDir = spoolCandidates(configuredDir);
          spooledInTmpDir = spoolCandidates(javaIoTmpDir());
        } catch (IOException error) {
          throw new UncheckedIOException("failed to observe the stage spool", error);
        }
      }
      return super.read(buffer, offset, length);
    }

    private List<Path> spooledInConfiguredDir() {
      assertNotNull(spooledInConfiguredDir, "stage must read the input stream before returning");
      return spooledInConfiguredDir;
    }

    private List<Path> spooledInTmpDir() {
      assertNotNull(spooledInTmpDir, "stage must read the input stream before returning");
      return spooledInTmpDir;
    }
  }
}
