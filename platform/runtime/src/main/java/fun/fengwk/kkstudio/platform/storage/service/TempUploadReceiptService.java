package fun.fengwk.kkstudio.platform.storage.service;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.storage.persistence.TempUploadReceiptRepository;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Registration;

import java.util.Objects;
import java.util.UUID;

/** Internal ports for Temp receipts. No browser endpoint, Blob hold, or object-store writes. */
@Service
public class TempUploadReceiptService {
  private final TempUploadReceiptRepository receipts;
  private final ObjectProvider<ChatSpaceAccess> access;

  public TempUploadReceiptService(
      TempUploadReceiptRepository receipts, ObjectProvider<ChatSpaceAccess> access) {
    this.receipts = receipts;
    // The product composition root supplies ChatSpaceAccess; registration and consumption do not
    // need it.
    this.access = access;
  }

  /**
   * Only a trusted publication handler may call this, with verified host facts and upload intent.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public UUID register(Registration publication) {
    UUID id = publication.managedEntryId();
    if (!receipts.insertIfNew(publication)) {
      TempUploadReceipt existing =
          receipts.find(id).orElseThrow(TempUploadReceiptService::unavailable);
      if (!existing.registration().equals(publication)) {
        throw DomainException.conflict(
            "TEMP_RECEIPT_CONFLICT", "Managed entry was registered with different facts");
      }
    }
    return id;
  }

  /** Call within send acceptance, after resolving and authorizing its exact target and Actor. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Reference consume(UUID receiptId, Binding send, UUID sessionId) {
    Objects.requireNonNull(send, "send");
    Objects.requireNonNull(sessionId, "sessionId");
    if (send.harnessSessionId() != null && !sessionId.equals(send.harnessSessionId())) {
      throw new IllegalArgumentException("Session must match the send binding");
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
    if (!receipts.markConsumed(receiptId, sessionId)) {
      throw unavailable();
    }
    return receipt.registration().reference();
  }

  /** Checks Studio authorization only; the host must still grant a read lease for this entry. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Reference authorizeRead(UUID actorId, UUID chatSpaceId, UUID receiptId) {
    var active = receipts.findActive(receiptId);
    Registration receipt =
        active
            .or(() -> receipts.find(receiptId))
            .orElseThrow(TempUploadReceiptService::unavailable)
            .registration();
    Binding binding = receipt.binding();
    if (!binding.chatSpaceId().equals(chatSpaceId)
        || !access.getObject().canUseEnv(actorId, binding.environmentId(), binding.chatSpaceId())) {
      throw DomainException.forbidden(
          "TEMP_RECEIPT_READ_FORBIDDEN", "Temp entry is not accessible in this space");
    }
    if (active.isEmpty()) {
      throw DomainException.notFoundReason("TEMP_RECEIPT_EXPIRED", "Temp receipt has expired");
    }
    return receipt.reference();
  }

  /** Requires the receipt to have been accepted into this existing Session. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Reference authorizeArchive(UUID actorId, UUID spaceId, UUID sessionId, UUID receiptId) {
    Reference reference = authorizeRead(actorId, spaceId, receiptId);
    requireArchivedSource(
        receipts.findActive(receiptId).orElseThrow(TempUploadReceiptService::unavailable),
        sessionId);
    return reference;
  }

  /**
   * Rechecks expiry after the slow host/object transfer, under locks in the archive transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockArchiveSource(UUID sessionId, UUID receiptId) {
    // SELECT's deadline predicate may have been sampled before waiting for the row lock.
    receipts.lockActive(receiptId).orElseThrow(TempUploadReceiptService::unavailable);
    requireArchivedSource(
        receipts.findActive(receiptId).orElseThrow(TempUploadReceiptService::unavailable),
        sessionId);
  }

  private static void requireArchivedSource(TempUploadReceipt receipt, UUID sessionId) {
    if (!sessionId.equals(receipt.consumedBySessionId())) {
      throw DomainException.forbidden(
          "TEMP_ARCHIVE_SCOPE", "Temp attachment does not belong to this Session");
    }
  }

  private static DomainException unavailable() {
    return DomainException.notFoundReason(
        "TEMP_RECEIPT_UNAVAILABLE", "Temp receipt is expired or missing");
  }
}
