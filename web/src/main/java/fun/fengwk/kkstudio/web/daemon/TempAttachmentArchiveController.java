package fun.fengwk.kkstudio.web.daemon;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.persistence.SessionTempArchiveRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.TempUploadReceiptService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** An explicit save transfers a verified host original into durable Session ownership. */
@RestController
@Slf4j
class TempAttachmentArchiveController {
  private static final String ARCHIVE =
      "/api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive";
  private final TempUploadReceiptService receipts;
  private final SessionTempArchiveRepository archives;
  private final TempArchiveTransfer transfer;
  private final StorageUploadService uploads;
  private final SessionBlobRefManager refs;
  private final ChatSpaceAccess access;
  private final ChatSpaceRelations relations;
  private final TransactionTemplate writes;
  private final SessionBlobAccess downloads;
  private final StorageBlobContentService blobs;

  TempAttachmentArchiveController(
      TempUploadReceiptService receipts,
      SessionTempArchiveRepository archives,
      TempArchiveTransfer transfer,
      StorageUploadService uploads,
      SessionBlobRefManager refs,
      ChatSpaceAccess access,
      ChatSpaceRelations relations,
      PlatformTransactionManager transactions,
      SessionBlobAccess downloads,
      StorageBlobContentService blobs) {
    this.receipts = receipts;
    this.archives = archives;
    this.downloads = downloads;
    this.blobs = blobs;
    this.transfer = transfer;
    this.uploads = uploads;
    this.refs = refs;
    this.access = access;
    this.relations = relations;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public record ArchiveStatus(@Nullable UUID blobId) {}

  @GetMapping(ARCHIVE)
  public ArchiveStatus status(
      @PathVariable UUID spaceId,
      @PathVariable UUID sessionId,
      @PathVariable UUID receiptId,
      StudioPrincipal principal) {
    requirePlacement(principal.userId(), spaceId, sessionId);
    return new ArchiveStatus(archives.find(sessionId, receiptId).orElse(null));
  }

  @PostMapping(ARCHIVE)
  public ArchiveStatus archive(
      @PathVariable UUID spaceId,
      @PathVariable UUID sessionId,
      @PathVariable UUID receiptId,
      StudioPrincipal principal) {
    UUID actor = principal.userId();
    var visible = requirePlacement(actor, spaceId, sessionId);
    var existing = archives.find(sessionId, receiptId);
    if (existing.isPresent()) {
      return new ArchiveStatus(existing.get());
    }
    var source = receipts.authorizeArchive(actor, spaceId, sessionId, receiptId);
    if (!source.environmentId().equals(visible.environmentId())
        || !source.cwd().equals(visible.cwd())) {
      throw notFound();
    }
    var staged = transfer.stage(actor, spaceId, receiptId, source);
    try {
      return Objects.requireNonNull(
          writes.execute(
              status -> {
                access.lockUse(
                    actor,
                    spaceId,
                    List.of(new Asset(AssetKind.ENVIRONMENT, source.environmentId())),
                    false);
                if (!visible.equals(
                    relations.lockPlacement(spaceId, ItemKind.SESSION, sessionId).orElse(null))) {
                  throw notFound();
                }
                var previous = archives.find(sessionId, receiptId);
                UUID blobId;
                if (previous.isPresent()) {
                  blobId = previous.get();
                } else {
                  receipts.lockArchiveSource(sessionId, receiptId);
                  blobId = uploads.lockReady(staged.uploadId()).blobId();
                  refs.retainRef(sessionId, blobId);
                  archives.insert(sessionId, receiptId, blobId);
                }
                uploads.delete(staged.uploadId());
                return new ArchiveStatus(blobId);
              }));
    } catch (RuntimeException failure) {
      try {
        uploads.delete(staged.uploadId());
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
        log.warn("Temp archive staging cleanup deferred: {}", cleanup.getClass().getSimpleName());
      }
      throw failure;
    }
  }

  @GetMapping("/api/chat-spaces/{spaceId}/sessions/{sessionId}/blobs/{blobId}/download")
  public ResponseEntity<StreamingResponseBody> download(
      @PathVariable UUID spaceId,
      @PathVariable UUID sessionId,
      @PathVariable UUID blobId,
      StudioPrincipal principal) {
    UUID actor = principal.userId();
    requireDownload(actor, spaceId, sessionId, blobId);
    StreamingResponseBody body =
        output -> {
          requireDownload(actor, spaceId, sessionId, blobId);
          blobs.withBlobStream(
              blobId,
              ReadDeadline.after(Duration.ofMinutes(5)),
              input -> {
                try {
                  input.transferTo(output);
                  return null;
                } catch (IOException ex) {
                  throw new UncheckedIOException(ex);
                }
              });
        };
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
        .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
        .header("X-Content-Type-Options", "nosniff")
        .body(body);
  }

  private void requireDownload(UUID actor, UUID spaceId, UUID sessionId, UUID blobId) {
    requirePlacement(actor, spaceId, sessionId);
    downloads.requireChatSpaceActiveBlob(actor, sessionId, blobId);
  }

  private Placement requirePlacement(UUID actor, UUID spaceId, UUID sessionId) {
    return access
        .visiblePlacement(actor, ItemKind.SESSION, sessionId)
        .filter(placement -> spaceId.equals(placement.spaceId()))
        .orElseThrow(TempAttachmentArchiveController::notFound);
  }

  private static DomainException notFound() {
    return DomainException.notFound("session");
  }
}
