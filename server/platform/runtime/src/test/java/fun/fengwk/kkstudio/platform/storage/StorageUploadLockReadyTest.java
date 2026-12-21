package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.StorageUploadAssertions.assertStorageVerification;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallbackWithoutResult;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * {@code lockReady} 消费契约的 PostgreSQL 集成测试（内存 S3 假件）。
 *
 * <p>覆盖 READY 消费返回权威文件名并持久化 cleanup request、PENDING / 过期 / 不存在确定性拒绝，以及外层事务加入
 * （提交可见、回滚整体还原——事务边界内绝不半消费）。
 */
@Import({
  StorageS3TestConfiguration.class,
  StorageUploadLockReadyTest.StorageUploadWakeupTestConfiguration.class
})
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
class StorageUploadLockReadyTest extends PostgresSpringTestSupport {

  @Autowired private StorageUploadService storageUploadService;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private StorageMaintenanceWakeup maintenanceWakeup;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  private TransactionTemplate tx;
  private StorageIntegrationSupport storage;

  @BeforeEach
  void resetS3AndBuildTransactionTemplate() {
    s3Storage.clear();
    clearInvocations(maintenanceWakeup);
    storage = new StorageIntegrationSupport(storageUploadService, s3Storage, jdbc);
    tx = new TransactionTemplate(transactionManager);
  }

