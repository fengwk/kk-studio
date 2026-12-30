package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.media.StorageBlobPreviewService;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageObjectCleanupRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageMaintenanceProperties;
import fun.fengwk.kkstudio.platform.storage.service.StorageObjectCleanupService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageUpload;

import java.io.ByteArrayInputStream;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对象清理墓碑（{@code storage_object_cleanup}）在真实 PostgreSQL + 内存 S3 上的有界收敛回归。
 *
 * <p>核心不变式：物理删除对象之前必须先在同一事务内登记不可再绑定的对象 key 与硬写入退休边界 {@code
 * retirable_at}。截止前成功删除保留墓碑并按退避策略再次确认清理；迟到写入在截止前仍会被后续清扫删掉；截止后确认性删除成功才以 CAS（{@code retirable_at <=
 * claimed_retirable_at}）删除墓碑行，避免并发重新入队拉长截止时误删，删除失败则始终退避重试。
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
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
class StorageObjectCleanupIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private StorageUploadService uploadService;
  @Autowired private StorageBlobManager blobManager;
  @Autowired private StorageObjectCleanupService objectCleanupService;
  @Autowired private StorageObjectCleanupRepository cleanupRepository;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private StorageMaintenanceProperties maintenanceProperties;
  @Autowired private SystemSettingsSnapshot settingsSnapshot;

  // 本类显式驱动 expireOnce/sweepOnce，禁用会异步处理同一批事实的后台 maintenance 与真实预览生成。
  @MockitoBean private StorageMaintenance storageMaintenance;
  @MockitoBean private StorageBlobPreviewService blobPreviewService;

  /** 用于把 stage 精确停在「行已提交、写窗口已释放」的窗口，模拟写会话与后台回收的竞争。 */
  @MockitoSpyBean private StorageUploadRepository uploadRepository;

  private TransactionTemplate tx;

  @BeforeEach
  void resetS3() {
    s3Storage.clear();
    SystemSettingsTestFixture.replace(settingsSnapshot, SystemSettingsTestFixture.DEFAULT);
    tx = new TransactionTemplate(transactionManager);
  }

  @AfterEach
  void everyS3CallRunsOutsideDatabaseTransactions() {
    SystemSettingsTestFixture.replace(settingsSnapshot, SystemSettingsTestFixture.DEFAULT);
    assertTrue(
        s3Storage.networkCalls().stream()
            .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive),
        "S3 calls must run outside database transactions: " + s3Storage.networkCalls());
  }

  /**
   * 写会话在服务端 COPY 飞行中死亡（advisory lock 随会话释放），后台回收删掉上传事实并登记带 {@code retirable_at} 的清理墓碑； 截止前迟到 COPY
   * 落盘后仍会被后续清扫删除；截止后执行确认删除时墓碑行被干净移除。
   */
  @Test
  void sessionDeathMidCopyConvergesBeforeRetireAfterAndRetiresAfterDeadline() throws Exception {
    byte[] content = StorageIntegrationSupport.utf8("session-death");
    StorageUploadDTO pending = reserve("session-death.bin", "application/octet-stream", content);
    Long uploadId = Long.valueOf(pending.getId());
    Long candidateBlobId = candidateBlobIdOf(uploadId);
    s3Storage.putDirect(
        StorageObjectKeys.uploadOriginal(uploadId), content, "application/octet-stream");

    CountDownLatch copyInFlight = new CountDownLatch(1);
    CountDownLatch copyResume = new CountDownLatch(1);
    s3Storage.setCopyInFlightHook(
        () -> {
          copyInFlight.countDown();
          awaitQuietly(copyResume);
        });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<StorageUploadDTO> completing =
          executor.submit(
              () ->
                  uploadService.complete(
                      uploadId, StorageIntegrationSupport.ownerOf(jdbc, uploadId)));
      assertTrue(
          copyInFlight.await(30, TimeUnit.SECONDS),
          "complete must reach the copy while holding the upload lock");

      // 只终止本测试自己那条 storage advisory lock 会话：等价于「写会话被意外终止」。
      List<Long> lockBackends =
          jdbc.query(
              "select pid from pg_locks where locktype = 'advisory' and granted"
                  + " and pid <> pg_backend_pid()",
              (rs, row) -> rs.getLong(1));
      assertEquals(1, lockBackends.size(), "exactly the writer session holds the upload lock");
      assertEquals(
          Boolean.TRUE,
          jdbc.queryForObject(
              "select pg_terminate_backend(?, 10000)",
              Boolean.class,
              lockBackends.getFirst().intValue()));
      assertEquals(
          0, advisoryLockCount(), "confirmed session termination releases the advisory lock");

      backdateUpload(uploadId);
      assertEquals(1, uploadService.expireOnce(), "the dead anchor row must be reclaimed");
      assertEquals(0, uploadRowCount());
      String candidateKey = StorageObjectKeys.blobOriginal(candidateBlobId);
      assertTrue(hasCleanupRecord(StorageObjectKeys.uploadOriginal(uploadId)));
      assertTrue(hasCleanupRecord(candidateKey));
      assertTrue(hasCleanupRecord(StorageObjectKeys.blobPreview(candidateBlobId)));

      // 截止前连续清扫：对象删除成功但不移除墓碑，且推进 next_attempt_at 不形成忙循环。
      makeCleanupsDue();
      assertTrue(objectCleanupService.sweepOnce() > 0);
      assertEquals(0, objectCleanupService.sweepOnce(), "a claimed record must not be re-claimed");
      assertTrue(hasCleanupRecord(candidateKey), "tombstone must remain before retirable_at");
      assertFalse(s3Storage.hasObject(candidateKey));

      assertFalse(s3Storage.hasObject(StorageObjectKeys.uploadOriginal(uploadId)));
      copyResume.countDown();
      ExecutionException failure =
          assertThrows(
              ExecutionException.class,
              () -> completing.get(30, TimeUnit.SECONDS),
              "the old writer must fail once its anchor row is gone");
      DomainException missing = assertInstanceOf(DomainException.class, failure.getCause());
      assertEquals("unknown upload: " + uploadId, missing.getMessage());
      assertArrayEquals(content, s3Storage.objectBytes(candidateKey));
      assertEquals(
          "application/octet-stream",
          s3Storage
              .headObject(candidateKey, ReadDeadline.after(Duration.ofSeconds(1)))
              .contentType());

      // 未到期前立即清扫不会命中；到期后仍会清理迟到写入，且仍未到 retirable_at 时保留墓碑。
      assertEquals(0, objectCleanupService.sweepOnce());
      assertTrue(s3Storage.hasObject(candidateKey));

      makeCleanupsDue();
      assertTrue(objectCleanupService.sweepOnce() > 0);
      assertFalse(
          s3Storage.hasObject(candidateKey), "the late copy must converge away on the next sweep");
      assertEquals(0, s3Storage.objectCount());
      assertTrue(
          hasCleanupRecord(candidateKey),
          "tombstone stays alive until a confirming delete runs after retirable_at");

      // 跨过 retirable_at 后再做一次确认删除：墓碑行全部退休清空。
      passRetireAfter();
      makeCleanupsDue();
      assertEquals(3, objectCleanupService.sweepOnce());
      assertEquals(
          0, cleanupRowCount(), "tombstones must retire once a delete succeeds after retirable_at");
    } finally {
      copyResume.countDown();
      executor.shutdownNow();
    }
  }

  /** 迟到浏览器直传：PENDING 上传在预签名仍有效期内回收后重建临时对象，截止前清扫删对象保墓碑，截止后清扫退休墓碑。 */
  @Test
  void lateTempPutAfterPendingExpiryIsSweptBeforeRetireAndRetiredAfter() {
    byte[] content = StorageIntegrationSupport.utf8("late-put");
    StorageUploadDTO pending = reserve("late.bin", "application/octet-stream", content);
    Long uploadId = Long.valueOf(pending.getId());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);

    backdateUpload(uploadId);
    assertEquals(1, uploadService.expireOnce());
    assertTrue(hasCleanupRecord(tempKey));

    // 迟到的浏览器 PUT 在事实消失之后、retirable_at 之前落盘。
    s3Storage.putDirect(tempKey, content, "application/octet-stream");
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);

    assertFalse(s3Storage.hasObject(tempKey));
    assertTrue(hasCleanupRecord(tempKey), "tombstone must remain while retirable_at is in future");

    passRetireAfter();
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);
    assertFalse(hasCleanupRecord(tempKey), "tombstone must be removed after retirable_at");
  }

  /** 迟到预览写入：blob 回收后在预览硬截止内落盘的 preview.webp 仍被清扫，跨过 retirable_at 后墓碑退休。 */
  @Test
  void latePreviewWriteAfterBlobReleaseIsSweptAndThenRetired() throws Exception {
    byte[] content;
    try (var input =
        StorageObjectCleanupIntegrationTest.class.getResourceAsStream(
            "/fun/fengwk/kkstudio/platform/storage/media/tiny.png")) {
      content = Objects.requireNonNull(input).readAllBytes();
    }
    StorageUploadDTO pending = reserve("preview.png", "image/png", content);
    Long uploadId = Long.valueOf(pending.getId());
    Long blobId = Long.valueOf(complete(pending, content, "image/png"));
    String previewKey = StorageObjectKeys.blobPreview(blobId);

    uploadService.delete(uploadId);
    assertEquals(1, uploadService.expireOnce());
    assertEquals(1, blobManager.sweepDeleting(), "the released blob must be swept");
    assertFalse(s3Storage.hasObject(StorageObjectKeys.blobOriginal(blobId)));
    assertEquals(0, blobRowCount());
    assertTrue(hasCleanupRecord(previewKey));

    // 迟到的预览写入在 blob 行消失之后、retirable_at 之前才落盘。
    s3Storage.putDirect(previewKey, content, "image/webp");
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);

    assertFalse(s3Storage.hasObject(previewKey));
    assertTrue(hasCleanupRecord(previewKey));

    passRetireAfter();
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);
    assertFalse(hasCleanupRecord(previewKey));
  }

  @Test
  void retirementWithinRetryDelayDoesNotShortenBackoff() {
    String key = StorageObjectKeys.blobPreview(nextId());
    Duration retry = maintenanceProperties.getObjectCleanupRetryDelay();
    Duration delay = retry.dividedBy(2);
    tx.executeWithoutResult(status -> objectCleanupService.enqueueAfterDelay(key, delay));
    Instant enqueued = retireAfter(key).toInstant().minus(delay);
    assertEquals(1, objectCleanupService.sweepOnce());
    assertTrue(hasCleanupRecord(key));
    assertFalse(nextAttempt(key).toInstant().isBefore(enqueued.plus(retry)));
    assertEquals(0, objectCleanupService.sweepOnce());
    passRetireAfter();
    assertTrue(hasCleanupRecord(key));
    makeCleanupsDue();
    assertEquals(1, objectCleanupService.sweepOnce());
    assertFalse(hasCleanupRecord(key));
  }

  /** 退休点在短退避与长间隔之间时按退休点调度。 */
  @Test
  void deleteBeforeRetireAfterKeepsTombstoneAndSchedulesAtRetireAfter() {
    String key = StorageObjectKeys.blobPreview(nextId());
    s3Storage.putDirect(key, new byte[] {1, 2, 3}, "image/webp");
    tx.executeWithoutResult(
        status -> objectCleanupService.enqueueAfterDelay(key, Duration.ofMinutes(10)));

    assertEquals(1, objectCleanupService.sweepOnce());

    assertFalse(s3Storage.hasObject(key), "object must be deleted immediately");
    assertTrue(hasCleanupRecord(key), "tombstone must remain before retirable_at");
    assertEquals(
        retireAfter(key),
        nextAttempt(key),
        "when retirable_at falls between retryDelay and longInterval, next_attempt_at should align to retirable_at");
  }

  /** 截止后成功删除移除墓碑；截止后若 S3 删除失败，必须保留墓碑并短退避重试，直到重试成功才移除。 */
  @Test
  void deleteAfterRetireAfterRetiresOnSuccessAndRetriesOnFailure() {
    String retireNowKey = StorageObjectKeys.blobOriginal(nextId());
    String failThenRetryKey = StorageObjectKeys.blobOriginal(nextId());
    s3Storage.putDirect(retireNowKey, new byte[] {1}, "application/octet-stream");
    s3Storage.putDirect(failThenRetryKey, new byte[] {2}, "application/octet-stream");
    s3Storage.failNextDelete(failThenRetryKey, new IllegalStateException("temporary S3 outage"));

    tx.executeWithoutResult(
        status -> {
          objectCleanupService.enqueueAfterDelay(retireNowKey, Duration.ZERO);
          objectCleanupService.enqueueAfterDelay(failThenRetryKey, Duration.ZERO);
        });
    passRetireAfter();
    makeCleanupsDue();

    assertEquals(2, objectCleanupService.sweepOnce());

    assertFalse(s3Storage.hasObject(retireNowKey));
    assertFalse(
        hasCleanupRecord(retireNowKey),
        "tombstone must be removed when S3 delete succeeds after retirable_at");

    assertTrue(s3Storage.hasObject(failThenRetryKey), "failed delete leaves object intact");
    assertTrue(
        hasCleanupRecord(failThenRetryKey),
        "failed delete after retirable_at must NEVER remove the tombstone");
    assertTrue(nextAttemptInFuture(failThenRetryKey), "failed delete must back off");

    makeCleanupsDue();
    assertEquals(1, objectCleanupService.sweepOnce());
    assertFalse(s3Storage.hasObject(failThenRetryKey));
    assertFalse(
        hasCleanupRecord(failThenRetryKey),
        "subsequent successful delete after retirable_at retires the tombstone");
    assertEquals(0, cleanupRowCount());
  }

  /** 重复入队取 GREATEST(existing, incoming) 并把未来的 next_attempt_at 推进到不晚于当前数据库时刻。 */
  @Test
  void reEnqueueTakesGreatestRetireAfterAndAdvancesNextAttemptAt() {
    String key = StorageObjectKeys.uploadOriginal(nextId());
    Instant firstDeadline =
        Instant.now().plus(Duration.ofMinutes(20)).truncatedTo(ChronoUnit.MILLIS);
    Instant earlierDeadline = firstDeadline.minus(Duration.ofMinutes(10));
    Instant laterDeadline = firstDeadline.plus(Duration.ofMinutes(40));

    tx.executeWithoutResult(status -> objectCleanupService.enqueue(key, firstDeadline));
    jdbc.update(
        "update storage_object_cleanup set next_attempt_at = current_timestamp"
            + " + interval '5 hours' where key = ?",
        key);

    // 较早的 incoming 不得缩短 retirable_at，同时推进 next_attempt_at 到当前可执行。
    tx.executeWithoutResult(status -> objectCleanupService.enqueue(key, earlierDeadline));
    assertEquals(
        firstDeadline,
        retireAfter(key).toInstant(),
        "re-enqueue with an earlier deadline must keep GREATEST(existing, incoming)");
    assertFalse(
        nextAttemptInFuture(key), "re-enqueue must advance a future next_attempt_at back to due");

    // 再次把 next_attempt_at 推远，再用更晚的 incoming 入队：retirable_at 必须被拉长且 next_attempt_at 再次提前。
    jdbc.update(
        "update storage_object_cleanup set next_attempt_at = current_timestamp"
            + " + interval '5 hours' where key = ?",
        key);
    tx.executeWithoutResult(status -> objectCleanupService.enqueue(key, laterDeadline));
    assertEquals(
        laterDeadline,
        retireAfter(key).toInstant(),
        "re-enqueue with a later deadline must extend retirable_at");
    assertFalse(nextAttemptInFuture(key));
    assertEquals(1, cleanupRowCount());
  }

  /**
   * 并发重新入队推迟 {@code retirable_at} 时，正在执行 S3 DELETE 的旧清扫必须被 CAS（{@code retirable_at <=
   * claimed_retirable_at}）拦截而不得误删墓碑。
   */
  @Test
  void concurrentReEnqueueExtendingRetireAfterPreventsPrematureRetirement() {
    String key = StorageObjectKeys.uploadOriginal(nextId());
    Instant initialDeadline = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS);
    Instant extendedDeadline =
        Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MILLIS);
    s3Storage.putDirect(key, new byte[] {9}, "application/octet-stream");
    tx.executeWithoutResult(status -> objectCleanupService.enqueue(key, initialDeadline));
    makeCleanupsDue();

    // 在 S3 DELETE 执行窗口内并发重新入队并拉长 retirable_at。
    AtomicBoolean reEnqueued = new AtomicBoolean();
    s3Storage.setNetworkCallObserver(
        call -> {
          if ("deleteObject".equals(call.operation())
              && key.equals(call.key())
              && reEnqueued.compareAndSet(false, true)) {
            tx.executeWithoutResult(status -> objectCleanupService.enqueue(key, extendedDeadline));
          }
        });

    assertEquals(1, objectCleanupService.sweepOnce());
    assertTrue(reEnqueued.get(), "hook must have re-enqueued during S3 DELETE");
    assertFalse(s3Storage.hasObject(key));
    assertTrue(
        hasCleanupRecord(key),
        "CAS must keep the tombstone when concurrent re-enqueue extended retirable_at");
    assertEquals(extendedDeadline, retireAfter(key).toInstant());
    assertFalse(
        nextAttemptInFuture(key),
        "concurrent re-enqueue must keep the extended tombstone due for the next sweep");
  }

  /**
   * 预签名上传与 Daemon 换签都会把最晚签名到期时刻持久记录在 {@code storage_upload.presigned_put_expires_at}； 即使随后调短 {@code
   * uploadExpiresSeconds} 或 {@code s3PresignMaxExpiresSeconds}，墓碑 {@code retirable_at} 仍以真实最晚签名到期 +
   * 预签名余量为准；而已过期良久的上传在首次确认删除后即退休。
   */
  @Test
  void presignedUploadAndRenewPersistTrueSignatureExpiryIndependentOfLaterSettingChanges() {
    byte[] content = StorageIntegrationSupport.utf8("daemon-renew");
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("daemon.bin");
    request.setMediaType("application/octet-stream");
    request.setSizeBytes((long) content.length);
    request.setSha256(
        new StorageIntegrationSupport(uploadService, s3Storage, jdbc).sha256Hex(content));

    StorageUploadPendingDTO initial =
        (StorageUploadPendingDTO) uploadService.reserveStaged(request);
    Long uploadId = Long.valueOf(initial.getId());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);

    // 换签一次并获取新的最晚签名到期时刻。
    StorageUploadPendingDTO renewed = (StorageUploadPendingDTO) uploadService.renewStaged(uploadId);
    Instant recordedExpiry =
        jdbc.queryForObject(
                "select presigned_put_expires_at from storage_upload where id = ?",
                Timestamp.class,
                uploadId)
            .toInstant();
    assertNotNull(recordedExpiry);
    assertFalse(
        recordedExpiry.isBefore(
            renewed.getPresignedPut().getExpiresAt().truncatedTo(ChronoUnit.MILLIS)),
        "persisted presigned_put_expires_at must cover the renewed PUT expiration");

    // 动态调短 uploadExpiresSeconds 与 s3PresignMaxExpiresSeconds 并回拨 created_at 触发过期清理。
    setStorageMediaExpiries(1L, 10L, 10L);
    backdateUpload(uploadId);
    assertEquals(1, uploadService.expireOnce());

    Instant expectedRetireAfter =
        recordedExpiry.plus(maintenanceProperties.getObjectCleanupPresignedGrace());
    assertEquals(
        expectedRetireAfter,
        retireAfter(tempKey).toInstant(),
        "retirable_at must follow the persisted presigned_put_expires_at + grace, not shortened settings");

    // 若 presigned_put_expires_at + grace 已在过去（正常到期很久才被扫的上传），首次清扫即退休。
    StorageUploadPendingDTO alreadyExpired =
        (StorageUploadPendingDTO) uploadService.reserveStaged(request);
    Long expiredId = Long.valueOf(alreadyExpired.getId());
    String expiredTempKey = StorageObjectKeys.uploadOriginal(expiredId);
    jdbc.update(
        "update storage_upload set created_at = current_timestamp - interval '3 days',"
            + " presigned_put_expires_at = current_timestamp - interval '2 hours' where id = ?",
        expiredId);
    assertEquals(1, uploadService.expireOnce());
    assertTrue(hasCleanupRecord(expiredTempKey));
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);
    assertFalse(
        hasCleanupRecord(expiredTempKey),
        "already-expired presigned upload tombstone must retire immediately after confirming delete");
  }

  /** 去重命中的 ACTIVE blob：任一 owner 回收都不得登记或删除它的对象，直到最后一个引用释放。 */
  @Test
  void deduplicatedActiveBlobIsNeverTombstonedByUploadCleanup() {
    byte[] content = StorageIntegrationSupport.utf8("shared");
    StorageUploadDTO first = reserve("first.bin", "application/octet-stream", content);
    Long firstId = Long.valueOf(first.getId());
    Long blobId = Long.valueOf(complete(first, content, "application/octet-stream"));
    String originalKey = StorageObjectKeys.blobOriginal(blobId);

    // 第二个上传提交相同字节后复用同一个 ACTIVE Blob。
    StorageUploadDTO second = reserve("second.bin", "application/octet-stream", content);
    assertEquals(blobId.toString(), complete(second, content, "application/octet-stream"));

    uploadService.delete(firstId);
    assertEquals(1, uploadService.expireOnce());

    StorageBlob active = blobManager.getBlob(blobId);
    assertEquals(StorageBlobState.ACTIVE, active.getState());
    assertEquals(1L, active.getRefCount());
    assertTrue(s3Storage.hasObject(originalKey), "a still-referenced blob object must survive");
    assertFalse(
        hasCleanupRecord(originalKey),
        "an ACTIVE deduplicated blob must never be registered for cleanup");
    assertFalse(hasCleanupRecord(StorageObjectKeys.blobPreview(blobId)));
    makeCleanupsDue();
    objectCleanupService.sweepOnce();
    assertTrue(
        s3Storage.hasObject(originalKey),
        "sweeping unrelated records must never touch a live deduplicated blob");

    // 最后一个持有者释放后，blob 转 DELETING，清扫才登记并删除对象。
    uploadService.delete(Long.valueOf(second.getId()));
    assertEquals(1, uploadService.expireOnce());
    assertEquals(1, blobManager.sweepDeleting());
    assertFalse(s3Storage.hasObject(originalKey));
    assertTrue(hasCleanupRecord(originalKey));
  }

  /** 回滚的事务不得留下任何清理记录：登记与事实变更必须同生共死。 */
  @Test
  void rolledBackEnqueueLeavesNoRecord() {
    String key = StorageObjectKeys.uploadOriginal(nextId());
    tx.executeWithoutResult(
        status -> {
          objectCleanupService.enqueueAfterDelay(key, Duration.ofMinutes(10));
          status.setRollbackOnly();
        });
    assertFalse(hasCleanupRecord(key));
    assertEquals(0, cleanupRowCount());
  }

  /** 对象删除失败：记录保留并改到短重试截止点，重试后成功删除。 */
  @Test
  void failedObjectDeleteKeepsRecordAndRetries() {
    byte[] content = StorageIntegrationSupport.utf8("retry");
    StorageUploadDTO pending = reserve("retry.bin", "application/octet-stream", content);
    Long uploadId = Long.valueOf(pending.getId());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);

    backdateUpload(uploadId);
    assertEquals(1, uploadService.expireOnce());
    s3Storage.putDirect(tempKey, content, "application/octet-stream");
    s3Storage.failNextDelete(tempKey, new IllegalStateException("temporary S3 failure"));

    makeCleanupsDue();
    assertEquals(3, objectCleanupService.sweepOnce());
    assertTrue(s3Storage.hasObject(tempKey), "a failed delete must keep the object");
    assertTrue(hasCleanupRecord(tempKey));
    assertTrue(
        nextAttemptInFuture(tempKey),
        "a failed key must be pushed to a short retry deadline instead of the long interval");

    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);
    assertFalse(s3Storage.hasObject(tempKey));
    assertTrue(hasCleanupRecord(tempKey));
  }

  /** 多节点并发清扫：一条记录只被一个节点认领，另一个节点拿到空批次而不是重复删除。 */
  @Test
  void concurrentSweepsClaimEachRecordOnce() throws Exception {
    byte[] content = StorageIntegrationSupport.utf8("concurrent");
    StorageUploadDTO pending = reserve("concurrent.bin", "application/octet-stream", content);
    Long uploadId = Long.valueOf(pending.getId());
    backdateUpload(uploadId);
    assertEquals(1, uploadService.expireOnce());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);
    s3Storage.putDirect(tempKey, content, "application/octet-stream");

    CountDownLatch deleteBlocked = new CountDownLatch(1);
    CountDownLatch deleteResume = new CountDownLatch(1);
    s3Storage.setNetworkCallObserver(
        call -> {
          if ("deleteObject".equals(call.operation())) {
            deleteBlocked.countDown();
            awaitQuietly(deleteResume);
          }
        });

    makeCleanupsDue();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> nodeA = executor.submit(objectCleanupService::sweepOnce);
      assertTrue(deleteBlocked.await(30, TimeUnit.SECONDS));
      // 节点 B 在 A 认领（并把 next_attempt_at 推后）之后才扫描：必须拿到空批次。
      assertEquals(0, objectCleanupService.sweepOnce());
      deleteResume.countDown();
      assertEquals(3, nodeA.get(30, TimeUnit.SECONDS));
    } finally {
      deleteResume.countDown();
      executor.shutdownNow();
    }
    assertFalse(s3Storage.hasObject(tempKey));
  }

  /** 有界批次：任意一轮最多处理 MAX_CLEANUP_BATCH，反复调用可以排空全部到期记录；截止前保留、截止后全部退休。 */
  @Test
  void boundedBatchDrainsEveryDueRecord() {
    int total = StorageObjectCleanupService.MAX_CLEANUP_BATCH * 2 + 1;
    for (int index = 0; index < total; index++) {
      String key = "blobs/" + nextId() + "/original";
      tx.executeWithoutResult(
          status -> objectCleanupService.enqueueAfterDelay(key, Duration.ofMinutes(15)));
      s3Storage.putDirect(key, new byte[] {(byte) index}, "application/octet-stream");
    }
    makeCleanupsDue();

    int swept = 0;
    int rounds = 0;
    int batch;
    do {
      batch = objectCleanupService.sweepOnce();
      assertTrue(batch <= StorageObjectCleanupService.MAX_CLEANUP_BATCH);
      swept += batch;
      rounds++;
    } while (batch > 0 && rounds < 10);

    assertEquals(total, swept);
    assertEquals(total, cleanupRowCount());
    assertEquals(0, s3Storage.objectCount());

    passRetireAfter();
    makeCleanupsDue();
    int retired = 0;
    rounds = 0;
    do {
      batch = objectCleanupService.sweepOnce();
      retired += batch;
      rounds++;
    } while (batch > 0 && rounds < 10);
    assertEquals(total, retired);
    assertEquals(0, cleanupRowCount());
  }

  /**
   * 认领后的下次尝试时间由数据库时钟推进：当 {@code retirable_at} 晚于配置长间隔时按长间隔推进，晚于短退避但早于长间隔时对齐到 {@code
   * retirable_at}，紧接着反复清扫必为空批次，绝不忙循环。
   */
  @Test
  void claimedNextAttemptIsAdvancedByTheDatabaseClockAndNeverReclaimedImmediately() {
    String farKey = StorageObjectKeys.uploadOriginal(nextId());
    tx.executeWithoutResult(
        status -> objectCleanupService.enqueueAfterDelay(farKey, Duration.ofDays(3)));
    s3Storage.putDirect(farKey, new byte[] {1}, "application/octet-stream");

    makeCleanupsDue();
    assertEquals(1, objectCleanupService.sweepOnce());
    assertFalse(s3Storage.hasObject(farKey));

    assertNextAttemptIsDatabaseClockAdvance(farKey);
    for (int round = 0; round < 5; round++) {
      assertEquals(
          0,
          objectCleanupService.sweepOnce(),
          "a claimed record must never be re-claimed immediately, whatever the JVM clock says");
    }
    assertTrue(hasCleanupRecord(farKey), "tombstone remains until retirable_at");
  }

  /** 清扫必须拒绝活动数据库事务：对象删除是 S3 I/O，绝不能在事务或行锁内执行。 */
  @Test
  void sweepRefusesToRunInsideADatabaseTransaction() {
    tx.executeWithoutResult(
        status -> assertThrows(IllegalStateException.class, objectCleanupService::sweepOnce));
  }

  /** 没有活动事务时 enqueue 必须拒绝，否则会产生「事实已回滚、记录已提交」的伪清理证据。 */
  @Test
  void enqueueOutsideTransactionIsRejectedInsteadOfCreatingPhantomEvidence() {
    String key = StorageObjectKeys.uploadOriginal(nextId());
    assertThrows(
        IllegalStateException.class,
        () -> objectCleanupService.enqueueAfterDelay(key, Duration.ofMinutes(10)));
    assertFalse(hasCleanupRecord(key));
  }

  /** 重试只作用于已存在的记录：未知 key 的 reschedule 不凭空造出清理证据。 */
  @Test
  void rescheduleOfAnUnknownKeyDoesNotCreateRecords() {
    assertFalse(cleanupRepository.reschedule("blobs/" + nextId() + "/original", 1_000L));
    assertEquals(0, cleanupRowCount());
  }

  /** stage 失败兜底绝不盲删对象：锚点消失后仍走耐久清理路径，在截止前清理对象，截止后退休墓碑。 */
  @Test
  void stageFailureAfterTheFactIsGoneNeverBlindDeletesObjects() {
    byte[] content = StorageIntegrationSupport.utf8("stage-failure");
    AtomicReference<StorageUpload> staged = new AtomicReference<>();
    doAnswer(
            invocation -> {
              staged.set(invocation.getArgument(0));
              return invocation.callRealMethod();
            })
        .when(uploadRepository)
        .insert(any());
    doReturn(null).when(uploadRepository).getByIdForUpdate(any());

    assertThrows(
        RuntimeException.class,
        () ->
            uploadService.stage(
                "stage-failure.bin",
                "application/octet-stream",
                new ByteArrayInputStream(content),
                content.length));

    Long uploadId = staged.get().getId();
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);
    String candidateKey = StorageObjectKeys.blobOriginal(staged.get().getCandidateBlobId());
    assertTrue(
        s3Storage.hasObject(candidateKey),
        "a candidate object that a copy already landed must not be blind-deleted");
    assertTrue(s3Storage.hasObject(tempKey));
    assertTrue(
        s3Storage.networkCalls().stream()
            .noneMatch(call -> "deleteObject".equals(call.operation())),
        "a failed stage must not delete objects outside the durable cleanup path");
    assertEquals(1, uploadRowCount(), "the durable cleanup request rolls back with the fact");

    // 收敛仍走同一条 durable 路径：事实过期后由后台回收登记，清扫删除对象，截止后墓碑退休。
    backdateUpload(uploadId);
    assertEquals(1, uploadService.expireOnce());
    assertTrue(hasCleanupRecord(tempKey));
    assertTrue(hasCleanupRecord(candidateKey));
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);
    assertEquals(0, s3Storage.objectCount());
    assertTrue(hasCleanupRecord(candidateKey));

    passRetireAfter();
    makeCleanupsDue();
    assertTrue(objectCleanupService.sweepOnce() > 0);
    assertEquals(0, cleanupRowCount());
  }

  // ------------------------------------------------------------------
  // helpers
  // ------------------------------------------------------------------

  private StorageUploadDTO reserve(String filename, String mediaType, byte[] content) {
    StorageIntegrationSupport support =
        new StorageIntegrationSupport(uploadService, s3Storage, jdbc);
    return support.reserve(filename, mediaType, content.length, support.sha256Hex(content));
  }

  private String complete(StorageUploadDTO pending, byte[] content, String contentType) {
    Long uploadId = Long.valueOf(pending.getId());
    s3Storage.putDirect(StorageObjectKeys.uploadOriginal(uploadId), content, contentType);
    return ((StorageUploadReadyDTO)
            uploadService.complete(uploadId, StorageIntegrationSupport.ownerOf(jdbc, uploadId)))
        .getBlobId();
  }

  private Long candidateBlobIdOf(Long uploadId) {
    return jdbc.queryForObject(
        "select candidate_blob_id from storage_upload where id = ?", Long.class, uploadId);
  }

  private void backdateUpload(Long uploadId) {
    jdbc.update(
        "update storage_upload set created_at = current_timestamp - interval '2 days' where id = ?",
        uploadId);
  }

  private void makeCleanupsDue() {
    jdbc.update(
        "update storage_object_cleanup set next_attempt_at = current_timestamp"
            + " - interval '1 second'");
  }

  private void passRetireAfter() {
    jdbc.update(
        "update storage_object_cleanup set retirable_at = current_timestamp"
            + " - interval '1 second'");
  }

  private boolean hasCleanupRecord(String key) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "select count(*) > 0 from storage_object_cleanup where key = ?", Boolean.class, key));
  }

  private boolean nextAttemptInFuture(String key) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "select next_attempt_at > current_timestamp from storage_object_cleanup where key = ?",
            Boolean.class,
            key));
  }

  private Timestamp nextAttempt(String key) {
    return jdbc.queryForObject(
        "select next_attempt_at from storage_object_cleanup where key = ?", Timestamp.class, key);
  }

  private Timestamp retireAfter(String key) {
    return jdbc.queryForObject(
        "select retirable_at from storage_object_cleanup where key = ?", Timestamp.class, key);
  }

  /** 认领把 {@code next_attempt_at} 设为「数据库当前时间 + 配置间隔」：断言它落在该窗口内即可证明推进基于数据库时钟（服务不持有 JVM 时钟）。 */
  private void assertNextAttemptIsDatabaseClockAdvance(String key) {
    long seconds = maintenanceProperties.getObjectCleanupInterval().toSeconds();
    Boolean within =
        jdbc.queryForObject(
            "select next_attempt_at > current_timestamp"
                + " and next_attempt_at > current_timestamp"
                + " + (cast(? as double precision) * interval '1 second') - interval '60 seconds'"
                + " and next_attempt_at < current_timestamp"
                + " + (cast(? as double precision) * interval '1 second') + interval '60 seconds'"
                + " from storage_object_cleanup where key = ?",
            Boolean.class,
            seconds,
            seconds,
            key);
    assertTrue(
        Boolean.TRUE.equals(within),
        "next_attempt_at must be database now + the configured interval for " + key);
  }

  private void setStorageMediaExpiries(
      long uploadExpiresSeconds, long presignDefaultSeconds, long presignMaxSeconds) {
    SystemSettings.StorageMedia base = settingsSnapshot.get().storageMedia();
    SystemSettingsTestFixture.replace(
        settingsSnapshot,
        new SystemSettings(
            SystemSettingsTestFixture.DEFAULT.tool(),
            SystemSettingsTestFixture.DEFAULT.aiRuntime(),
            SystemSettingsTestFixture.DEFAULT.environment(),
            SystemSettingsTestFixture.DEFAULT.backendNetwork(),
            new SystemSettings.StorageMedia(
                uploadExpiresSeconds,
                presignDefaultSeconds,
                presignMaxSeconds,
                base.mediaProcessTimeoutMillis(),
                base.thumbnailMaxDimension(),
                base.thumbnailQuality(),
                base.imageTier(),
                base.maxImagesPerRequest()),
            SystemSettingsTestFixture.DEFAULT.mux(),
            SystemSettingsTestFixture.DEFAULT.advanced()));
  }

  private int cleanupRowCount() {
    return jdbc.queryForObject("select count(*) from storage_object_cleanup", Integer.class);
  }

  private int uploadRowCount() {
    return jdbc.queryForObject("select count(*) from storage_upload", Integer.class);
  }

  private int blobRowCount() {
    return jdbc.queryForObject("select count(*) from storage_blob", Integer.class);
  }

  private int advisoryLockCount() {
    return jdbc.queryForObject(
        "select count(*) from pg_locks where locktype = 'advisory' and granted", Integer.class);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for the S3 interleaving latch");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }
}
