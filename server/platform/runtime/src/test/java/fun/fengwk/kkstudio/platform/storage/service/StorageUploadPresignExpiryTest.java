package fun.fengwk.kkstudio.platform.storage.service;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.media.FfmpegStorageMediaProbe;
import fun.fengwk.kkstudio.platform.storage.media.StorageBlobPreviewService;
import fun.fengwk.kkstudio.platform.storage.media.StorageMediaProperties;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignService;
import fun.fengwk.kkstudio.platform.storage.s3.S3PresignedUrl;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageUpload;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** 上传首次签发与续签共用同一签名时长换算，且只按预约到期事实判定上传有效期。 */
class StorageUploadPresignExpiryTest {

  private static final Instant CREATED = Instant.parse("2026-10-09T00:00:00Z");
  private static final long UPLOAD_TTL_SECONDS = 3600L;
  private static final long PRESIGN_MAX_SECONDS = 600L;

  /** 首次签发与续签请求相同的签名时长，并写入同一签名到期事实。 */
  @ParameterizedTest
  @ValueSource(longs = {UPLOAD_TTL_SECONDS, Integer.MAX_VALUE})
  void reserveAndRenewShareTheSameSignatureDurationFormula(long uploadTtl) {
    Long uploadId = nextId();
    Instant clockNow = CREATED;
    AtomicReference<Long> requestedSeconds = new AtomicReference<>();
    StorageUploadRepository repository = mock(StorageUploadRepository.class);
    StorageUploadService service =
        service(clockNow, clockNow, uploadId, requestedSeconds, uploadTtl, repository);
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename("a.bin");
    request.setMediaType("application/octet-stream");
    request.setSizeBytes(10L);
    request.setSha256("0".repeat(64));

    StorageUploadPendingDTO pending = service.reserveStaged(request);
    assertEquals(CREATED.plusSeconds(uploadTtl), pending.getExpiresAt());
    Instant signatureExpiry = CREATED.plusSeconds(PRESIGN_MAX_SECONDS);
    assertEquals(signatureExpiry, pending.getPresignedPut().getExpiresAt());
    verify(repository).recordPresignedPutExpiry(Long.valueOf(pending.getId()), signatureExpiry);
    long reserveSeconds = requestedSeconds.get();
    requestedSeconds.set(null);
    service.renewStaged(uploadId);

    assertEquals(PRESIGN_MAX_SECONDS, reserveSeconds);
    assertEquals(reserveSeconds, requestedSeconds.get());
  }

  /** 签名到期晚于预约到期时不误拒续签：预约有效期仍由 DTO expiresAt 表达，签名到期由 presignedPut.expiresAt 表达。 */
  @Test
  void renewalDoesNotRejectSignatureWhenSignerClockOverrunsReservationDeadline() {
    Instant renewNow = CREATED.plusSeconds(UPLOAD_TTL_SECONDS - 100L);
    Instant signerNow = renewNow.plusSeconds(2L);
    Long uploadId = nextId();

    StorageUploadPendingDTO renewed =
        (StorageUploadPendingDTO) service(renewNow, signerNow, uploadId).renewStaged(uploadId);

    assertEquals(CREATED.plusSeconds(UPLOAD_TTL_SECONDS), renewed.getExpiresAt());
    assertNotNull(renewed.getPresignedPut());
    assertEquals(signerNow.plusSeconds(100L), renewed.getPresignedPut().getExpiresAt());
  }

  private static StorageUploadService service(Instant clockNow, Instant signerNow, Long uploadId) {
    return service(
        clockNow,
        signerNow,
        uploadId,
        new AtomicReference<>(),
        UPLOAD_TTL_SECONDS,
        mock(StorageUploadRepository.class));
  }

  private static StorageUploadService service(
      Instant clockNow,
      Instant signerNow,
      Long uploadId,
      AtomicReference<Long> requestedSeconds,
      long uploadTtl,
      StorageUploadRepository uploadRepository) {
    StorageBlobRepository blobRepository = mock(StorageBlobRepository.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    S3StorageService s3StorageService = mock(S3StorageService.class);
    S3PresignService s3PresignService = mock(S3PresignService.class);
    StorageObjectCleanupService objectCleanupService = mock(StorageObjectCleanupService.class);
    StorageUploadOperationLock operationLock = mock(StorageUploadOperationLock.class);
    PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    when(s3StorageService.writeTimeout()).thenReturn(Duration.ofSeconds(10));
    when(operationLock.acquire(any(Long.class)))
        .thenAnswer(invocation -> mock(StorageUploadOperationLock.Handle.class));
    when(uploadRepository.insert(any())).thenReturn(true);
    when(uploadRepository.recordPresignedPutExpiry(any(), any())).thenReturn(true);
    when(uploadRepository.getById(any(Long.class)))
        .thenAnswer(invocation -> upload(uploadId, CREATED));
    when(s3PresignService.presignChecksummedCreateOnlyUpload(
            anyString(), anyString(), anyString(), anyLong()))
        .thenAnswer(
            invocation -> {
              long seconds = invocation.getArgument(3);
              requestedSeconds.set(seconds);
              return S3PresignedUrl.builder()
                  .method("PUT")
                  .url("https://s3.example/upload")
                  .headers(Map.of())
                  .expiresAt(signerNow.plusSeconds(seconds))
                  .build();
            });

    SystemSettings.StorageMedia media =
        new SystemSettings.StorageMedia(
            uploadTtl, 300L, PRESIGN_MAX_SECONDS, 30_000L, 512, 80, ImageInputTier.P1080, 20);
    SystemSettings defaults = SystemSettingsTestFixture.DEFAULT;
    SystemSettings settings =
        new SystemSettings(
            defaults.tool(),
            defaults.aiRuntime(),
            defaults.environment(),
            defaults.backendNetwork(),
            media,
            defaults.mux(),
            defaults.advanced());

    return new StorageUploadService(
        uploadRepository,
        blobRepository,
        blobManager,
        s3StorageService,
        s3PresignService,
        mock(FfmpegStorageMediaProbe.class),
        new StorageMediaProperties(),
        mock(StorageBlobPreviewService.class),
        objectCleanupService,
        operationLock,
        mock(ObjectProvider.class),
        SystemSettingsTestFixture.snapshot(settings),
        new StorageMaintenanceProperties(),
        Clock.fixed(clockNow, ZoneOffset.UTC),
        transactionManager,
        () -> nextId());
  }

  private static StorageUpload upload(Long uploadId, Instant createdAt) {
    StorageUpload upload = new StorageUpload();
    upload.setId(uploadId);
    upload.setCandidateBlobId(nextId());
    upload.setFilename("a.bin");
    upload.setDeclaredMediaType("application/octet-stream");
    upload.setDeclaredSize(10L);
    upload.setDeclaredSha256("0".repeat(64));
    upload.setCreatedAt(createdAt);
    return upload;
  }
}
