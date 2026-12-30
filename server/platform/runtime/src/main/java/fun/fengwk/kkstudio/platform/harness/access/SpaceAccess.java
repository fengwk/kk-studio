package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.account.DirectShareService;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionGrants.Check;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** Composes product relations and platform asset facts; no Studio role grants space access. */
public class SpaceAccess {
  public record Asset(AssetKind kind, Long id) {}

  public enum Source {
    OWNED,
    SHARED
  }

  public record Qualification(Asset asset, Long ownerId, Source source) {}

  public record Delegation(Long ownerId, Long parentAgentId, Long subagentId) {}

  private final SpaceRelations relations;
  private final StudioUserLock users;
  private final JdbcClient jdbc;
  private final EnvironmentAccessQuery environments;
  private final AgentAccessQuery agents;
  private final EnvironmentShareService environmentShares;
  private final AgentShareService agentShares;

  public SpaceAccess(
      SpaceRelations relations,
      StudioUserLock users,
      JdbcClient jdbc,
      EnvironmentAccessQuery environments,
      AgentAccessQuery agents,
      EnvironmentShareService environmentShares,
      AgentShareService agentShares) {
    this.environmentShares = environmentShares;
    this.agentShares = agentShares;
    this.relations = relations;
    this.users = users;
    this.jdbc = jdbc;
    this.environments = environments;
    this.agents = agents;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUseEnvironment(Long userId, Long environmentId) {
    return canUseEnv(userId, environmentId, null);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockEnvironmentUse(Long userId, Long environmentId) {
    lockUse(userId, null, List.of(new Asset(AssetKind.ENVIRONMENT, environmentId)), false);
  }

  private DirectShareService shares(Asset asset) {
    return switch (asset.kind()) {
      case ENVIRONMENT -> environmentShares;
      case AGENT -> agentShares;
    };
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUseEnv(Long actor, Long environment, @Nullable Long space) {
    return canUse(actor, new Asset(AssetKind.ENVIRONMENT, environment), space);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUploadTemp(Long actor, Long environment, Long space) {
    return canUseEnv(actor, environment, space);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean canUseAgent(Long actor, Long agent, @Nullable Long space) {
    return canUse(actor, new Asset(AssetKind.AGENT, agent), space);
  }

  private boolean canUse(Long actor, Asset asset, @Nullable Long space) {
    return readQualification(actor, asset, space).isPresent();
  }

  /** Advisory counterpart to lockUse, evaluated within the caller's read snapshot. */
  Optional<Qualification> readQualification(Long actor, Asset asset, @Nullable Long space) {
    if (!enabled(actor) || (space != null && !relations.membership(space, actor))) {
      return Optional.empty();
    }
    return find(asset)
        .filter(state -> !state.deleted() && state.ownerEnabled())
        .flatMap(
            state -> {
              Long owner = state.ownerUserId();
              if (actor.equals(owner)) {
                return Optional.of(new Qualification(asset, owner, Source.OWNED));
              }
              return shares(asset).currentGrants(actor, Set.of(asset.id())).contains(asset.id())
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
      Long actor, @Nullable Long space, Collection<Asset> assets, boolean exclusiveSpace) {
    return lockUse(actor, space, assets, exclusiveSpace, List.of(), null);
  }

  /** Also guards the frozen delegation edges of a parent turn, after their assets. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public List<Qualification> lockUse(
      Long actor,
      @Nullable Long space,
      Collection<Asset> assets,
      boolean exclusiveSpace,
      List<Delegation> delegations) {
    return lockUse(actor, space, assets, exclusiveSpace, delegations, null);
  }

  List<Qualification> lockInteraction(
      Long actor,
      Long sourceSpace,
      Long targetSpace,
      Collection<Asset> assets,
      List<Delegation> edges) {
    return lockUse(actor, targetSpace, assets, false, edges, sourceSpace, false);
  }

  /** Locks both memberships before target assets and the source placement. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lockFork(
      Long actor, Long sourceSpace, Long sourceSession, Long targetSpace, Long targetEnvironment) {
    lockUse(
        actor,
        targetSpace,
        List.of(new Asset(AssetKind.ENVIRONMENT, targetEnvironment)),
        true,
        List.of(),
        sourceSpace);
    relations.lockPlacement(sourceSpace, sourceSession).orElseThrow(SpaceAccess::notFound);
  }

  private List<Qualification> lockUse(
      Long actor,
      @Nullable Long space,
      Collection<Asset> assets,
      boolean exclusiveSpace,
      List<Delegation> delegations,
      @Nullable Long sourceSpace) {
    if (!enabled(actor) || (space != null && !relations.membership(space, actor))) {
      throw notFound();
    }
    var ordered = new LinkedHashMap<Asset, Long>();
    Stream.concat(
            assets.stream(),
            delegations.stream()
                .flatMap(
                    edge ->
                        Stream.of(
                            new Asset(AssetKind.AGENT, edge.parentAgentId()),
                            new Asset(AssetKind.AGENT, edge.subagentId()))))
        .distinct()
        .sorted(Comparator.comparing(Asset::kind).thenComparing(Asset::id))
        .forEach(
            asset ->
                ordered.put(asset, find(asset).orElseThrow(SpaceAccess::notFound).ownerUserId()));
    var accounts = new HashSet<>(ordered.values());
    accounts.add(actor);
    if (users.availability(accounts, true).disabled()) {
      throw notFound();
    }
    var spaces =
        Stream.of(space, sourceSpace).filter(id -> id != null).distinct().sorted().toList();
    for (Long id : spaces) {
      if (!relations.lockMembership(id, actor, exclusiveSpace && id.equals(space))) {
        throw notFound();
      }
    }
    var qualifications = new ArrayList<Qualification>();
    for (var entry : ordered.entrySet()) {
      Asset asset = entry.getKey();
      var state = lock(asset).orElseThrow(SpaceAccess::notFound);
      if (!entry.getValue().equals(state.ownerUserId())) {
        throw DomainException.conflict(
            "ASSET_OWNER_CHANGED", "Asset ownership changed; retry the request");
      }
      if (state.deleted() || !state.ownerEnabled()) {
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
                Comparator.comparing(Delegation::parentAgentId)
                    .thenComparing(Delegation::subagentId))
            .toList()) {
      if (!edge.ownerId().equals(ordered.get(new Asset(AssetKind.AGENT, edge.parentAgentId())))
          || !edge.ownerId().equals(ordered.get(new Asset(AssetKind.AGENT, edge.subagentId())))
          || !agents.lockDelegation(edge.ownerId(), edge.parentAgentId(), edge.subagentId())) {
        throw notFound();
      }
    }
    qualifications.removeIf(qualification -> !assets.contains(qualification.asset()));
    // All asset rows precede all share rows, including when both Environment and Agent are used.
    for (var qualification : qualifications) {
      var asset = qualification.asset();
      if (qualification.source() == Source.SHARED && !shares(asset).lockGrant(actor, asset.id())) {
        throw notFound();
      }
    }
    return List.copyOf(qualifications);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Placement> visiblePlacement(Long actor, Long session) {
    return Optional.ofNullable(visiblePlacements(actor, List.of(session)).get(session));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<Long, Placement> visiblePlacements(Long actor, Collection<Long> sessions) {
    if (sessions.isEmpty() || !enabled(actor)) {
      return Map.of();
    }
    return relations.visiblePlacements(actor, sessions);
  }

  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Placement lockVisiblePlacement(Long actor, Long session) {
    if (!users.shareEnabled(actor)) {
      throw notFound();
    }
    var discovered = relations.placement(session).orElseThrow(SpaceAccess::notFound);
    if (!relations.lockMembership(discovered.spaceId(), actor, false)) {
      throw notFound();
    }
    return relations
        .lockPlacement(discovered.spaceId(), session)
        .orElseThrow(SpaceAccess::notFound);
  }

  public StudioUserLock.Availability accountAvailability(
      Long actor, Long agentId, @Nullable Long environmentId, boolean lock) {
    var ids = new HashSet<Long>();
    ids.add(actor);
    agents.find(agentId).ifPresent(agent -> ids.add(agent.ownerUserId()));
    if (environmentId != null) {
      environments.find(environmentId).ifPresent(environment -> ids.add(environment.ownerUserId()));
    }
    return users.availability(ids, lock);
  }

  public ExecutionGrants executionGrants(Collection<Check> checks) {
    return new ExecutionGrants(
        checks, relations, users, environments, agents, environmentShares, agentShares);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean revoked(TurnIdentity turn) {
    return revoked(new Check(turn));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean revoked(Check check) {
    return executionGrants(List.of(check)).revoked(check);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean isMember(Long actor, Long space) {
    return enabled(actor) && relations.membership(space, actor);
  }

  private boolean enabled(Long user) {
    return jdbc.sql("select disabled_at is null from user_account where id = :id")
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
