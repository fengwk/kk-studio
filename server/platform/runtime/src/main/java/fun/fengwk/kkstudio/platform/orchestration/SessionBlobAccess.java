package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.Objects;
import java.util.UUID;

/** Authorizes a Session-held Blob in one DB snapshot, before callers start any network I/O. */
@Service
public class SessionBlobAccess {
  private final SessionBlobRefManager refManager;
  private final StorageBlobRepository blobRepository;
  private final SpaceAccess spaceAccess;

  public SessionBlobAccess(
      SpaceAccess spaceAccess,
      SessionBlobRefManager refManager,
      StorageBlobRepository blobRepository) {
    this.spaceAccess = Objects.requireNonNull(spaceAccess, "spaceAccess");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public StorageBlob requireSpaceActiveBlob(UUID actor, UUID sessionId, UUID blobId) {
    if (spaceAccess.visiblePlacement(actor, SpaceRelations.ItemKind.SESSION, sessionId).isEmpty()) {
      throw DomainException.notFound("resource");
    }
    return requireRetainedActiveBlob(sessionId, blobId);
  }

  private StorageBlob requireRetainedActiveBlob(UUID sessionId, UUID blobId) {
    if (!refManager.contains(sessionId, blobId)) {
      throw DomainException.notFound("resource");
    }
    StorageBlob blob = blobRepository.getById(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw DomainException.notFound("resource");
    }
    return blob;
  }
}
