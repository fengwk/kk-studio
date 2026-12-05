package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.Objects;
import java.util.UUID;

/** Authorizes a Session-held Blob in one DB snapshot, before callers start any network I/O. */
@Service
public class SessionBlobAccess {
  private final ResourceAccess resourceAccess;
  private final SessionBlobRefManager refManager;
  private final StorageBlobRepository blobRepository;
  private final @Nullable ChatSpaceAccess chatSpaceAccess;

  public SessionBlobAccess(
      ResourceAccess resourceAccess,
      SessionBlobRefManager refManager,
      StorageBlobRepository blobRepository,
      @Nullable ChatSpaceAccess chatSpaceAccess) {
    this.resourceAccess = Objects.requireNonNull(resourceAccess, "resourceAccess");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
    this.chatSpaceAccess = chatSpaceAccess;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public StorageBlob requireActiveBlob(StudioPrincipal principal, UUID sessionId, UUID blobId) {
    resourceAccess.require(principal, Kind.SESSION, sessionId);
    return requireRetainedActiveBlob(sessionId, blobId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public StorageBlob requireChatSpaceActiveBlob(UUID actor, UUID sessionId, UUID blobId) {
    ChatSpaceAccess access = chatSpaceAccess;
    if (access == null
        || access
            .visiblePlacement(actor, ChatSpaceRelations.ItemKind.SESSION, sessionId)
            .isEmpty()) {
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
