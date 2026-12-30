package fun.fengwk.kkstudio.platform.storage.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageUpload;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CancellationException;

class StorageUploadExpiryServiceTest {
  private final StorageUploadRepository repository = mock(StorageUploadRepository.class);
  private final StorageUploadOperationLock locks = mock(StorageUploadOperationLock.class);
  private final StorageUploadExpiryService service =
      new StorageUploadExpiryService(
          repository,
          mock(StorageBlobManager.class),
          mock(S3StorageService.class),
          mock(StorageObjectCleanupService.class),
          locks,
          SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
          Clock.systemUTC(),
          Duration.ofMinutes(1),
          Duration.ofMinutes(1),
          Duration.ofMinutes(1),
          new TransactionTemplate(mock(PlatformTransactionManager.class)));

  StorageUploadExpiryServiceTest() {
    when(repository.listCleanupCandidateIds(eq(16), any(), any())).thenReturn(List.of(1L, 2L));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void lockFailureWarnsAndNextCandidateFinalizes(boolean onClose) {
    if (onClose) {
      var first = mock(StorageUploadOperationLock.Handle.class);
      when(locks.tryAcquire(1L)).thenReturn(first);
      doThrow(new IllegalStateException()).when(first).close();
    } else {
      when(locks.tryAcquire(1L)).thenThrow(new IllegalStateException());
    }
    when(locks.tryAcquire(2L)).thenReturn(mock(StorageUploadOperationLock.Handle.class));
    StorageUpload upload = new StorageUpload();
    upload.setId(2L);
    upload.setCandidateBlobId(3L);
    upload.setCreatedAt(Instant.EPOCH);
    when(repository.getById(2L)).thenReturn(upload);
    when(repository.claimById(eq(2L), any(), any(), any())).thenReturn(upload);
    when(repository.finalizePending(eq(2L), any())).thenReturn(true);
    Logger logger = (Logger) LoggerFactory.getLogger(StorageUploadExpiryService.class);
    ListAppender<ILoggingEvent> events = new ListAppender<>();
    events.start();
    logger.addAppender(events);
    try {
      assertEquals(1, service.expireOnce());
      verify(repository).finalizePending(eq(2L), any());
      assertTrue(
          events.list.stream()
              .anyMatch(
                  event ->
                      event.getFormattedMessage().contains("upload 1: IllegalStateException")));
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @Test
  void normalCloseRestoringInterruptStopsBeforeNextLock() {
    var first = mock(StorageUploadOperationLock.Handle.class);
    when(locks.tryAcquire(1L)).thenReturn(first);
    doAnswer(
            ignored -> {
              Thread.currentThread().interrupt();
              return null;
            })
        .when(first)
        .close();
    try {
      assertEquals(0, service.expireOnce());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    verify(locks, never()).tryAcquire(2L);
  }

  @Test
  void interruptedLockFailureStopsBatch() {
    when(locks.tryAcquire(1L))
        .thenAnswer(
            ignored -> {
              Thread.currentThread().interrupt();
              throw new IllegalStateException();
            });
    try {
      assertThrows(IllegalStateException.class, service::expireOnce);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    verify(locks, never()).tryAcquire(2L);
  }

  @Test
  void cancellationStopsBatch() {
    when(locks.tryAcquire(1L)).thenThrow(new CancellationException());
    assertThrows(CancellationException.class, service::expireOnce);
    verify(locks, never()).tryAcquire(2L);
  }
}