  @AfterEach
  void everyS3CallRunsOutsideDatabaseTransactions() {
    assertTrue(
        s3Storage.networkCalls().stream()
            .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive),
        "S3 calls must run outside database transactions: " + s3Storage.networkCalls());
  }

  @Test
  void ownershipSeparatesUsersAndTrustedStaging() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'x', 'USER'), (?, ?, 'x', 'USER')",
        first,
        "owner-" + first.toString().substring(0, 8),
        second,
        "owner-" + second.toString().substring(0, 8));
    byte[] bytes = "ownership".getBytes(StandardCharsets.UTF_8);
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("own.txt");
    request.setMediaType("text/plain");
    request.setSizeBytes((long) bytes.length);
    request.setSha256(storage.sha256Hex(bytes));
    StorageUploadDTO pending = storageUploadService.reserve(request, first);
    storage.putUploadContent(pending.getId(), bytes, "text/plain");
    assertThrows(
        DomainException.class,
        () -> storageUploadService.complete(UUID.fromString(pending.getId()), second));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_blob where sha256 = ?",
            Integer.class,
            storage.sha256Hex(bytes)));
    storageUploadService.complete(UUID.fromString(pending.getId()), first);
    assertThrows(
        DomainException.class,
        () ->
            tx.execute(
                status ->
                    storageUploadService.lockReady(UUID.fromString(pending.getId()), second)));
    assertEquals(
        "own.txt",
        tx.execute(
                status -> storageUploadService.lockReady(UUID.fromString(pending.getId()), first))
            .filename());
    assertThrows(
        DomainException.class,
        () -> storageUploadService.delete(UUID.fromString(pending.getId()), second));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ? and cleanup_requested_at is null",
            Integer.class,
            UUID.fromString(pending.getId())));
    storageUploadService.delete(UUID.fromString(pending.getId()), first);
    StorageUploadService.StagedUpload staged =
        storageUploadService.stage(
            "trusted.txt", "text/plain", new ByteArrayInputStream(bytes), bytes.length);
    assertEquals(
        staged.blobId(),
        tx.execute(
                status ->
                    storageUploadService.lockReady(
                        staged.uploadId(),
                        StorageIntegrationSupport.ownerOf(jdbc, staged.uploadId())))
            .blobId());
  }

  @Test
  void lockReadyConsumesReadyUploadAndReturnsAuthoritativeFilename() {
    byte[] content = "attachment".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        storage.reserve("report.txt", "text/plain", content.length, storage.sha256Hex(content));
    storage.putUploadContent(pending.getId(), content, "text/plain");
    StorageUploadReadyDTO ready =
        (StorageUploadReadyDTO)
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));

    StorageUploadService.ReadyUpload consumed =
        tx.execute(
            status ->
                storageUploadService.lockReady(
                    UUID.fromString(ready.getId()),
                    StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(ready.getId()))));

    assertEquals(UUID.fromString(ready.getBlobId()), consumed.blobId());
    assertEquals(
        "report.txt", consumed.filename(), "authoritative filename must come from the upload row");
    // lockReady 只锁定并返回消费事实；调用方 delete 在同一事务内持久化 cleanup request。
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?",
            Integer.class,
            UUID.fromString(ready.getId())),
        "lockReady alone must keep the row until the caller deletes it");
    assertEquals(
        1L,
        storage.blobRefCount(ready.getBlobId()),
        "consuming the upload must not release the blob; the owner releases separately");
    assertTrue(
        s3Storage.hasObject(StorageObjectKeys.blobOriginal(UUID.fromString(ready.getBlobId()))));
    s3Storage.clearNetworkCalls();
    storageUploadService.delete(UUID.fromString(ready.getId()));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ? and cleanup_requested_at is not null",
            Integer.class,
            UUID.fromString(ready.getId())));
    assertTrue(
        s3Storage.networkCalls().isEmpty(),
        "consuming delete must not perform S3 I/O before maintenance");
    verify(maintenanceWakeup, atLeastOnce()).wake();
    assertEquals(1, storageUploadService.expireOnce());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?",
            Integer.class,
            UUID.fromString(ready.getId())),
        "maintenance consumes the requested upload row");
  }

  @Test
  void lockReadyRejectsPendingUploadAndKeepsRow() {
    StorageUploadDTO pending =
        storage.reserve(
            "pending.bin", "application/octet-stream", 1, storage.sha256Hex(new byte[] {1}));
    assertStorageVerification(
        () ->
            tx.execute(
                status ->
                    storageUploadService.lockReady(
                        UUID.fromString(pending.getId()),
                        StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())))),
        "PENDING");
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?",
            Integer.class,
            UUID.fromString(pending.getId())),
        "rejected PENDING upload must remain consumable later");
  }

  @Test
  void lockReadyRejectsExpiredUpload() {
    byte[] content = "stale".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        storage.reserve(
            "stale.bin", "application/octet-stream", content.length, storage.sha256Hex(content));
    storage.putUploadContent(pending.getId(), content, "application/octet-stream");
    StorageUploadReadyDTO ready =
        (StorageUploadReadyDTO)
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    storage.backdateUpload(ready.getId());

    assertStorageVerification(
        () ->
            tx.execute(
                status ->
                    storageUploadService.lockReady(
                        UUID.fromString(ready.getId()),
                        StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(ready.getId())))),
        "expired");
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?",
            Integer.class,
            UUID.fromString(ready.getId())));
  }

  @Test
  void lockReadyUnknownUploadThrowsNotFound() {
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () ->
                    tx.execute(
                        status ->
                            storageUploadService.lockReady(
                                UUID.randomUUID(),
                                StorageIntegrationSupport.ownerOf(jdbc, UUID.randomUUID()))))
            .code());
  }

  @Test
  void lockReadyJoinsOuterTransactionAndRollsBackAtomically() {
    byte[] content = "atomic".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        storage.reserve(
            "atomic.bin", "application/octet-stream", content.length, storage.sha256Hex(content));
    storage.putUploadContent(pending.getId(), content, "application/octet-stream");
    StorageUploadReadyDTO ready =
        (StorageUploadReadyDTO)
            storageUploadService.complete(
                UUID.fromString(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, UUID.fromString(pending.getId())));
    UUID uploadUuid = UUID.fromString(ready.getId());

    // 回滚：lockReady + delete 的消费标记必须随外层事务一并还原。
    try {
      tx.execute(
          new TransactionCallbackWithoutResult() {
            @Override
            protected void doInTransactionWithoutResult(TransactionStatus status) {
              storageUploadService.lockReady(
                  uploadUuid, StorageIntegrationSupport.ownerOf(jdbc, uploadUuid));
              storageUploadService.delete(uploadUuid);
              throw new IllegalStateException("force rollback");
            }
          });
    } catch (IllegalStateException expected) {
      // 预期回滚。
    }
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?", Integer.class, uploadUuid),
        "rollback must restore the consumed upload row");
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ? and cleanup_requested_at is not null",
            Integer.class,
            uploadUuid),
        "rollback must not persist the cleanup request");
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select ref_count from storage_blob where id = ?",
            Long.class,
            UUID.fromString(ready.getBlobId())),
        "rollback must not release the upload reference");
    verify(maintenanceWakeup, never()).wake();

    // 提交：消费生效。
    tx.execute(
        status -> {
          storageUploadService.lockReady(
              uploadUuid, StorageIntegrationSupport.ownerOf(jdbc, uploadUuid));
          storageUploadService.delete(uploadUuid);
          return null;
        });
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ? and cleanup_requested_at is not null",
            Integer.class,
            uploadUuid));
    verify(maintenanceWakeup, atLeastOnce()).wake();
    assertEquals(1, storageUploadService.expireOnce());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?", Integer.class, uploadUuid));
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class StorageUploadWakeupTestConfiguration {

    @Bean
    @Primary
    StorageMaintenanceWakeup storageUploadWakeup() {
      return mock(StorageMaintenanceWakeup.class);
    }
  }
}
