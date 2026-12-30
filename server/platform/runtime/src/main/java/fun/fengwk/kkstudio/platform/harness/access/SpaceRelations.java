package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Product facts. Lock methods require a transaction and the preceding locks in §5.4. */
public interface SpaceRelations {
  enum AssetKind {
    ENVIRONMENT,
    AGENT
  }

  /** An existing session's space, environment and shared cwd (null for MANAGED placements). */
  record Placement(Long spaceId, Long environmentId, @Nullable String cwd) {}

  boolean membership(Long spaceId, Long userId);

  boolean isOwner(Long spaceId, Long userId);

  record Member(Long space, Long user) {}

  Set<Member> memberships(Set<Member> keys);

  /** Display title of an already authorized space. */
  Optional<String> title(Long spaceId);

  /**
   * Locks space, then the caller's member row. An exclusive space lock guards structure changes.
   */
  boolean lockMembership(Long spaceId, Long userId, boolean exclusiveSpace);

  /** An actorless placement describes scope, not permission. */
  Optional<Placement> placement(Long sessionId);

  /** Placements in spaces where the actor is a member. */
  Map<Long, Placement> visiblePlacements(Long actor, Collection<Long> sessionIds);

  Optional<Placement> lockPlacement(Long spaceId, Long sessionId);
}
