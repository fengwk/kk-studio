package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Qualification;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Locks the product facts of a user execution before Harness takes any of its locks. */
@Service
public class HarnessTurnAuthorization {

  public record Grant(
      UUID agentOwnerId, TurnIdentity.Placement placement, String authorizationSource) {}

  private final HarnessPlacementQuery harness;
  private final ChatSpaceRelations relations;
  private final ChatSpaceAccess access;

  public HarnessTurnAuthorization(
      HarnessPlacementQuery harness, ChatSpaceRelations relations, ChatSpaceAccess access) {
    this.harness = harness;
    this.relations = relations;
    this.access = access;
  }

  /** Resolves membership and locks both assets and their shares before locking the placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockStart(UUID actorId, UUID threadId, UUID agentId) {
    return lockStart(actorId, threadId, agentId, null);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockStart(UUID actorId, UUID threadId, UUID agentId, @Nullable UUID expectedSpace) {
    var root =
        harness.threadRoots(List.of(threadId)).stream()
            .filter(thread -> thread.threadId().equals(thread.rootId()))
            .findFirst()
            .orElseThrow(HarnessVisibility::notFound);
    var discovered =
        relations
            .placement(ItemKind.SESSION, root.sessionId())
            .orElseThrow(HarnessVisibility::notFound);
    UUID space = discovered.spaceId();
    if (expectedSpace != null && !expectedSpace.equals(space)) {
      throw HarnessVisibility.notFound();
    }
    UUID environmentId = discovered.environmentId();
    Asset agent = new Asset(AssetKind.AGENT, agentId);
    Asset environment =
        environmentId == null ? null : new Asset(AssetKind.ENVIRONMENT, environmentId);
    List<Qualification> grants =
        access.lockUse(
            actorId,
            space,
            environment == null ? List.of(agent) : List.of(environment, agent),
            false);
    var placement =
        relations
            .lockPlacement(space, ItemKind.SESSION, root.sessionId())
            .orElseThrow(HarnessVisibility::notFound);
    if (!discovered.equals(placement)) {
      throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Session placement changed");
    }
    return grant(space, environmentId, placement.cwd(), grants, agent, environment);
  }

  /** Acquires all assets and the exclusive tree guard before inserting a new placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockNewSession(
      UUID actor, UUID space, UUID environmentId, String cwd, UUID agentId) {
    var environment = new Asset(AssetKind.ENVIRONMENT, environmentId);
    var agent = new Asset(AssetKind.AGENT, agentId);
    var grants = access.lockUse(actor, space, List.of(environment, agent), true);
    return grant(space, environmentId, cwd, grants, agent, environment);
  }

  private static Grant grant(
      UUID space,
      UUID environmentId,
      String cwd,
      List<Qualification> grants,
      Asset agent,
      Asset environment) {
    Qualification agentGrant = qualification(grants, agent);
    Qualification environmentGrant =
        environment == null ? null : qualification(grants, environment);
    String source =
        HarnessJson.STRICT.writeValueAsString(
            new AuthorizationSource(space, agentGrant, environmentGrant));
    return new Grant(
        agentGrant.ownerId(),
        environmentId == null
            ? null
            : new TurnIdentity.Placement(environmentId, Objects.requireNonNull(cwd)),
        source);
  }

  /** Rechecks the very same authorization dependencies; does not infer a replacement grant. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockActive(UUID actorId, UUID rootThreadId, TurnIdentity target) {
    if (!target.actorId().equals(actorId)) {
      throw HarnessVisibility.notFound();
    }
    Grant current = lockStart(actorId, rootThreadId, target.agent().agentId());
    if (!Objects.equals(current.placement(), target.placement())
        || !current.agentOwnerId().equals(target.agent().ownerId())
        || !current.authorizationSource().equals(target.authorizationSource())) {
      throw DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "Turn authorization changed");
    }
  }

  static UUID authorizedSpace(String authorizationSource) {
    return HarnessJson.STRICT.readValue(authorizationSource, AuthorizationSource.class).spaceId();
  }

  /** Matches the exact direct share frozen at admission, not an asset the Actor owns. */
  public static boolean dependsOnShare(
      TurnIdentity identity,
      UUID spaceId,
      AssetKind kind,
      UUID ownerId,
      Collection<UUID> assetIds) {
    if (assetIds.isEmpty()) {
      return false;
    }
    var source =
        HarnessJson.STRICT.readValue(identity.authorizationSource(), AuthorizationSource.class);
    Qualification grant = kind == AssetKind.AGENT ? source.agent() : source.environment();
    return spaceId.equals(source.spaceId())
        && grant != null
        && grant.source() == ChatSpaceAccess.Source.SHARED
        && ownerId.equals(grant.ownerId())
        && assetIds.contains(grant.asset().id());
  }

  private static Qualification qualification(List<Qualification> grants, Asset asset) {
    return grants.stream().filter(grant -> grant.asset().equals(asset)).findFirst().orElseThrow();
  }

  private record AuthorizationSource(
      UUID spaceId, Qualification agent, Qualification environment) {}
}
