package fun.fengwk.kkstudio.platform.environment.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService.Ticket;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService.TransferRequest;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUrlMethod;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Daemon 资源票据到全局 StorageUploadService 的适配契约测试。 */
class StorageDaemonResourceTicketServiceTest {

  private static final EnvironmentId ENVIRONMENT_ID = EnvironmentId.of(TestIds.id(30));
  private static final String INVOCATION_ID = UUID.randomUUID().toString();
  private static final String SHA256 =
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

  /** PENDING reservation 必须原样映射签名事实，并为无名资源生成稳定展示名。 */
  @Test
  void reserveMapsPendingUploadAndStableFallbackName() {
    StorageUploadService uploadService = mock(StorageUploadService.class);
    Long uploadId = TestIds.next();
    UUID transferId = UUID.randomUUID();
    StorageUploadPendingDTO pending = pendingUpload(uploadId);
    when(uploadService.reserveStaged(any())).thenReturn(pending);
    StorageDaemonResourceTicketService service = newService(uploadService);

    Ticket.Pending ticket =
        assertInstanceOf(
            Ticket.Pending.class,
            service.reserve(
                ENVIRONMENT_ID,
                INVOCATION_ID,
                new TransferRequest(transferId, "image/png", null, 123L, SHA256)));

    assertEquals(uploadId, ticket.uploadId());
    assertEquals("PUT", ticket.presignedPut().method());
    assertEquals("https://storage.example.test/upload", ticket.presignedPut().url());
    assertEquals(Map.of("x-amz-checksum-sha256", "checksum"), ticket.presignedPut().headers());
    assertEquals(
        Instant.parse("2026-07-28T10:01:00Z").toEpochMilli(),
        ticket.presignedPut().expiresAtEpochMs());

    ArgumentCaptor<StorageUploadReserveRequestDTO> requestCaptor =
        ArgumentCaptor.forClass(StorageUploadReserveRequestDTO.class);
    verify(uploadService).reserveStaged(requestCaptor.capture());
    StorageUploadReserveRequestDTO request = requestCaptor.getValue();
    assertEquals("resource-" + transferId, request.getFilename());
    assertEquals("image/png", request.getMediaType());
    assertEquals(123L, request.getSizeBytes());
    assertEquals(SHA256, request.getSha256());
  }

  /** 续签已完成上传返回 READY，只回传上传 owner id，不向 Daemon 暴露 blob id。 */
  @Test
  void renewMapsReadyUpload() {
    StorageUploadService uploadService = mock(StorageUploadService.class);
    Long uploadId = TestIds.next();
    when(uploadService.renewStaged(uploadId)).thenReturn(readyUpload(uploadId, TestIds.next()));
    StorageDaemonResourceTicketService service = newService(uploadService);

    Ticket.Ready ticket =
        assertInstanceOf(
            Ticket.Ready.class, service.renew(ENVIRONMENT_ID, INVOCATION_ID, uploadId));

    assertEquals(uploadId, ticket.uploadId());
  }

  /** commit 只能接受服务返回的同一 READY upload；错配或畸形状态必须收敛为无细节失败。 */
  @Test
  void commitRequiresMatchingReadyUpload() {
    StorageUploadService uploadService = mock(StorageUploadService.class);
    Long requested = TestIds.next();
    when(uploadService.complete(requested)).thenReturn(readyUpload(TestIds.next(), TestIds.next()));
    StorageDaemonResourceTicketService service = newService(uploadService);

    Ticket.Failed failed =
        assertInstanceOf(
            Ticket.Failed.class, service.commit(ENVIRONMENT_ID, INVOCATION_ID, requested));

    assertEquals("resource upload is unavailable", failed.message());
  }

