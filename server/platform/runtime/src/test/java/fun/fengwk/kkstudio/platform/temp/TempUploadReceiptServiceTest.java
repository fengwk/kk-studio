package fun.fengwk.kkstudio.platform.temp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Snapshot;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

class TempUploadReceiptServiceTest {
  @Test
  void readsOnceAndEvaluatesValidityAndArchiveTargetOnTheReturnedSnapshot() {
    TempUploadReceiptRepository repository = mock(TempUploadReceiptRepository.class);
    var service = new TempUploadReceiptService(repository);
    UUID receiptId = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID root = UUID.randomUUID();
    var receipt =
        new TempUploadReceipt(
            new Registration(
                new Binding(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    session,
                    root,
                    null,
                    environment,
                    "/work"),
                receiptId,
                "a.txt",
                "text/plain",
                1,
                "a".repeat(64),
                Instant.now().plusSeconds(60)),
            session,
            root);
    var active = new Snapshot(receipt, true);
    when(repository.findSnapshot(receiptId))
        .thenReturn(Optional.of(active), Optional.of(new Snapshot(receipt, false)));

    assertEquals(receipt, service.requireSnapshot(receiptId).receipt());
    assertEquals(receipt.registration().reference(), service.activeReference(active));
    var source = service.archiveSource(active, session);
    assertEquals(receipt.registration().reference(), source.reference());
    assertEquals(root, source.rootThreadId());
    assertEquals(
        "TEMP_ARCHIVE_SCOPE",
        assertThrows(DomainException.class, () -> service.archiveSource(active, UUID.randomUUID()))
            .reason());

    Snapshot expired = service.requireSnapshot(receiptId);
    assertEquals(
        "TEMP_RECEIPT_EXPIRED",
        assertThrows(DomainException.class, () -> service.activeReference(expired)).reason());
    assertEquals(
        "TEMP_RECEIPT_EXPIRED",
        assertThrows(DomainException.class, () -> service.archiveSource(expired, session))
            .reason());

    verify(repository, times(2)).findSnapshot(receiptId);
    verifyNoMoreInteractions(repository);
  }
}
