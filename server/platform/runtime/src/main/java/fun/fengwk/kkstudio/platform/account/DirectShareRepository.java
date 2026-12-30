package fun.fengwk.kkstudio.platform.account;

import fun.fengwk.kkstudio.platform.account.dto.ShareRecipientDTO;

import java.util.List;
import java.util.Set;

public interface DirectShareRepository {
  record Grant(Long userId, Long assetId) {}

  Set<Grant> currentGrants(Set<Grant> requested);

  Long lockAsset(Long id);

  List<ShareRecipientDTO> list(Long id);

  List<Long> recipientIds(Long id);

  List<Long> removeAll(Long id);

  boolean insert(Long id, Long userId);

  boolean remove(Long id, Long userId);

  Set<Long> currentGrants(Long userId, Set<Long> ids);

  List<Long> borrowedIds(Long userId);

  boolean lockGrant(Long userId, Long id);
}
