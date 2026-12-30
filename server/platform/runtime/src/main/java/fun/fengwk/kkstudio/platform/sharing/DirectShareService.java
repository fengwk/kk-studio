package fun.fengwk.kkstudio.platform.sharing;

import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.sharing.dto.ShareRecipientDTO;

import java.util.List;
import java.util.Set;

public abstract class DirectShareService {
  protected final DirectShareRepository repository;
  private final AssetType type;

  protected DirectShareService(DirectShareRepository repository, AssetType type) {
    this.repository = repository;
    this.type = type;
  }

  @Transactional
  public List<ShareRecipientDTO> list(Long owner, Long id) {
    repository.lockEnabled(Set.of(owner));
    requireOwner(owner, id);
    return repository.list(type, id);
  }

  @Transactional
  public void share(Long owner, Long id, Long userId) {
    requireRecipient(owner, userId);
    repository.lockEnabled(Set.of(owner, userId));
    requireOwner(owner, id);
    repository.insert(type, id, userId);
  }

  @Transactional
  public void unshare(Long owner, Long id, Long userId) {
    requireRecipient(owner, userId);
    repository.lockEnabled(Set.of(owner));
    requireOwner(owner, id);
    repository.remove(type, id, owner, userId);
  }

  @Transactional
  public void leave(Long userId, Long id) {
    repository.lockEnabled(Set.of(userId));
    Long owner = repository.lockAsset(type, positive(id));
    requireRecipient(owner, userId);
    repository.remove(type, id, owner, userId);
  }

  /** Direct grants only, excluding owned assets, deleted assets and disabled participants. */
  public Set<Long> currentGrants(Long userId, Set<Long> ids) {
    return repository.currentGrants(type, userId, ids);
  }

  private void requireOwner(Long owner, Long id) {
    if (!repository.lockAsset(type, positive(id)).equals(owner)) {
      throw DomainException.notFound("asset");
    }
  }

  protected static Long positive(Long id) {
    if (id == null || id <= 0) {
      throw DomainException.validation("id", "A positive ID is required");
    }
    return id;
  }

  private static void requireRecipient(Long owner, Long userId) {
    if (owner.equals(positive(userId))) {
      throw DomainException.validation("userId", "Cannot share with the owner");
    }
  }
}
