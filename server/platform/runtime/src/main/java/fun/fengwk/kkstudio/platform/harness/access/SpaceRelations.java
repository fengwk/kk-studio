package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.catalog.definition.SharedAssetUsageQuery;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Product facts. Lock methods require a transaction and the preceding locks in §5.4. */
public interface SpaceRelations extends SharedAssetUsageQuery {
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

  /** Display title of an already authorized space. */
  Optional<String> title(UUID spaceId);

  /**
   * Locks space, then the caller's member row. An exclusive space lock guards structure changes.
   */
  Optional<Membership> lockMembership(UUID spaceId, UUID userId, boolean exclusiveSpace);

  boolean shared(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId);

  /** Counts active spaces visible to the user that share the user's Agent. */
  @Override
  int visibleSharedAgentCount(UUID userId, UUID agentId);

  /** Members of active spaces sharing this environment, independent of who shared an Agent. */
  List<UUID> environmentMembers(UUID environmentId);

  /** Environments shared to active spaces where the member belongs. */
  List<UUID> memberEnvironments(UUID memberId);

  /** Members of a space, including when it is archived. */
  List<UUID> spaceMembers(UUID spaceId);

  /** Agents shared in active spaces where the member belongs. */
  List<UUID> sharedAgentIds(UUID memberId);

  /** Members of active spaces where any of the owner's Agents is shared. */
  List<UUID> sharedAgentSpaceMembers(UUID ownerId);

  /** Members of active spaces where any of the given Agents is shared. */
  List<UUID> agentShareSpaceMembers(Collection<UUID> agentIds);

  boolean lockShare(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId);

  /** An actorless placement describes scope, not permission. */
  Optional<Placement> placement(ItemKind kind, UUID itemId);

  /** Placements in spaces where the actor is a member, including archived spaces. */
  Map<UUID, Placement> visiblePlacements(UUID actor, ItemKind kind, Collection<UUID> itemIds);

  Optional<Placement> lockPlacement(UUID spaceId, ItemKind kind, UUID itemId);
}
