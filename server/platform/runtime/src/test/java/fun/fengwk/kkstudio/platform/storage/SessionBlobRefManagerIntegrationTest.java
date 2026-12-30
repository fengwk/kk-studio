package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * {@code session_blob_ref} 显式 manager 的 PostgreSQL 集成测试。
 *
 * <p>覆盖 retain/release 与 ref_count 账本成对维护（含重复 retain/release 幂等）、release 到零切 DELETING、 MANDATORY
 * 传播（事务外调用确定性拒绝），以及 listBlobIds 枚举。
 */
@Import({StorageS3TestConfiguration.class})
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
class SessionBlobRefManagerIntegrationTest extends PostgresSpringTestSupport {

  private static final Long SESSION_A = 101L;
  private static final Long SESSION_B = 102L;

  @Autowired private StorageUploadService storageUploadService;
  @Autowired private StorageBlobManager storageBlobManager;
  @Autowired private SessionBlobRefManager refManager;
  @Autowired private StorageFileGrants grants;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  // 本类手动驱动回收，避免后台维护线程先认领或删除同一上传及 blob。
  @MockitoBean private StorageMaintenance storageMaintenance;

  private TransactionTemplate tx;
  private StorageIntegrationSupport storage;

  @BeforeEach
  void resetS3AndBuildTransactionTemplate() {
    s3Storage.clear();
    storage = new StorageIntegrationSupport(storageUploadService, s3Storage, jdbc);
    tx = new TransactionTemplate(transactionManager);
    seedSession(SESSION_A);
    seedSession(SESSION_B);
  }

