package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Coordinates asset archival and account disable with product-owned access dependencies.
 *
 * <p>Call inside the caller's Read Committed business transaction, before taking any asset,
 * schedule, or Work lock. The callback must validate and apply the platform write in the same
 * physical transaction, without host or network I/O; reject by throwing so all effects roll back.
 */
public interface ProductAccessRevocation {
  /** Takes the owner's and affected spaces' locks before invoking the asset archive write. */
  void archiveAsset(UUID ownerId, AssetKind kind, UUID assetId, Runnable archiveWrite);

  /** Takes the subject's and affected spaces' locks before invoking the account disable write. */
  void disableAccount(UUID userId, Runnable disableWrite);

  /**
   * Serializes Agent delegation-edge removal with admission, then revokes matching executions.
   */
  <T> T updateAgentDelegations(
      UUID ownerId, UUID parentAgentId, List<UUID> removedSubagentIds, Supplier<T> updateWrite);
}
