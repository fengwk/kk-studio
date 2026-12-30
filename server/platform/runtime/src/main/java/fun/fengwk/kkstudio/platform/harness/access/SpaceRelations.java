package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.catalog.definition.SharedAssetUsageQuery;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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

  record Membership(Role role, boolean archived) {}

  /** An existing session's space, environment and shared cwd (null for MANAGED placements). */
  record Placement(Long spaceId, Long environmentId, @Nullable String cwd) {}

  Optional<Role> membership(Long spaceId, Long userId);

  boolean isActive(Long spaceId);

  enum GrantKind {
    MEMBER,
    AGENT,
    ENVIRONMENT
  }

  record GrantKey(GrantKind kind, Long space, Long subject) {}

  /** Existing grants only, including archived spaces. */
  Map<GrantKey, Long> grantEpochs(Set<GrantKey> keys);

  /** Display title of an already authorized space. */
  Optional<String> title(Long spaceId);

  /**
   * Locks space, then the caller's member row. An exclusive space lock guards structure changes.
   */
  Optional<Membership> lockMembership(Long spaceId, Long userId, boolean exclusiveSpace);

  boolean shared(Long spaceId, AssetKind kind, Long assetId, Long ownerId);

  /** Counts active spaces visible to the user that share the user's Agent. */
  @Override
  int visibleSharedAgentCount(Long userId, Long agentId);

  /** Members of active spaces sharing this environment, independent of who shared an Agent. */
  List<Long> environmentMembers(Long environmentId);

  /** Environments shared to active spaces where the member belongs. */
  List<Long> memberEnvironments(Long memberId);

  /** Members of a space, including when it is archived. */
  List<Long> spaceMembers(Long spaceId);

  /** Agents shared in active spaces where the member belongs. */
  List<Long> sharedAgentIds(Long memberId);

  /** Agent shares in this exact space; caller has already established membership. */
  List<Long> sharedAgentIdsInSpace(Long spaceId);

  /** Members of active spaces where any of the owner's Agents is shared. */
  List<Long> sharedAgentSpaceMembers(Long ownerId);

  /** Members of active spaces where any of the given Agents is shared. */
  List<Long> agentShareSpaceMembers(Collection<Long> agentIds);

  boolean lockShare(Long spaceId, AssetKind kind, Long assetId, Long ownerId);

  /** An actorless placement describes scope, not permission. */
  Optional<Placement> placement(Long sessionId);

  /** Placements in spaces where the actor is a member, including archived spaces. */
  Map<Long, Placement> visiblePlacements(Long actor, Collection<Long> sessionIds);

  Optional<Placement> lockPlacement(Long spaceId, Long sessionId);
}
