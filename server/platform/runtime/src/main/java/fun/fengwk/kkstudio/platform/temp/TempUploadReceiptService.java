package fun.fengwk.kkstudio.platform.temp;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.ArchiveSource;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Snapshot;

import java.util.Objects;
import java.util.UUID;

/** Internal ports for Temp receipts. No browser endpoint, Blob hold, or object-store writes. */
@Service
public class TempUploadReceiptService {
  private final TempUploadReceiptRepository receipts;

  private final UUID deploymentId;
  private final IdGenerator ids;

  public TempUploadReceiptService(
      TempUploadReceiptRepository receipts, StudioNoiseKeys identity, IdGenerator ids) {
    this.deploymentId = identity.deploymentId();
    this.receipts = receipts;
    this.ids = ids;
  }

  /**
   * Only a trusted publication handler may call this, with verified host facts and upload intent.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Long register(Registration publication) {
    Long id = ids.nextId();
    if (receipts.insertIfNew(id, publication)) {
      return id;
    }
    TempUploadReceipt existing =
        receipts
            .findActiveByEntry(publication.binding().environmentId(), publication.managedEntryId())
            .orElseThrow(TempUploadReceiptService::unavailable);
    if (!existing.registration().equals(publication)) {
      throw DomainException.conflict(
          "TEMP_RECEIPT_CONFLICT", "Managed entry was registered with different facts");
    }
    return existing.id();
  }

  /** Call within send acceptance, after resolving and authorizing its exact target and Actor. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Reference consume(Long receiptId, Binding send, Long sessionId, Long rootThreadId) {
    Objects.requireNonNull(send, "send");
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    if (send.targetSessionId() != null
        && (!sessionId.equals(send.targetSessionId())
            || !rootThreadId.equals(send.targetThreadId()))) {
      throw new IllegalArgumentException("Session and root Thread must match the send binding");
    }
    TempUploadReceipt receipt =
        receipts.lockActive(receiptId).orElseThrow(TempUploadReceiptService::unavailable);
    if (!receipt.registration().binding().equals(send)) {
      throw DomainException.forbidden(
          "TEMP_RECEIPT_BINDING_MISMATCH", "Temp receipt does not belong to this send target");
    }
    if (receipt.consumed()) {
      throw DomainException.conflict("TEMP_RECEIPT_CONSUMED", "Temp receipt was already consumed");
    }
    if (!receipts.markConsumed(receiptId, sessionId, rootThreadId)) {
      throw unavailable();
    }
    return reference(receipt.registration());
  }

  public Reference reference(Registration registration) {
    return registration.reference(deploymentId);
  }

  /** Reads publication facts once with the database's active flag at statement time. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Snapshot requireSnapshot(Long receiptId) {
    return receipts.findSnapshot(receiptId).orElseThrow(TempUploadReceiptService::unavailable);
  }

  /** Checks the database validity marker from the already-authorized snapshot. */
  public Reference activeReference(Snapshot snapshot) {
    requireActive(snapshot);
    return reference(snapshot.receipt().registration());
  }

  /** Checks active and consumed Session facts on the same snapshot used for read authorization. */
  public ArchiveSource archiveSource(Snapshot snapshot, Long sessionId) {
    requireActive(snapshot);
    return requireArchivedSource(snapshot.receipt(), sessionId);
  }

  private static void requireActive(Snapshot snapshot) {
    if (!snapshot.active()) {
      throw DomainException.notFoundReason("TEMP_RECEIPT_EXPIRED", "Temp receipt has expired");
    }
  }

  /**
   * Rechecks expiry after the slow host/object transfer, under locks in the archive transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public ArchiveSource lockArchiveSource(Long sessionId, Long receiptId) {
    // SELECT's deadline predicate may have been sampled before waiting for the row lock.
    receipts.lockActive(receiptId).orElseThrow(TempUploadReceiptService::unavailable);
    return requireArchivedSource(
        receipts.findActive(receiptId).orElseThrow(TempUploadReceiptService::unavailable),
        sessionId);
  }

  private ArchiveSource requireArchivedSource(TempUploadReceipt receipt, Long sessionId) {
    if (!sessionId.equals(receipt.consumedBySessionId())) {
      throw DomainException.forbidden(
          "TEMP_ARCHIVE_SCOPE", "Temp attachment does not belong to this Session");
    }
    return new ArchiveSource(reference(receipt.registration()), receipt.consumedByThreadId());
  }

  private static DomainException unavailable() {
    return DomainException.notFoundReason(
        "TEMP_RECEIPT_UNAVAILABLE", "Temp receipt is expired or missing");
  }
}
