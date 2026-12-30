package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Delegation;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Qualification;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/** Locks the product facts of a user execution before Harness takes any of its locks. */
@Service
public class HarnessTurnAuthorization {

  public record Grant(Long agentOwnerId, Placement placement, Long spaceId) {
    public Grant {
      Objects.requireNonNull(placement, "placement");
    }
  }

  private final HarnessPlacementQuery harness;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;

  public HarnessTurnAuthorization(
      HarnessPlacementQuery harness,
      SpaceRelations relations,
      SpaceAccess access,
      ThreadWorkspaces workspaces) {
    this.harness = harness;
    this.relations = relations;
    this.access = access;
    this.workspaces = workspaces;
  }

  /** Advisory qualification from a consistent read snapshot; does not grant execution. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Grant> readStartGrant(Long actorId, Long threadId, Long agentId) {
    var root =
        harness.threadRoots(List.of(threadId)).stream()
            .filter(thread -> thread.threadId().equals(thread.rootId()))
            .findFirst()
            .orElseThrow(HarnessVisibility::notFound);
    var placement = relations.placement(root.sessionId()).orElseThrow(HarnessVisibility::notFound);
    String resolvedCwd = directoryCwd(placement, root.rootId(), root.sessionId());
    Long space = placement.spaceId();
    Long environmentId = placement.environmentId();
    Asset agent = new Asset(AssetKind.AGENT, agentId);
    var qualification = access.readQualification(actorId, agent, space);
    if (qualification.isEmpty()) {
      return Optional.empty();
    }
    Asset environment = new Asset(AssetKind.ENVIRONMENT, environmentId);
    return access
        .readQualification(actorId, environment, space)
        .map(
            env ->
                new Grant(
                    qualification.get().ownerId(),
                    new Placement(environmentId, env.ownerId(), resolvedCwd),
                    space));
  }

  /** Resolves membership and locks both assets and their shares before locking the placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockStart(Long actorId, Long threadId, Long agentId) {
    return lockStart(actorId, threadId, agentId, null, List.of(), false);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockStart(Long actorId, Long threadId, Long agentId, Long expectedSpace) {
    return lockStart(actorId, threadId, agentId, expectedSpace, List.of(), false);
  }

  /** Acquires the exclusive space tree guard before authorizing a same-session branch. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockBranchStart(Long actorId, Long threadId, Long agentId, Long expectedSpace) {
    return lockStart(actorId, threadId, agentId, expectedSpace, List.of(), true);
  }

  /** Locks the thread-scoped start requirements before an Agent is selected for a turn. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockStart(Long actorId, Long threadId) {
    lockStartPlacement(actorId, threadId, null, null, List.of(), false, false);
  }

  /** Like thread-scoped start, but the target must still be in the caller's execution space. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockStartInSpace(Long actorId, Long threadId, Long expectedSpace) {
    lockStartPlacement(actorId, threadId, null, expectedSpace, List.of(), false, false);
  }

  private Grant lockStart(
      Long actorId,
      Long threadId,
      Long agentId,
      @Nullable Long expectedSpace,
      List<Delegation> edges,
      boolean exclusiveSpace) {
    return lockStart(actorId, threadId, agentId, expectedSpace, edges, exclusiveSpace, false);
  }

  private Grant lockStart(
      Long actorId,
      Long threadId,
      Long agentId,
      @Nullable Long expectedSpace,
      List<Delegation> edges,
      boolean exclusiveSpace,
      boolean allowArchivedSpace) {
    Asset agent = new Asset(AssetKind.AGENT, agentId);
    var locked =
        lockStartPlacement(
            actorId, threadId, agent, expectedSpace, edges, exclusiveSpace, allowArchivedSpace);
    return grant(
        locked.space(), locked.cwd(), locked.qualifications(), agent, locked.environment());
  }

  private record LockedStartPlacement(
      Long space, Asset environment, String cwd, List<Qualification> qualifications) {}

  private LockedStartPlacement lockStartPlacement(
      Long actorId,
      Long threadId,
      @Nullable Asset agent,
      @Nullable Long expectedSpace,
      List<Delegation> edges,
      boolean exclusiveSpace,
      boolean allowArchivedSpace) {
    var root =
        harness.threadRoots(List.of(threadId)).stream()
            .filter(thread -> thread.threadId().equals(thread.rootId()))
            .findFirst()
            .orElseThrow(HarnessVisibility::notFound);
    var discovered = relations.placement(root.sessionId()).orElseThrow(HarnessVisibility::notFound);
    Long space = discovered.spaceId();
    if (expectedSpace != null && !expectedSpace.equals(space)) {
      throw HarnessVisibility.notFound();
    }
    Asset environment = new Asset(AssetKind.ENVIRONMENT, discovered.environmentId());
    List<Asset> directAssets = agent == null ? List.of(environment) : List.of(environment, agent);
    List<Qualification> grants =
        allowArchivedSpace
            ? access.lockUseAllowingArchived(actorId, space, directAssets, exclusiveSpace, edges)
            : edges.isEmpty()
                ? access.lockUse(actorId, space, directAssets, exclusiveSpace)
                : access.lockUse(actorId, space, directAssets, exclusiveSpace, edges);
    var placement =
        relations.lockPlacement(space, root.sessionId()).orElseThrow(HarnessVisibility::notFound);
    if (!discovered.equals(placement)) {
      throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Session placement changed");
    }
    String cwd = directoryCwd(placement, root.rootId(), root.sessionId());
    return new LockedStartPlacement(space, environment, cwd, grants);
  }

  /** Acquires all assets and the exclusive tree guard before inserting a new placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockNewSession(
      Long actor, Long space, Long environmentId, String cwd, Long agentId) {
    var environment = new Asset(AssetKind.ENVIRONMENT, environmentId);
    var agent = new Asset(AssetKind.AGENT, agentId);
    var grants = access.lockUse(actor, space, List.of(environment, agent), true);
    return grant(space, cwd, grants, agent, environment);
  }

  private static Grant grant(
      Long space, String cwd, List<Qualification> grants, Asset agent, Asset environment) {
    Qualification agentGrant = qualification(grants, agent);
    Qualification environmentGrant = qualification(grants, environment);
    return new Grant(
        agentGrant.ownerId(),
        new Placement(environment.id(), environmentGrant.ownerId(), cwd),
        space);
  }

  /** Rechecks the very same authorization dependencies; does not infer a replacement grant. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockActive(Long actorId, Long rootThreadId, TurnIdentity target) {
    lockActive(actorId, rootThreadId, target, false, true);
  }

  /** Allows stopping an already-active turn even if its space was archived. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockActiveForStop(Long actorId, Long rootThreadId, TurnIdentity target) {
    lockActive(actorId, rootThreadId, target, true, false);
  }

  /** Locks the original execution grant and reports whether new work may enter the space. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public boolean lockLocalExecution(Long rootThreadId, TurnIdentity target) {
    lockActive(target.actorId(), rootThreadId, target, true, true);
    // lockStart holds the space row until the caller commits its reservation.
    return relations.isActive(target.spaceId());
  }

  private void lockActive(
      Long actorId,
      Long rootThreadId,
      TurnIdentity target,
      boolean allowArchivedSpace,
      boolean checkOriginalGrant) {
    if (!target.actorId().equals(actorId)) {
      throw HarnessVisibility.notFound();
    }
    boolean delegated = !target.delegationPath().isEmpty();
    Grant current =
        delegated
            ? lockStart(
                actorId,
                rootThreadId,
                rootAgentId(target),
                target.spaceId(),
                delegationEdges(target),
                false,
                allowArchivedSpace)
            : lockStart(
                actorId,
                rootThreadId,
                target.agent().agentId(),
                null,
                List.of(),
                false,
                allowArchivedSpace);
    requireCurrentGrant(target, current, checkOriginalGrant);
  }

  /** Locks both original grants in the same canonical order before any Harness lock is taken. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockInteraction(
      Long actorId,
      Long spaceId,
      Long sourceRoot,
      TurnIdentity source,
      Long targetRoot,
      TurnIdentity target) {
    var sourcePlacement = interactionPlacement(actorId, spaceId, sourceRoot, source);
    Long targetSpace = target.spaceId();
    if (targetSpace == null) {
      throw HarnessVisibility.notFound();
    }
    var targetPlacement = interactionPlacement(actorId, targetSpace, targetRoot, target);
    var assets =
        List.of(
            sourcePlacement.agent(), sourcePlacement.environment(),
            targetPlacement.agent(), targetPlacement.environment());
    var edges =
        Stream.concat(delegationEdges(source).stream(), delegationEdges(target).stream())
            .distinct()
            .toList();
    var qualifications = access.lockInteraction(actorId, spaceId, targetSpace, assets, edges);
    // Placement locks come after all asset and share locks, even for cross-Thread interactions.
    var ordered =
        sourcePlacement.sessionId().compareTo(targetPlacement.sessionId()) <= 0
            ? List.of(sourcePlacement, targetPlacement)
            : List.of(targetPlacement, sourcePlacement);
    for (var scope : ordered) {
      var placement =
          relations
              .lockPlacement(scope.placement().spaceId(), scope.sessionId())
              .orElseThrow(HarnessVisibility::notFound);
      if (!scope.placement().equals(placement)) {
        throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Session placement changed");
      }
      var cwd = directoryCwd(placement, scope.rootId(), scope.sessionId());
      requireCurrentGrant(
          scope.turn(),
          grant(placement.spaceId(), cwd, qualifications, scope.agent(), scope.environment()),
          true);
    }
  }

  private InteractionPlacement interactionPlacement(
      Long actorId, Long spaceId, Long rootId, TurnIdentity turn) {
    if (!actorId.equals(turn.actorId()) || !spaceId.equals(turn.spaceId())) {
      throw HarnessVisibility.notFound();
    }
    var root =
        harness.threadRoots(List.of(rootId)).stream()
            .filter(
                row ->
                    row.threadId().equals(rootId)
                        && row.rootId().equals(rootId)
                        && row.kind() == ThreadKind.USER)
            .findFirst()
            .orElseThrow(HarnessVisibility::notFound);
    var placement =
        relations
            .placement(root.sessionId())
            .filter(row -> row.spaceId().equals(spaceId))
            .orElseThrow(HarnessVisibility::notFound);
    return new InteractionPlacement(rootId, root.sessionId(), placement, turn);
  }

  private record InteractionPlacement(
      Long rootId, Long sessionId, SpaceRelations.Placement placement, TurnIdentity turn) {
    Asset agent() {
      return new Asset(AssetKind.AGENT, rootAgentId(turn));
    }

    Asset environment() {
      return new Asset(AssetKind.ENVIRONMENT, placement.environmentId());
    }
  }

  private void requireCurrentGrant(TurnIdentity target, Grant current, boolean checkOriginalGrant) {
    if ((checkOriginalGrant && access.revoked(target))
        || !current.spaceId().equals(target.spaceId())
        || !current.agentOwnerId().equals(target.agent().ownerId())
        || !Objects.equals(current.placement(), target.placement())) {
      throw DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "Turn authorization changed");
    }
  }

  /** Locks the inherited direct grants and every concrete edge before entering the kernel. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockDelegation(Long rootThreadId, TurnIdentity parent, Long childAgentId) {
    var edges = new ArrayList<Delegation>(delegationEdges(parent));
    edges.add(new Delegation(parent.agent().ownerId(), parent.agent().agentId(), childAgentId));
    Grant current =
        lockStart(
            parent.actorId(), rootThreadId, rootAgentId(parent), parent.spaceId(), edges, false);
    if (access.revoked(parent)
        || !current.agentOwnerId().equals(parent.agent().ownerId())
        || !Objects.equals(current.placement(), parent.placement())) {
      throw DomainException.conflict(
          "TURN_AUTHORIZATION_CHANGED", "Parent turn authorization changed");
    }
  }

  static Long rootAgentId(TurnIdentity identity) {
    return identity.delegationPath().isEmpty()
        ? identity.agent().agentId()
        : identity.delegationPath().getFirst();
  }

  static List<Delegation> delegationEdges(TurnIdentity identity) {
    var path = identity.delegationPath();
    if (path.isEmpty()) {
      return List.of();
    }
    var chain = new ArrayList<Long>(path.size() + 1);
    chain.addAll(path);
    chain.add(identity.agent().agentId());
    var edges = new ArrayList<Delegation>(path.size());
    for (int i = 1; i < chain.size(); i++) {
      edges.add(new Delegation(identity.agent().ownerId(), chain.get(i - 1), chain.get(i)));
    }
    return List.copyOf(edges);
  }

  private String directoryCwd(SpaceRelations.Placement placement, Long rootId, Long sessionId) {
    var directory =
        workspaces
            .find(rootId)
            .filter(d -> sessionId.equals(d.sessionId()))
            .orElseThrow(HarnessVisibility::notFound);
    if (!placement.environmentId().equals(directory.environmentId())) {
      throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Session environment changed");
    }
    return directory.cwd();
  }

  private static Qualification qualification(List<Qualification> grants, Asset asset) {
    return grants.stream().filter(grant -> grant.asset().equals(asset)).findFirst().orElseThrow();
  }
}