  /** Daemon 后台协议将存储验证冲突转换成不泄漏内部细节的失败票据。 */
  @Test
  void commitMapsStorageVerificationToSafeFailure() {
    StorageUploadService uploads = mock(StorageUploadService.class);
    Long uploadId = TestIds.next();
    when(uploads.complete(uploadId))
        .thenThrow(DomainException.conflict("STORAGE_VERIFICATION", "private detail"));
    Ticket.Failed failure =
        assertInstanceOf(
            Ticket.Failed.class,
            newService(uploads).commit(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
    assertEquals("uploaded object is not ready yet", failure.message());
  }

  /** 存储异常和含秘密的异常原文绝不能穿透到 Daemon 控制面。 */
  @Test
  void storageFailureIsSanitized() {
    StorageUploadService uploadService = mock(StorageUploadService.class);
    when(uploadService.reserveStaged(any()))
        .thenThrow(new IllegalStateException("internal signed request must stay private"));
    StorageDaemonResourceTicketService service = newService(uploadService);

    Ticket.Failed failed =
        assertInstanceOf(
            Ticket.Failed.class,
            service.reserve(
                ENVIRONMENT_ID,
                INVOCATION_ID,
                new TransferRequest(UUID.randomUUID(), "image/png", "result.png", 123L, SHA256)));

    assertEquals("resource upload is unavailable", failed.message());
  }

  /** READY/PENDING 的必填字段必须在适配边界校验，reserve 与 renew 都不能把畸形状态交给会话核心。 */
  @Test
  void rejectsMalformedStorageUploadShape() {
    StorageUploadService uploadService = mock(StorageUploadService.class);
    Long uploadId = TestIds.next();
    StorageUploadPendingDTO malformedPending =
        new StorageUploadPendingDTO(
            uploadId.toString(),
            null,
            Instant.parse("2026-07-28T10:01:00Z"),
            null,
            null,
            null,
            null);
    StorageUploadReadyDTO malformedReady =
        new StorageUploadReadyDTO(
            uploadId.toString(),
            null,
            Instant.parse("2026-07-28T10:01:00Z"),
            null,
            null,
            null,
            null);
    when(uploadService.reserveStaged(any())).thenReturn(malformedPending);
    when(uploadService.renewStaged(uploadId))
        .thenReturn(malformedReady)
        .thenReturn(malformedPending);
    StorageDaemonResourceTicketService service = newService(uploadService);

    Ticket.Failed reserveFailed =
        assertInstanceOf(
            Ticket.Failed.class,
            service.reserve(
                ENVIRONMENT_ID,
                INVOCATION_ID,
                new TransferRequest(UUID.randomUUID(), "image/png", "result.png", 123L, SHA256)));
    assertEquals("resource upload is unavailable", reserveFailed.message());

    Ticket.Failed renewReadyFailed =
        assertInstanceOf(
            Ticket.Failed.class, service.renew(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
    assertEquals("resource upload is unavailable", renewReadyFailed.message());

    Ticket.Failed renewPendingFailed =
        assertInstanceOf(
            Ticket.Failed.class, service.renew(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
    assertEquals("resource upload is unavailable", renewPendingFailed.message());
  }

  /** 测试意图：失败票据与 release 异常写出去敏 WARN；commit 的 STORAGE_VERIFICATION 重试不写警告。 */
  @Test
  void ticketFailuresLogOperationIdAndExceptionTypeWithoutSecrets() {
    StorageUploadService uploads = mock(StorageUploadService.class);
    Long uploadId = TestIds.next();
    UUID transferId = UUID.randomUUID();
    when(uploads.reserveStaged(any()))
        .thenThrow(new IllegalStateException("secret-presigned-token"));
    when(uploads.renewStaged(uploadId))
        .thenThrow(new IllegalArgumentException("private-renew-secret"));
    when(uploads.complete(uploadId))
        .thenThrow(new IllegalStateException("private-commit-secret"))
        .thenThrow(DomainException.conflict("OTHER_CONFLICT", "private-domain-secret"))
        .thenThrow(DomainException.conflict("STORAGE_VERIFICATION", "private-verify-secret"));
    doThrow(new UnsupportedOperationException("private-release-secret"))
        .when(uploads)
        .delete(uploadId);

    Logger logger = (Logger) LoggerFactory.getLogger(StorageDaemonResourceTicketService.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      StorageDaemonResourceTicketService service = newService(uploads);

      Ticket.Failed reserveFailure =
          assertInstanceOf(
              Ticket.Failed.class,
              service.reserve(
                  ENVIRONMENT_ID,
                  INVOCATION_ID,
                  new TransferRequest(transferId, "image/png", "result.png", 123L, SHA256)));
      assertEquals("resource upload is unavailable", reserveFailure.message());
      assertEquals(1, logs.list.size());
      var reservation = logs.list.getFirst();
      assertEquals(Level.WARN, reservation.getLevel());
      assertEquals(
          "daemon resource ticket reserve failed errorType=IllegalStateException",
          reservation.getFormattedMessage());
      assertNull(reservation.getThrowableProxy());

      Ticket.Failed renewFailure =
          assertInstanceOf(
              Ticket.Failed.class, service.renew(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
      assertEquals("resource upload is unavailable", renewFailure.message());
      assertEquals(2, logs.list.size());
      assertWarn(
          logs.list.get(1),
          "renew",
          uploadId.toString(),
          "IllegalArgumentException",
          "private-renew-secret");

      Ticket.Failed commitFailure =
          assertInstanceOf(
              Ticket.Failed.class, service.commit(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
      assertEquals("resource upload is unavailable", commitFailure.message());
      assertEquals(3, logs.list.size());
      assertWarn(
          logs.list.get(2),
          "commit",
          uploadId.toString(),
          "IllegalStateException",
          "private-commit-secret");

      Ticket.Failed domainFailure =
          assertInstanceOf(
              Ticket.Failed.class, service.commit(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
      assertEquals("resource upload is unavailable", domainFailure.message());
      assertEquals(4, logs.list.size());
      assertWarn(
          logs.list.get(3),
          "commit",
          uploadId.toString(),
          "DomainException",
          "private-domain-secret");

      Ticket.Failed retryable =
          assertInstanceOf(
              Ticket.Failed.class, service.commit(ENVIRONMENT_ID, INVOCATION_ID, uploadId));
      assertEquals("uploaded object is not ready yet", retryable.message());
      assertEquals(4, logs.list.size());

      service.release(ENVIRONMENT_ID, INVOCATION_ID, uploadId);
      assertEquals(5, logs.list.size());
      assertWarn(
          logs.list.get(4),
          "release",
          uploadId.toString(),
          "UnsupportedOperationException",
          "private-release-secret");
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  private static void assertWarn(
      ILoggingEvent event, String operation, String id, String errorType, String secret) {
    assertEquals(Level.WARN, event.getLevel());
    String message = event.getFormattedMessage();
    assertTrue(message.contains(operation), message);
    assertTrue(message.contains(id), message);
    assertTrue(message.contains(errorType), message);
    assertFalse(message.contains(secret), message);
    assertNull(event.getThrowableProxy());
  }

  private static StorageDaemonResourceTicketService newService(StorageUploadService uploadService) {
    return new StorageDaemonResourceTicketService(uploadService);
  }

  private static StorageUploadPendingDTO pendingUpload(Long uploadId) {
    return new StorageUploadPendingDTO(
        uploadId.toString(),
        presignedPut(),
        Instant.parse("2026-07-28T10:01:00Z"),
        null,
        null,
        null,
        null);
  }

  private static StorageUploadReadyDTO readyUpload(Long uploadId, Long blobId) {
    return new StorageUploadReadyDTO(
        uploadId.toString(),
        blobId.toString(),
        Instant.parse("2026-07-28T10:01:00Z"),
        null,
        null,
        null,
        null);
  }

  private static StoragePresignedUrlDTO presignedPut() {
    return StoragePresignedUrlDTO.builder()
        .method(StorageUrlMethod.PUT)
        .url("https://storage.example.test/upload")
        .headers(Map.of("x-amz-checksum-sha256", "checksum"))
        .expiresAt(Instant.parse("2026-07-28T10:01:00Z"))
        .build();
  }
}
