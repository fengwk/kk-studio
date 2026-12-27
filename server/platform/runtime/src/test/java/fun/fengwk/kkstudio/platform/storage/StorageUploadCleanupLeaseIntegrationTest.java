package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.StorageUploadAssertions.assertStorageVerification;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageUpload;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * {@code storage_upload} cleanup lease 的真实 PostgreSQL 集成测试。
 *
 * <p>覆盖候选列表只读、claim 在有效 lease 内唯一、lease 过期恢复、token fence、对象失败保留事实重试，以及 complete/consume 对 cleanup
 * 所有权的 fail-closed 语义。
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
      "kk-studio.storage.maintenance.cleanup-lease=100ms"
    })
class StorageUploadCleanupLeaseIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private StorageUploadRepository uploadRepository;
  @Autowired private StorageUploadService uploadService;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  // 本类直接验证 claim/lease SQL，禁用会异步 claim 同一批 upload 的后台 maintenance。
  @MockitoBean private StorageMaintenance storageMaintenance;

  private StorageIntegrationSupport storage;
  private TransactionTemplate tx;

  @BeforeEach
  void setUpStorage() {
    s3Storage.clear();
    storage = new StorageIntegrationSupport(uploadService, s3Storage, jdbc);
    tx = new TransactionTemplate(transactionManager);
  }

  @AfterEach
  void everyS3CallRunsOutsideDatabaseTransactions() {
    assertTrue(
        s3Storage.networkCalls().stream()
            .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive),
        "S3 calls must run outside database transactions: " + s3Storage.networkCalls());
  }

  /** 测试意图：候选列表只读——列出当下可清理的行供逐行处理，列出动作本身绝不写入 cleanup lease、不加行锁。 */
  @Test
  void candidateListingIsReadOnlyAndSelectsCleanupFacts() {
    List<UUID> expired = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      StorageUploadDTO upload =
          storage.reserve(
              "candidate-" + i + ".bin",
              "application/octet-stream",
              1,
              storage.sha256Hex(new byte[] {(byte) i}));
      storage.backdateUpload(upload.getId());
      expired.add(UUID.fromString(upload.getId()));
    }

    List<UUID> candidates =
        tx.execute(
            status -> uploadRepository.listCleanupCandidateIds(16, Instant.now(), Instant.now()));

    assertEquals(Set.copyOf(expired), Set.copyOf(candidates));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where cleanup_lease_token is not null",
            Integer.class),
        "candidate listing must not claim anything");
  }

  /** 三类候选按请求时间或创建时间、ID 统一截断；租约到期不再依赖当前 TTL。 */
  @Test
  void candidateListingMergesDisjointGroupsBeforeLimiting() {
    Instant now = Instant.parse("2026-01-02T00:00:00Z");
    Instant cutoff = now.minusSeconds(86400);
    jdbc.update(
        """
        insert into storage_upload (id, candidate_blob_id, filename, declared_media_type,
            declared_size_bytes, declared_sha256, created_at, cleanup_requested_at,
            cleanup_lease_token, cleanup_lease_until)
        select lpad(i::text, 32, '0')::uuid, gen_random_uuid(), 'test', 'text/plain', 1,
            repeat('a', 64),
            case when i in (3, 5) then ?::timestamptz else ? end,
            case when i in (1, 4) then ?::timestamptz when i = 6 then ? end,
            case when i in (3, 4, 6) then gen_random_uuid() end,
            case when i = 4 then ?::timestamptz when i in (3, 6) then ? end
        from generate_series(1, 6) i
        """,
        Timestamp.from(cutoff.plusSeconds(1)),
        Timestamp.from(cutoff),
        Timestamp.from(cutoff),
        Timestamp.from(now),
        Timestamp.from(now.plusMillis(1)),
        Timestamp.from(now));

    List<UUID> expected = List.of(new UUID(0, 1), new UUID(0, 2), new UUID(0, 3), new UUID(0, 6));
    assertEquals(expected, uploadRepository.listCleanupCandidateIds(10, now, cutoff));
    assertEquals(expected.subList(0, 3), uploadRepository.listCleanupCandidateIds(3, now, cutoff));
  }

  /** 测试意图：同一行的 cleanup claim 在 lease 有效期内只能有一个 owner，旧 token 永远不能 finalize。 */
  @Test
  void claimByIdIsExclusiveWhileLeaseIsHeldAndOldTokenCannotFinalize() {
    StorageUploadDTO pending =
        storage.reserve(
            "exclusive.bin", "application/octet-stream", 1, storage.sha256Hex(new byte[] {1}));
    storage.backdateUpload(pending.getId());
    UUID uploadId = UUID.fromString(pending.getId());
    Instant now = Instant.now();

    StorageUpload first =
        tx.execute(
            status ->
                uploadRepository.claimById(
                    uploadId, now, now.plusSeconds(30), token("first-token")));
    assertEquals(uploadId, first.getId());
    // RETURNING 与普通读取投影相同的所有字段。
    assertEquals(uploadRepository.getById(uploadId), first);

    assertNull(
        tx.execute(
            status ->
                uploadRepository.claimById(uploadId, now, now.plusSeconds(30), token("rival"))),
        "a valid lease must not be preempted by another owner");
    assertFalse(
        Boolean.TRUE.equals(
            tx.execute(status -> uploadRepository.finalizePending(uploadId, token("rival")))),
        "the losing owner must not finalize a row it does not own");
    assertTrue(
        Boolean.TRUE.equals(
            tx.execute(
                status -> uploadRepository.finalizePending(uploadId, token("first-token")))));
  }

  @Test
  void expiredLeaseCanBeReclaimedAndOldTokenCannotFinalize() {
    StorageUploadDTO pending =
        storage.reserve(
            "fence.bin", "application/octet-stream", 1, storage.sha256Hex(new byte[] {1}));
    storage.backdateUpload(pending.getId());
    UUID uploadId = UUID.fromString(pending.getId());
    Instant firstNow = Instant.now();

    StorageUpload first =
        tx.execute(
            status ->
                uploadRepository.claimById(
                    uploadId, firstNow, firstNow.plusMillis(100), token("first-token")));
    assertEquals(token("first-token"), first.getCleanupToken());
    assertNull(
        tx.execute(
            status ->
                uploadRepository.claimById(
                    uploadId,
                    firstNow.plusMillis(50),
                    firstNow.plusSeconds(1),
                    token("too-early"))),
        "a still-valid lease must not be reclaimed");

    StorageUpload reclaimed =
        tx.execute(
            status ->
                uploadRepository.claimById(
                    uploadId,
                    firstNow.plusMillis(101),
                    firstNow.plusSeconds(1),
                    token("second-token")));
    assertEquals(uploadId, reclaimed.getId());
    assertFalse(
        Boolean.TRUE.equals(
            tx.execute(status -> uploadRepository.finalizePending(uploadId, token("first-token")))),
        "stale owner must be fenced");
    assertTrue(
        Boolean.TRUE.equals(
            tx.execute(
                status -> uploadRepository.finalizePending(uploadId, token("second-token")))));
  }

  @Test
  void objectFailureKeepsLeaseAndRetriesAfterExpiry() {
    byte[] content = new byte[] {7};
    StorageUploadDTO pending =
        storage.reserve(
            "retry.bin", "application/octet-stream", content.length, storage.sha256Hex(content));
    storage.putUploadContent(pending.getId(), content, "application/octet-stream");
    storage.backdateUpload(pending.getId());
    UUID uploadId = UUID.fromString(pending.getId());
    String tempKey = StorageObjectKeys.uploadOriginal(uploadId);
    s3Storage.failNextDelete(tempKey, new IllegalStateException("temporary S3 failure"));

    assertEquals(0, uploadService.expireOnce());
    assertNotNull(
        jdbc.queryForObject(
            "select cleanup_lease_token from storage_upload where id = ?", String.class, uploadId),
        "failure must retain the lease instead of erasing cleanup ownership");
    assertTrue(s3Storage.hasObject(tempKey));

    jdbc.update(
        "update storage_upload set cleanup_lease_until = current_timestamp - interval '1 second'"
            + " where id = ?",
        uploadId);
    assertEquals(1, uploadService.expireOnce());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?", Integer.class, uploadId));
    assertFalse(s3Storage.hasObject(tempKey));
  }

  @Test
  void completeAndConsumeFailClosedOnceCleanupIsClaimed() {
    byte[] content = new byte[] {3};
    StorageUploadDTO pending =
        storage.reserve(
            "pending.bin", "application/octet-stream", content.length, storage.sha256Hex(content));
    storage.putUploadContent(pending.getId(), content, "application/octet-stream");
    UUID pendingId = UUID.fromString(pending.getId());
    Instant now = Instant.now();
    tx.execute(
        status ->
            uploadRepository.claimById(
                pendingId, now, now.plusSeconds(30), token("pending-cleanup")));
    assertStorageVerification(
        () -> uploadService.complete(pendingId, StorageIntegrationSupport.ownerOf(jdbc, pendingId)),
        "cleanup is already claimed");

    StorageUploadDTO readyPending =
        storage.reserve(
            "ready.bin", "application/octet-stream", content.length, storage.sha256Hex(content));
    storage.putUploadContent(readyPending.getId(), content, "application/octet-stream");
    StorageUploadDTO ready =
        uploadService.complete(
            UUID.fromString(readyPending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(readyPending.getId())));
    UUID readyId = UUID.fromString(ready.getId());
    tx.execute(
        status ->
            uploadRepository.claimById(readyId, now, now.plusSeconds(30), token("ready-cleanup")));

    assertStorageVerification(
        () ->
            tx.execute(
                status ->
                    uploadService.lockReady(
                        readyId, StorageIntegrationSupport.ownerOf(jdbc, readyId))),
        "cleanup is already claimed");
  }

  @Test
  void explicitCleanupRequestIsClaimedBeforeExpiry() {
    StorageUploadDTO pending =
        storage.reserve(
            "requested.bin", "application/octet-stream", 1, storage.sha256Hex(new byte[] {4}));
    UUID uploadId = UUID.fromString(pending.getId());

    s3Storage.clearNetworkCalls();
    uploadService.delete(uploadId);
    assertNotNull(
        jdbc.queryForObject(
            "select cleanup_requested_at from storage_upload where id = ?",
            Timestamp.class,
            uploadId));
    assertTrue(
        s3Storage.networkCalls().isEmpty(),
        "explicit delete must only persist a durable request before maintenance");

    StorageUpload claimed =
        tx.execute(
            status ->
                uploadRepository.claimById(
                    uploadId,
                    Instant.now(),
                    Instant.now().plusSeconds(30),
                    token("requested-node")));
    assertEquals(uploadId, claimed.getId());
    assertNotNull(claimed.getCleanupRequestedAt());
    assertTrue(
        Boolean.TRUE.equals(
            tx.execute(
                status -> uploadRepository.finalizePending(uploadId, token("requested-node")))));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?", Integer.class, uploadId));
  }

  @Test
  void explicitCleanupRequestFailsClosedForCompleteAndLockReady() {
    byte[] content = new byte[] {5};
    StorageUploadDTO pending =
        storage.reserve(
            "requested-pending.bin",
            "application/octet-stream",
            content.length,
            storage.sha256Hex(content));
    UUID pendingId = UUID.fromString(pending.getId());
    uploadService.delete(pendingId);
    s3Storage.clearNetworkCalls();
    assertStorageVerification(
        () -> uploadService.complete(pendingId, StorageIntegrationSupport.ownerOf(jdbc, pendingId)),
        "cleanup was requested");
    assertTrue(s3Storage.networkCalls().isEmpty(), "complete must fail before any S3 call");

    StorageUploadDTO readyPending =
        storage.reserve(
            "requested-ready.bin",
            "application/octet-stream",
            content.length,
            storage.sha256Hex(content));
    storage.putUploadContent(readyPending.getId(), content, "application/octet-stream");
    StorageUploadDTO ready =
        uploadService.complete(
            UUID.fromString(readyPending.getId()),
            StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(readyPending.getId())));
    UUID readyId = UUID.fromString(ready.getId());
    uploadService.delete(readyId);

    assertStorageVerification(
        () ->
            tx.execute(
                status ->
                    uploadService.lockReady(
                        readyId, StorageIntegrationSupport.ownerOf(jdbc, readyId))),
        "cleanup was requested");
  }

  private static UUID token(String value) {
    return UUID.nameUUIDFromBytes(("storage-cleanup-" + value).getBytes(StandardCharsets.UTF_8));
  }
}
