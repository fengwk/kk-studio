package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.Objects;
import java.util.UUID;

/** Resolves a bearer file link in one database snapshot before network I/O. */
@Service
public class SessionBlobAccess {
  private final StorageBlobRepository blobRepository;
  private final StorageFileGrants grants;

  public SessionBlobAccess(StorageBlobRepository blobRepository, StorageFileGrants grants) {
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
    this.grants = Objects.requireNonNull(grants, "grants");
  }

  /** Caller must authenticate the user or execution before resolving a bearer file link. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public StorageBlob requireActiveFile(UUID fileToken) {
    return requireActiveBlob(
        grants.resolve(fileToken).orElseThrow(() -> DomainException.notFound("resource")));
  }

  private StorageBlob requireActiveBlob(Long blobId) {
    StorageBlob blob = blobRepository.getById(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw DomainException.notFound("resource");
    }
    return blob;
  }
}
