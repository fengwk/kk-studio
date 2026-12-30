package fun.fengwk.kkstudio.platform.account;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.DirectShareRepository.Grant;
import fun.fengwk.kkstudio.platform.account.dto.ShareRecipientDTO;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public abstract class DirectShareService {
  private final DirectShareRepository repository;
  private final StudioUserLock users;
  private final ApplicationEventPublisher events;
  private final NotificationBus notifications;
  private final AssetType type;

  protected DirectShareService(
      DirectShareRepository repository,
      AssetType type,
      StudioUserLock users,
      ApplicationEventPublisher events,
      NotificationBus notifications) {
    this.users = users;
    this.events = events;
    this.notifications = notifications;
    this.repository = repository;
    this.type = type;
  }

  @Transactional
  public List<ShareRecipientDTO> list(Long owner, Long id) {
    lockEnabled(Set.of(owner));
    requireOwner(owner, id);
    return repository.list(id);
  }

  @Transactional
  public void share(Long owner, Long id, Long userId) {
    requireRecipient(owner, userId);
    lockEnabled(Set.of(owner, userId));
    requireOwner(owner, id);
    if (!repository.insert(id, userId)) {
      throw DomainException.conflict("ALREADY_SHARED", "Already shared with this user");
    }
    changed(id, owner, userId);
  }

  @Transactional
  public void unshare(Long owner, Long id, Long userId) {
    requireRecipient(owner, userId);
    lockEnabled(Set.of(owner));
    requireOwner(owner, id);
    remove(id, owner, userId);
  }

  @Transactional
  public void leave(Long userId, Long id) {
    lockEnabled(Set.of(userId));
    Long owner = repository.lockAsset(positive(id));
    requireRecipient(owner, userId);
    remove(id, owner, userId);
  }

  /** Direct grants only, excluding owned assets, deleted assets and disabled participants. */
  public Set<Long> currentGrants(Long userId, Set<Long> ids) {
    return repository.currentGrants(userId, ids);
  }

  public Set<Grant> currentGrants(Set<Grant> requested) {
    return repository.currentGrants(requested);
  }

  public List<Long> borrowedIds(Long userId) {
    return repository.borrowedIds(userId);
  }

  /** Caller already holds the participant and asset locks. Only locks the direct grant. */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockGrant(Long userId, Long id) {
    return repository.lockGrant(userId, positive(id));
  }

  protected void lockEnabled(Set<Long> ids) {
    for (Long id : ids.stream().sorted().toList()) {
      if (!users.shareEnabled(id)) {
        throw DomainException.forbidden("ACCOUNT_UNAVAILABLE", "Enabled accounts required");
      }
    }
  }

  private void remove(Long id, Long owner, Long userId) {
    if (!repository.remove(id, userId)) {
      throw DomainException.notFound("share");
    }
    events.publishEvent(new DirectShareRevoked(type, id, owner, userId));
    changed(id, owner, userId);
  }

  /** Caller holds the asset row; do not acquire participant locks after it. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void assetChanged(Long owner, Long id) {
    invalidate(id, owner, repository.recipientIds(id));
  }

  /** Remove grants before a physical cascade or soft delete, under the same asset lock. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void beforeDelete(Long owner, Long id) {
    invalidate(id, owner, repository.removeAll(id));
  }

  protected void changed(Long id, Long owner, Long userId) {
    invalidate(id, owner, List.of(userId));
  }

  private void invalidate(Long id, Long owner, List<Long> recipients) {
    var users = new ArrayList<String>(recipients.size() + 1);
    users.add(owner.toString());
    for (Long recipient : recipients) {
      users.add(recipient.toString());
    }
    notifications.publishAll("assets", users);
    notifications.publish(
        "space_access", "share:" + type.name().toLowerCase(Locale.ROOT) + ":" + id);
  }

  protected void requireOwner(Long owner, Long id) {
    if (!repository.lockAsset(positive(id)).equals(owner)) {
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
