package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.storage.service.TempScopeAccessChecker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/** Composes product relations and platform asset facts; no Studio role grants space access. */
public class ChatSpaceAccess implements TempScopeAccessChecker {
  public record Asset(AssetKind kind, UUID id) {}

  public enum Source {
    OWNED,
    SHARED
  }

  public record Qualification(Asset asset, UUID ownerId, Source source) {}

  public record Delegation(UUID ownerId, UUID parentAgentId, UUID subagentId) {}

  private final ChatSpaceRelations relations;
  private final StudioUserLock users;
  private final JdbcClient jdbc;
  private final EnvironmentAccessQuery environments;
  private final AgentAccessQuery agents;

  public ChatSpaceAccess(
      ChatSpaceRelations relations,
      StudioUserLock users,
      JdbcClient jdbc,
      EnvironmentAccessQuery environments,
      AgentAccessQuery agents) {
    this.relations = relations;
    this.users = users;
    this.jdbc = jdbc;
    this.environments = environments;
    this.agents = agents;
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUseEnvironment(UUID actor, UUID environment, @Nullable UUID scope) {
    return canUseEnv(actor, environment, scope);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUseEnv(UUID actor, UUID environment, @Nullable UUID space) {
    return canUse(actor, new Asset(AssetKind.ENVIRONMENT, environment), space);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUseAgent(UUID actor, UUID agent, @Nullable UUID space) {
    return canUse(actor, new Asset(AssetKind.AGENT, agent), space);
  }

  private boolean canUse(UUID actor, Asset asset, @Nullable UUID space) {
    return readQualification(actor, asset, space).isPresent();
  }

  /** Advisory counterpart to lockUse, evaluated within the caller's read snapshot. */
  Optional<Qualification> readQualification(UUID actor, Asset asset, @Nullable UUID space) {
    if (!enabled(actor) || (space != null && relations.membership(space, actor).isEmpty())) {
      return Optional.empty();
    }
    return find(asset)
        .filter(state -> !state.deleted() && state.ownerEnabled())
        .flatMap(
            state -> {
              UUID owner = state.ownerUserId();
              if (actor.equals(owner)) {
                return Optional.of(new Qualification(asset, owner, Source.OWNED));
              }
              return space != null && relations.shared(space, asset.kind(), asset.id(), owner)
                  ? Optional.of(new Qualification(asset, owner, Source.SHARED))
                  : Optional.empty();
            });
  }

  /**
   * Takes the complete single-space asset qualification in §5.4 order. Call before locking any
   * placement, schedule or Harness state. Pass a null space only for independent personal use.
   */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public List<Qualification> lockUse(
      UUID actor, @Nullable UUID space, Collection<Asset> assets, boolean exclusiveSpace) {
    return lockUse(actor, space, assets, exclusiveSpace, List.of(), null, false);
  }

  /** Also guards the frozen delegation edges of a parent turn, after their assets. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public List<Qualification> lockUse(
      UUID actor,
      @Nullable UUID space,
      Collection<Asset> assets,
      boolean exclusiveSpace,
      List<Delegation> delegations) {
    return lockUse(actor, space, assets, exclusiveSpace, delegations, null, false);
  }

  /** Allows stopping an already-active execution even after its ChatSpace was archived. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  List<Qualification> lockUseAllowingArchived(
      UUID actor,
      @Nullable UUID space,
      Collection<Asset> assets,
      boolean exclusiveSpace,
      List<Delegation> delegations) {
    return lockUse(actor, space, assets, exclusiveSpace, delegations, null, true);
  }

  /** Locks both memberships before target assets and the source placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockFork(
      UUID actor, UUID sourceSpace, UUID sourceSession, UUID targetSpace, UUID targetEnvironment) {
    lockUse(
        actor,
        targetSpace,
        List.of(new Asset(AssetKind.ENVIRONMENT, targetEnvironment)),
        true,
        List.of(),
        sourceSpace,
        false);
    relations
        .lockPlacement(sourceSpace, ItemKind.SESSION, sourceSession)
        .orElseThrow(ChatSpaceAccess::notFound);
  }

  private List<Qualification> lockUse(
      UUID actor,
      @Nullable UUID space,
      Collection<Asset> assets,
      boolean exclusiveSpace,
      List<Delegation> delegations,
      @Nullable UUID sourceSpace,
      boolean allowArchivedSpace) {
    if (!enabled(actor) || (space != null && relations.membership(space, actor).isEmpty())) {
      throw notFound();
    }
    var ordered = new LinkedHashMap<Asset, UUID>();
    Stream.concat(
            assets.stream(),
            delegations.stream()
                .flatMap(
                    edge ->
                        Stream.of(
                            new Asset(AssetKind.AGENT, edge.parentAgentId()),
                            new Asset(AssetKind.AGENT, edge.subagentId()))))
        .distinct()
        .sorted(Comparator.comparing(Asset::kind).thenComparing(asset -> asset.id().toString()))
        .forEach(
            asset ->
                ordered.put(
                    asset, find(asset).orElseThrow(ChatSpaceAccess::notFound).ownerUserId()));
    var accounts = new HashMap<UUID, Boolean>();
    Stream.concat(Stream.of(actor), ordered.values().stream())
        .distinct()
        .sorted(Comparator.comparing(UUID::toString))
        .forEach(id -> accounts.put(id, users.shareEnabled(id)));
    if (!accounts.get(actor)) {
      throw notFound();
    }
    var spaces =
        Stream.of(space, sourceSpace)
            .filter(id -> id != null)
            .distinct()
            .sorted(Comparator.comparing(UUID::toString))
            .toList();
    for (UUID id : spaces) {
      var membership =
          relations
              .lockMembership(id, actor, exclusiveSpace && id.equals(space))
              .orElseThrow(ChatSpaceAccess::notFound);
      if (!allowArchivedSpace && id.equals(space) && membership.archived()) {
        throw spaceArchived();
      }
    }
    var qualifications = new ArrayList<Qualification>();
    for (var entry : ordered.entrySet()) {
      Asset asset = entry.getKey();
      var state = lock(asset).orElseThrow(ChatSpaceAccess::notFound);
      if (!entry.getValue().equals(state.ownerUserId())) {
        throw DomainException.conflict(
            "ASSET_OWNER_CHANGED", "Asset ownership changed; retry the request");
      }
      if (state.deleted() || !state.ownerEnabled() || !accounts.get(state.ownerUserId())) {
        throw notFound();
      }
      qualifications.add(
          new Qualification(
              asset,
              state.ownerUserId(),
              actor.equals(state.ownerUserId()) ? Source.OWNED : Source.SHARED));
    }
    // Guard edges after their assets and before any share relation.
    for (var edge :
        delegations.stream()
            .distinct()
            .sorted(
                Comparator.comparing((Delegation edge) -> edge.parentAgentId().toString())
                    .thenComparing(edge -> edge.subagentId().toString()))
            .toList()) {
      if (!edge.ownerId().equals(ordered.get(new Asset(AssetKind.AGENT, edge.parentAgentId())))
          || !edge.ownerId().equals(ordered.get(new Asset(AssetKind.AGENT, edge.subagentId())))
          || !edgeExists(edge, true)) {
        throw notFound();
      }
    }
    qualifications.removeIf(qualification -> !assets.contains(qualification.asset()));
    // All asset rows precede all share rows, including when both Environment and Agent are used.
    for (var qualification : qualifications) {
      var asset = qualification.asset();
      if (qualification.source() == Source.SHARED
          && (space == null
              || !relations.lockShare(space, asset.kind(), asset.id(), qualification.ownerId()))) {
        throw notFound();
      }
    }
    return List.copyOf(qualifications);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Placement> visiblePlacement(UUID actor, ItemKind kind, UUID item) {
    return Optional.ofNullable(visiblePlacements(actor, kind, List.of(item)).get(item));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<UUID, Placement> visiblePlacements(UUID actor, ItemKind kind, Collection<UUID> items) {
    if (items.isEmpty() || !enabled(actor)) {
      return Map.of();
    }
    return relations.visiblePlacements(actor, kind, items);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Placement lockVisiblePlacement(UUID actor, ItemKind kind, UUID item) {
    return lockPlacement(actor, kind, item, false);
  }

  /** Locks the visible placement and rejects mutations against archived ChatSpaces. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Placement lockWritablePlacement(UUID actor, ItemKind kind, UUID item) {
    return lockPlacement(actor, kind, item, true);
  }

  private Placement lockPlacement(UUID actor, ItemKind kind, UUID item, boolean requireActive) {
    if (!users.shareEnabled(actor)) {
      throw notFound();
    }
    var discovered = relations.placement(kind, item).orElseThrow(ChatSpaceAccess::notFound);
    var membership =
        relations
            .lockMembership(discovered.spaceId(), actor, false)
            .orElseThrow(ChatSpaceAccess::notFound);
    if (requireActive && membership.archived()) {
      throw spaceArchived();
    }
    return relations
        .lockPlacement(discovered.spaceId(), kind, item)
        .orElseThrow(ChatSpaceAccess::notFound);
  }

  /**
   * Checks whether the actor can currently use the agent (and optional environment) in the space.
   */
  public boolean canUseAssetsInTransaction(
      UUID actor, UUID space, UUID agentId, @Nullable UUID environmentId) {
    if (readQualification(actor, new Asset(AssetKind.AGENT, agentId), space).isEmpty()) {
      return false;
    }
    return environmentId == null
        || readQualification(actor, new Asset(AssetKind.ENVIRONMENT, environmentId), space)
            .isPresent();
  }

  /**
   * Reports whether authorization is currently blocked solely by a reversible pause (an archived
   * space or a disabled participating account) while membership, assets, and sharing edges remain
   * intact.
   */
  public boolean isReversiblyPaused(
      UUID actor, UUID space, UUID agentId, @Nullable UUID environmentId) {
    if (relations.archived(space)) {
      return true;
    }
    if (relations.membership(space, actor).isEmpty()) {
      return false;
    }
    var agentState = agents.find(agentId).orElse(null);
    if (agentState == null || agentState.deleted()) {
      return false;
    }
    if (!actor.equals(agentState.ownerUserId())
        && !relations.shared(space, AssetKind.AGENT, agentId, agentState.ownerUserId())) {
      return false;
    }
    AssetAccessState envState = null;
    if (environmentId != null) {
      envState = environments.find(environmentId).orElse(null);
      if (envState == null || envState.deleted()) {
        return false;
      }
      if (!actor.equals(envState.ownerUserId())
          && !relations.shared(
              space, AssetKind.ENVIRONMENT, environmentId, envState.ownerUserId())) {
        return false;
      }
    }
    return !enabled(actor)
        || !agentState.ownerEnabled()
        || (envState != null && !envState.ownerEnabled());
  }

  public static DomainException spaceArchived() {
    return DomainException.conflict("SPACE_ARCHIVED", "Archived ChatSpace is read-only");
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean isMember(UUID actor, UUID space) {
    return enabled(actor) && relations.membership(space, actor).isPresent();
  }

  /** Read-only edge revalidation for an already admitted execution. */
  public boolean canUseDelegations(List<Delegation> edges) {
    return edges.stream()
        .allMatch(
            edge ->
                activeOwnedAgent(edge.ownerId(), edge.parentAgentId())
                    && activeOwnedAgent(edge.ownerId(), edge.subagentId())
                    && edgeExists(edge, false));
  }

  private boolean activeOwnedAgent(UUID owner, UUID agent) {
    return agents
        .find(agent)
        .filter(
            state -> owner.equals(state.ownerUserId()) && !state.deleted() && state.ownerEnabled())
        .isPresent();
  }

  private boolean edgeExists(Delegation edge, boolean lock) {
    return agents.hasDelegation(edge.ownerId(), edge.parentAgentId(), edge.subagentId(), lock);
  }

  private boolean enabled(UUID user) {
    return jdbc.sql("select disabled_at is null from studio_user where id = :id")
        .param("id", user)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  private Optional<AssetAccessState> find(Asset asset) {
    return switch (asset.kind()) {
      case ENVIRONMENT -> environments.find(asset.id());
      case AGENT -> agents.find(asset.id());
    };
  }

  private Optional<AssetAccessState> lock(Asset asset) {
    return switch (asset.kind()) {
      case ENVIRONMENT -> environments.lock(asset.id());
      case AGENT -> agents.lock(asset.id());
    };
  }

  private static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }
}
