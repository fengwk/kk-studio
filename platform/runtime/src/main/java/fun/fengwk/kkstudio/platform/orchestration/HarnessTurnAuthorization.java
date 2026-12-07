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
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Delegation;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Qualification;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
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

  /** Advisory qualification from a consistent read snapshot; does not grant execution. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Grant> readStartGrant(UUID actorId, UUID threadId, UUID agentId) {
    var root =
        harness.threadRoots(List.of(threadId)).stream()
            .filter(thread -> thread.threadId().equals(thread.rootId()))
            .findFirst()
            .orElseThrow(HarnessVisibility::notFound);
    var placement =
        relations
            .placement(ItemKind.SESSION, root.sessionId())
            .orElseThrow(HarnessVisibility::notFound);
    UUID space = placement.spaceId();
    UUID environmentId = placement.environmentId();
    Asset agent = new Asset(AssetKind.AGENT, agentId);
    var qualification = access.readQualification(actorId, agent, space);
    if (qualification.isEmpty()) {
      return Optional.empty();
    }
    if (environmentId == null) {
      return Optional.of(
          grant(space, null, placement.cwd(), List.of(qualification.get()), agent, null));
    }
    Asset environment = new Asset(AssetKind.ENVIRONMENT, environmentId);
    return access
        .readQualification(actorId, environment, space)
        .map(
            env ->
                grant(
                    space,
                    environmentId,
                    placement.cwd(),
                    List.of(qualification.get(), env),
                    agent,
                    environment));
  }

  /** Resolves membership and locks both assets and their shares before locking the placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockStart(UUID actorId, UUID threadId, UUID agentId) {
    return lockStart(actorId, threadId, agentId, null, List.of(), false);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockStart(UUID actorId, UUID threadId, UUID agentId, UUID expectedSpace) {
    return lockStart(actorId, threadId, agentId, expectedSpace, List.of(), false);
  }

  /** Acquires the exclusive ChatSpace tree guard before authorizing a same-session branch. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Grant lockBranchStart(UUID actorId, UUID threadId, UUID agentId, UUID expectedSpace) {
    return lockStart(actorId, threadId, agentId, expectedSpace, List.of(), true);
  }

  private Grant lockStart(
      UUID actorId,
      UUID threadId,
      UUID agentId,
      @Nullable UUID expectedSpace,
      List<Delegation> edges,
      boolean exclusiveSpace) {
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
    List<Asset> directAssets = environment == null ? List.of(agent) : List.of(environment, agent);
    List<Qualification> grants =
        edges.isEmpty()
            ? access.lockUse(actorId, space, directAssets, exclusiveSpace)
            : access.lockUse(actorId, space, directAssets, exclusiveSpace, edges);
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
    var delegated = delegatedSource(target);
    var root =
        delegated == null
            ? null
            : HarnessJson.STRICT.readValue(
                delegated.rootAuthorization(), AuthorizationSource.class);
    Grant current =
        root == null
            ? lockStart(actorId, rootThreadId, target.agent().agentId())
            : lockStart(
                actorId,
                rootThreadId,
                root.agent().asset().id(),
                root.spaceId(),
                delegated.delegations(),
                false);
    UUID expectedOwner = root == null ? target.agent().ownerId() : root.agent().ownerId();
    String expectedSource =
        root == null ? target.authorizationSource() : delegated.rootAuthorization();
    if (!Objects.equals(current.placement(), target.placement())
        || !current.agentOwnerId().equals(expectedOwner)
        || !current.authorizationSource().equals(expectedSource)) {
      throw DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "Turn authorization changed");
    }
  }

  /** Locks the inherited direct grants and every concrete edge before entering the kernel. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public String lockDelegation(UUID rootThreadId, TurnIdentity parent, UUID childAgentId) {
    var upstream = delegatedSource(parent);
    String rootAuthorization =
        upstream == null ? parent.authorizationSource() : upstream.rootAuthorization();
    var root = HarnessJson.STRICT.readValue(rootAuthorization, AuthorizationSource.class);
    var edges = new ArrayList<Delegation>();
    if (upstream != null) {
      edges.addAll(upstream.delegations());
    }
    edges.add(new Delegation(parent.agent().ownerId(), parent.agent().agentId(), childAgentId));
    Grant current =
        lockStart(
            parent.actorId(),
            rootThreadId,
            root.agent().asset().id(),
            root.spaceId(),
            edges,
            false);
    if (!rootAuthorization.equals(current.authorizationSource())
        || !Objects.equals(parent.placement(), current.placement())) {
      throw DomainException.conflict(
          "TURN_AUTHORIZATION_CHANGED", "Parent turn authorization changed");
    }
    return HarnessJson.STRICT.writeValueAsString(
        new DelegatedSource(
            root.spaceId(), rootAuthorization, parent.turnId(), List.copyOf(edges)));
  }

  static DelegatedSource delegatedSource(TurnIdentity turn) {
    var source = HarnessJson.STRICT.readTree(turn.authorizationSource());
    return source.has("delegations")
        ? HarnessJson.STRICT.treeToValue(source, DelegatedSource.class)
        : null;
  }

  public static UUID authorizedSpace(String authorizationSource) {
    var source = HarnessJson.STRICT.readTree(authorizationSource);
    if (source.has("delegations")) {
      source = HarnessJson.STRICT.readTree(source.path("rootAuthorization").asText());
    }
    return HarnessJson.STRICT.treeToValue(source, AuthorizationSource.class).spaceId();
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
    var delegated = delegatedSource(identity);
    var source =
        HarnessJson.STRICT.readValue(
            delegated == null ? identity.authorizationSource() : delegated.rootAuthorization(),
            AuthorizationSource.class);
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

  record DelegatedSource(
      UUID spaceId, String rootAuthorization, UUID parentTurnId, List<Delegation> delegations) {}

  record AuthorizationSource(UUID spaceId, Qualification agent, Qualification environment) {}
}
