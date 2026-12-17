package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.catalog.definition.SharedAssetUsageQuery;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Product facts. Lock methods require a transaction and the preceding locks in §5.4. */
public interface ChatSpaceRelations extends SharedAssetUsageQuery {
  enum Role {
    OWNER,
    MEMBER
  }

  enum AssetKind {
    ENVIRONMENT,
    AGENT
  }

  enum ItemKind {
    SESSION,
    CANVAS
  }

  record Membership(Role role, boolean archived) {}

  record Placement(UUID spaceId, @Nullable UUID environmentId, @Nullable String cwd) {}

  Optional<Role> membership(UUID spaceId, UUID userId);

  /** Whether the space is currently archived (read-only). */
  boolean archived(UUID spaceId);

  /** Display title of an already authorized space. */
  Optional<String> title(UUID spaceId);

  /**
   * Locks space, then the caller's member row. An exclusive space lock guards structure changes.
   */
  Optional<Membership> lockMembership(UUID spaceId, UUID userId, boolean exclusiveSpace);

  boolean shared(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId);

  /** Counts active ChatSpaces visible to the user that share the user's Agent. */
  @Override
  int visibleSharedAgentCount(UUID userId, UUID agentId);

  boolean lockShare(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId);

  /** An actorless placement describes scope, not permission. */
  Optional<Placement> placement(ItemKind kind, UUID itemId);

  /** Placements in spaces where the actor is a member, including archived spaces. */
  Map<UUID, Placement> visiblePlacements(UUID actor, ItemKind kind, Collection<UUID> itemIds);

  Optional<Placement> lockPlacement(UUID spaceId, ItemKind kind, UUID itemId);
}
