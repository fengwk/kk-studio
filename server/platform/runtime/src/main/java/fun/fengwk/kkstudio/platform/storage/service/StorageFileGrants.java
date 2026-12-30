package fun.fengwk.kkstudio.platform.storage.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageFileGrantRepository;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Shareable file credentials. Callers must authenticate readers and authorize new holds. */
@Service
public class StorageFileGrants {

  private final StorageFileGrantRepository grants;
  private final StorageBlobManager blobs;

  public StorageFileGrants(StorageFileGrantRepository grants, StorageBlobManager blobs) {
    this.grants = grants;
    this.blobs = blobs;
  }

  /** Issue in the transaction that stores the formal reference and the token-bearing message. */
  @Transactional(propagation = Propagation.MANDATORY)
  public UUID issue(Long blobId) {
    if (blobId == null || blobId <= 0) {
      throw new IllegalArgumentException("blobId must be positive");
    }
    blobs.lockBlobs(List.of(blobId));
    if (!grants.markIssuedIfHeld(blobId)) {
      throw DomainException.notFound("file");
    }
    UUID token = UUID.randomUUID();
    if (!grants.insert(Sha256.hex(token.toString()), blobId)) {
      throw DomainException.conflict("FILE_GRANT_COLLISION", "Could not issue file credential");
    }
    return token;
  }

  public Optional<Long> resolve(UUID fileToken) {
    return Optional.ofNullable(resolveAll(List.of(fileToken)).get(fileToken));
  }

  /** One statement; missing or revoked credentials are omitted. */
  public Map<UUID, Long> resolveAll(Collection<UUID> fileTokens) {
    if (fileTokens.isEmpty()) {
      return Map.of();
    }
    Map<String, UUID> tokensByHash = new HashMap<>();
    for (UUID token : fileTokens) {
      tokensByHash.put(Sha256.hex(token.toString()), token);
    }
    Map<UUID, Long> blobIds = new HashMap<>();
    for (var grant : grants.resolve(tokensByHash.keySet())) {
      blobIds.put(tokensByHash.get(grant.tokenHash()), grant.blobId());
    }
    return Map.copyOf(blobIds);
  }
}