  @AfterEach
  void everyS3CallRunsOutsideDatabaseTransactions() {
    assertTrue(
        s3Storage.networkCalls().stream()
            .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive),
        "S3 calls must run outside database transactions: " + s3Storage.networkCalls());
  }

  /** session_blob_ref.session_id 是 RESTRICT FK：先建真实 session 行。 */
  private void seedSession(Long sessionId) {
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, ?, current_timestamp)",
        sessionId,
        "test-session");
  }

  @Test
  void grantsRequireFormalHoldsAndDoNotReviveAfterDeduplication() {
    byte[] content = "grant-lifecycle".getBytes(StandardCharsets.UTF_8);
    Long blobId = Long.valueOf(storage.completeFirstUpload(content));
    assertThrows(DomainException.class, () -> tx.execute(status -> grants.issue(blobId)));

    var token =
        tx.execute(
            status -> {
              refManager.retainRef(SESSION_A, blobId);
              refManager.retainRef(SESSION_B, blobId);
              return grants.issue(blobId);
            });
    assertEquals(4, token.version());
    assertEquals(blobId, grants.resolve(token).orElseThrow());
    assertEquals(Map.of(token, blobId), grants.resolveAll(List.of(token, TestIds.key(1), token)));
    assertEquals(
        Sha256.hex(token.toString()),
        jdbc.queryForObject(
            "select token_hash from storage_file_grant where blob_id = ?", String.class, blobId));

    tx.executeWithoutResult(status -> refManager.releaseRef(SESSION_A, blobId));
    assertEquals(blobId, grants.resolve(token).orElseThrow());
    tx.executeWithoutResult(
        status -> {
          refManager.releaseRef(SESSION_B, blobId);
          assertTrue(grants.resolve(token).isEmpty());
          status.setRollbackOnly();
        });
    assertEquals(blobId, grants.resolve(token).orElseThrow());
    tx.executeWithoutResult(status -> refManager.releaseRef(SESSION_B, blobId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_file_grant where blob_id = ?", Integer.class, blobId));
    assertEquals(blobId, Long.valueOf(storage.completeFirstUpload(content)));
    tx.executeWithoutResult(status -> refManager.retainRef(SESSION_A, blobId));
    assertTrue(grants.resolve(token).isEmpty());
  }

  @Test
  void retainAndReleaseMaintainExactlyOneRefCountPerRefRow() {
    String blobId = storage.completeFirstUpload("ref-accounting".getBytes(StandardCharsets.UTF_8));
    Long blobUuid = Long.valueOf(blobId);

    tx.execute(
        status -> {
          refManager.retainRef(SESSION_A, blobUuid);
          return null;
        });
    assertTrue(refManager.contains(SESSION_A, blobUuid));
    assertEquals(2L, storage.blobRefCount(blobId), "first ref row must retain exactly once");
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            Integer.class,
            SESSION_A,
            blobUuid));

    // 重复 retain：ref 行已存在，必须 no-op（不重复计数）。
    tx.execute(
        status -> {
          refManager.retainRef(SESSION_A, blobUuid);
          return null;
        });
    assertEquals(
        2L, storage.blobRefCount(blobId), "repeat retain on the same ref must not double count");

    // 不同 Session：新 ref 行 + 再一次 retain。
    tx.execute(
        status -> {
          refManager.retainRef(SESSION_B, blobUuid);
          return null;
        });
    assertEquals(3L, storage.blobRefCount(blobId));
    assertEquals(2, jdbc.queryForObject("select count(*) from session_blob_ref", Integer.class));

    // release：逐行释放，删除后幂等 no-op。
    tx.execute(
        status -> {
          refManager.releaseRef(SESSION_A, blobUuid);
          return null;
        });
    assertEquals(2L, storage.blobRefCount(blobId));
    assertFalse(refManager.contains(SESSION_A, blobUuid));
    tx.execute(
        status -> {
          refManager.releaseRef(SESSION_A, blobUuid);
          return null;
        });
    assertEquals(
        2L, storage.blobRefCount(blobId), "release of a missing ref must be idempotent no-op");
    tx.execute(
        status -> {
          refManager.releaseRef(SESSION_B, blobUuid);
          return null;
        });
    assertEquals(1L, storage.blobRefCount(blobId));
  }

  @Test
  void releaseToZeroTransitionsBlobToDeletingAndCleansObjects() {
    byte[] content = "zero".getBytes(StandardCharsets.UTF_8);
    StorageUploadDTO pending =
        storage.reserve(
            "zero.bin", "application/octet-stream", content.length, storage.sha256Hex(content));
    storage.putUploadContent(pending.getId(), content, "application/octet-stream");
    StorageUploadReadyDTO ready =
        (StorageUploadReadyDTO)
            storageUploadService.complete(
                Long.valueOf(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, Long.valueOf(pending.getId())));
    Long uploadUuid = Long.valueOf(ready.getId());
    Long blobUuid = Long.valueOf(ready.getBlobId());
    s3Storage.putDirect(StorageObjectKeys.blobPreview(blobUuid), content, "image/webp");
    assertTrue(s3Storage.hasObject(StorageObjectKeys.blobOriginal(blobUuid)));
    assertTrue(s3Storage.hasObject(StorageObjectKeys.blobPreview(blobUuid)));
    tx.execute(
        status -> {
          refManager.retainRef(SESSION_A, blobUuid);
          return null;
        });
    assertEquals(2L, storage.blobRefCount(ready.getBlobId()));

    // delete 只标记 upload 清理并释放它的 owner；行仍保留到异步 finalize。
    storageUploadService.delete(uploadUuid);
    assertEquals(1L, storage.blobRefCount(ready.getBlobId()));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ? and cleanup_requested_at is not null",
            Integer.class,
            uploadUuid));
    // Session 引用行先删再 release；upload 的 FK 仍在，blob 行只能在 upload finalize 后删除。
    tx.execute(
        status -> {
          refManager.releaseRef(SESSION_A, blobUuid);
          return null;
        });
    assertEquals(0L, storage.blobRefCount(ready.getBlobId()));
    assertEquals(1, storageUploadService.expireOnce(), "upload cleanup must precede blob sweep");
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload where id = ?", Integer.class, uploadUuid));
    assertEquals(1, storageBlobManager.sweepDeleting());

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_blob where id = ?", Integer.class, blobUuid),
        "release to zero must delete the DELETING row after commit");
    assertFalse(s3Storage.hasObject(StorageObjectKeys.blobOriginal(blobUuid)));
    assertFalse(s3Storage.hasObject(StorageObjectKeys.blobPreview(blobUuid)));
    assertEquals(0, jdbc.queryForObject("select count(*) from session_blob_ref", Integer.class));
  }

  @Test
  void retainRefRejectsUnknownBlobViaForeignKey() {
    // 未知 blob：ref 行 INSERT 先于 retain，由 RESTRICT FK 确定性拒绝并整体回滚。
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            tx.execute(
                status -> {
                  refManager.retainRef(SESSION_A, nextId());
                  return null;
                }));
    assertEquals(
        0,
        jdbc.queryForObject("select count(*) from session_blob_ref", Integer.class),
        "FK rejection must leave no ref row");
  }

  @Test
  void retainRefRejectsDeletingBlobWithNotFound() {
    String blobId = storage.completeFirstUpload("deleting".getBytes(StandardCharsets.UTF_8));
    Long blobUuid = Long.valueOf(blobId);
    jdbc.update("update storage_blob set ref_count = 0 where id = ?", blobUuid);
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                tx.execute(
                    status -> {
                      refManager.retainRef(SESSION_A, blobUuid);
                      return null;
                    }));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("blob", error.resource());
  }

  @Test
  void mandatoryPropagationRejectsCallsOutsideTransaction() {
    assertThrows(
        IllegalTransactionStateException.class, () -> refManager.retainRef(SESSION_A, nextId()));
    assertThrows(
        IllegalTransactionStateException.class, () -> refManager.releaseRef(SESSION_A, nextId()));
  }
}
