package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempArchiveStager;
import fun.fengwk.kkstudio.platform.temp.TempUploadArchiveRepository;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.ArchiveSource;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Transfers a verified host original into durable Session ownership. */
@Service
@Slf4j
public final class TempAttachmentArchiveService {
  private final TempUploadReceiptService receipts;
  private final TempRelayAuthorization authorization;
  private final TempUploadArchiveRepository archives;
  private final TempArchiveStager transfer;
  private final StorageUploadService uploads;
  private final SessionBlobRefManager refs;
  private final SpaceAccess access;
  private final SpaceRelations relations;
  private final ObjectProvider<ThreadWorkspaces> workspaces;
  private final SessionBlobAccess downloads;
  private final TransactionTemplate writes;

  // The composition root supplies the relay adapter; only first-time saves need it.
  TempAttachmentArchiveService(
      TempUploadReceiptService receipts,
      TempRelayAuthorization authorization,
      TempUploadArchiveRepository archives,
      TempArchiveStager transfer,
      StorageUploadService uploads,
      SessionBlobRefManager refs,
      SpaceAccess access,
      SpaceRelations relations,
      ObjectProvider<ThreadWorkspaces> workspaces,
      SessionBlobAccess downloads,
      PlatformTransactionManager transactions) {
    this.receipts = receipts;
    this.authorization = authorization;
    this.archives = archives;
    this.transfer = transfer;
    this.uploads = uploads;
    this.refs = refs;
    this.access = access;
    this.relations = relations;
    this.workspaces = workspaces;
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
    var source = authorization.authorizeArchive(actor, spaceId, sessionId, receiptId);
    requireSourceDirectory(sessionId, placement, source);
    UUID stagedUpload = transfer.stage(actor, spaceId, receiptId, source.reference()).uploadId();
    try {
      return Objects.requireNonNull(
          writes.execute(
              status ->
                  commitArchive(
                      actor, spaceId, sessionId, receiptId, placement, source, stagedUpload)));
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
      ArchiveSource source,
      UUID uploadId) {
    access.lockUse(
        actor,
        spaceId,
        List.of(new Asset(AssetKind.ENVIRONMENT, placement.environmentId())),
        false);
    if (!placement.equals(relations.lockPlacement(spaceId, sessionId).orElse(null))) {
      throw notFound();
    }
    // Placement locks are shared; the receipt lock serializes writers before the archive lookup.
    if (!source.equals(receipts.lockArchiveSource(sessionId, receiptId))) {
      throw notFound();
    }
    UUID blobId =
        archives
            .find(sessionId, receiptId)
            .orElseGet(
                () -> {
                  requireSourceDirectory(sessionId, placement, source);
                  UUID blob = uploads.lockReady(uploadId).blobId();
                  refs.retainRef(sessionId, blob);
                  archives.insert(sessionId, receiptId, blob);
                  return blob;
                });
    uploads.delete(uploadId);
    return blobId;
  }

  private void requireSourceDirectory(UUID sessionId, Placement placement, ArchiveSource source) {
    var reference = source.reference();
    if (!reference.environmentId().equals(placement.environmentId())) {
      throw notFound();
    }
    String cwd = placement.cwd();
    if (cwd == null) {
      ThreadWorkspaces resolver = workspaces.getIfAvailable();
      if (resolver == null) {
        throw notFound();
      }
      cwd =
          resolver
              .find(source.rootThreadId())
              .filter(
                  dir ->
                      sessionId.equals(dir.sessionId())
                          && placement.environmentId().equals(dir.environmentId()))
              .orElseThrow(TempAttachmentArchiveService::notFound)
              .cwd();
    }
    if (!reference.cwd().equals(cwd)) {
      throw notFound();
    }
  }

  public void requireDownload(UUID actor, UUID spaceId, UUID sessionId, UUID blobId) {
    requirePlacement(actor, spaceId, sessionId);
    downloads.requireSpaceActiveBlob(actor, sessionId, blobId);
  }

  private Placement requirePlacement(UUID actor, UUID spaceId, UUID sessionId) {
    return access
        .visiblePlacement(actor, sessionId)
        .filter(placement -> spaceId.equals(placement.spaceId()))
        .orElseThrow(TempAttachmentArchiveService::notFound);
  }

  private static DomainException notFound() {
    return DomainException.notFound("session");
  }
}
