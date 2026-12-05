package fun.fengwk.kkstudio.canvas.infra.platform;

import org.springframework.http.ContentDisposition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.canvas.CanvasValidation;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasQueryService;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** Resolves attached Canvas resources and signs access to their blobs. */
public class CanvasResourceUrlService {

  private final CanvasQueryService queryService;
  private final StorageBlobRepository blobRepository;
  private final StorageBlobManager blobManager;
  private final ChatSpaceAccess chatSpaceAccess;

  public CanvasResourceUrlService(
      CanvasQueryService queryService,
      StorageBlobRepository blobRepository,
      StorageBlobManager blobManager,
      ChatSpaceAccess chatSpaceAccess) {
    this.queryService = Objects.requireNonNull(queryService, "queryService");
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public StoragePresignedUrlDTO originalUrl(
      StudioPrincipal principal, UUID canvasId, UUID blobId, String downloadName) {
    requireHeldBlob(principal, canvasId, blobId);
    if (downloadName == null) {
      return blobManager.presignOriginalUrl(blobId);
    }
    String filename =
        CanvasValidation.requireResourceName(downloadName, "downloadName")
            .replace('/', '_')
            .replace('\\', '_');
    if (filename.equals(".") || filename.equals("..")) {
      filename = "resource";
    }
    var attachment =
        ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build();
    return blobManager.presignOriginalUrl(blobId, attachment);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public StoragePresignedUrlDTO previewUrl(StudioPrincipal principal, UUID canvasId, UUID blobId) {
    requireHeldBlob(principal, canvasId, blobId);
    return blobManager.presignPreviewUrl(blobId);
  }

  private void requireHeldBlob(StudioPrincipal principal, UUID canvasId, UUID blobId) {
    chatSpaceAccess
        .visiblePlacement(principal.userId(), ItemKind.CANVAS, canvasId)
        .orElseThrow(
            () -> DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found"));
    if (!queryService.containsHeldBlob(canvasId, blobId)) {
      throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
    }
    StorageBlob blob = blobRepository.getById(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
    }
  }
}
