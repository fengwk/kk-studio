package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempArchiveStager;
import fun.fengwk.kkstudio.platform.temp.TempUploadArchiveRepository;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Transfers a verified host original into durable Session ownership. */
@Service
@Slf4j
public final class TempAttachmentArchiveService {
  private final TempUploadReceiptService receipts;
  private final TempUploadArchiveRepository archives;
  private final TempArchiveStager transfer;
  private final StorageUploadService uploads;
  private final SessionBlobRefManager refs;
  private final SpaceAccess access;
  private final SpaceRelations relations;
  private final SessionBlobAccess downloads;
  private final TransactionTemplate writes;

  // The composition root supplies the relay adapter; only first-time saves need it.
  TempAttachmentArchiveService(
      TempUploadReceiptService receipts,
      TempUploadArchiveRepository archives,
      @Lazy TempArchiveStager transfer,
      StorageUploadService uploads,
      SessionBlobRefManager refs,
      SpaceAccess access,
      SpaceRelations relations,
      SessionBlobAccess downloads,
      PlatformTransactionManager transactions) {
    this.receipts = receipts;
    this.archives = archives;
    this.transfer = transfer;
    this.uploads = uploads;
    this.refs = refs;
    this.access = access;
    this.relations = relations;
    this.downloads = downloads;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public @Nullable UUID find(UUID actor, UUID spaceId, UUID sessionId, UUID receiptId) {
    requirePlacement(actor, spaceId, sessionId);
    return archives.find(sessionId, receiptId).orElse(null);
  }

  public UUID archive(UUID actor, UUID spaceId, UUID sessionId, UUID receiptId) {
    var placement = requirePlacement(actor, spaceId, sessionId);
    var existing = archives.find(sessionId, receiptId);
    if (existing.isPresent()) {
      return existing.get();
    }
    var source = receipts.authorizeArchive(actor, spaceId, sessionId, receiptId);
    if (!source.environmentId().equals(placement.environmentId())
        || !source.cwd().equals(placement.cwd())) {
      throw notFound();
    }
    UUID stagedUpload = transfer.stage(actor, spaceId, receiptId, source).uploadId();
    try {
      return Objects.requireNonNull(
          writes.execute(
              status ->
                  commitArchive(actor, spaceId, sessionId, receiptId, placement, stagedUpload)));
    } catch (RuntimeException failure) {
      try {
        uploads.delete(stagedUpload);
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
        log.warn("Temp archive staging cleanup deferred: {}", cleanup.getClass().getSimpleName());
      }
      throw failure;
    }
  }

  private UUID commitArchive(
      UUID actor,
      UUID spaceId,
      UUID sessionId,
      UUID receiptId,
      Placement placement,
      UUID uploadId) {
    access.lockUse(
        actor,
        spaceId,
        List.of(new Asset(AssetKind.ENVIRONMENT, placement.environmentId())),
        false);
    if (!placement.equals(
        relations.lockPlacement(spaceId, ItemKind.SESSION, sessionId).orElse(null))) {
      throw notFound();
    }
    // Placement locks are shared; the receipt lock serializes writers before the archive lookup.
    receipts.lockArchiveSource(sessionId, receiptId);
    UUID blobId =
        archives
            .find(sessionId, receiptId)
            .orElseGet(
                () -> {
                  UUID blob = uploads.lockReady(uploadId).blobId();
                  refs.retainRef(sessionId, blob);
                  archives.insert(sessionId, receiptId, blob);
                  return blob;
                });
    uploads.delete(uploadId);
    return blobId;
  }

  public void requireDownload(UUID actor, UUID spaceId, UUID sessionId, UUID blobId) {
    requirePlacement(actor, spaceId, sessionId);
    downloads.requireSpaceActiveBlob(actor, sessionId, blobId);
  }

  private Placement requirePlacement(UUID actor, UUID spaceId, UUID sessionId) {
    return access
        .visiblePlacement(actor, ItemKind.SESSION, sessionId)
        .filter(placement -> spaceId.equals(placement.spaceId()))
        .orElseThrow(TempAttachmentArchiveService::notFound);
  }

  private static DomainException notFound() {
    return DomainException.notFound("session");
  }
}
