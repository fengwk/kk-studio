package fun.fengwk.kkstudio.platform.harness.access;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.Edge;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.GrantKey;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.GrantKind;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Lock-free observations for one page or a locked execution. Archive is not revocation. */
public final class ExecutionGrants {
  public record Check(TurnIdentity turn, List<UUID> remote, long operationEpoch) {
    public Check(TurnIdentity turn, UUID target, UUID source, long epoch) {
      this(turn, source == null ? List.of(target) : List.of(target, source), epoch);
    }

    public Check(TurnIdentity turn) {
      this(turn, List.of(), turn.authorizationEpoch());
    }
  }

  private final Map<UUID, UUID> agentOwners;
  private final Map<UUID, UUID> environmentOwners;
  private final Map<UUID, StudioUserLock.Availability> accounts;
  private final Map<TurnIdentity, List<Edge>> chains = new HashMap<>();
  private final Map<Edge, Long> edges;
  private final Map<GrantKey, Long> grants;

  ExecutionGrants(
      Collection<Check> checks,
      SpaceRelations relations,
      StudioUserLock users,
      EnvironmentAccessQuery environmentQuery,
      AgentAccessQuery agents) {
    Set<Edge> requested = new HashSet<>();
    Set<UUID> agentIds = new HashSet<>();
    Set<UUID> environments = new HashSet<>();
    Set<UUID> usersNeeded = new HashSet<>();
    Set<GrantKey> keys = new HashSet<>();
    for (var check : checks) {
      var turn = check.turn();
      agentIds.addAll(turn.delegationPath());
      requested.addAll(chains.computeIfAbsent(turn, ExecutionGrants::chain));
      agentIds.add(turn.agent().agentId());
      usersNeeded.add(turn.actorId());
      usersNeeded.add(turn.agent().ownerId());
      keys.add(new GrantKey(GrantKind.MEMBER, turn.spaceId(), turn.actorId()));
      if (!turn.actorId().equals(turn.agent().ownerId())) {
        keys.add(
            new GrantKey(
                GrantKind.AGENT, turn.spaceId(), HarnessTurnAuthorization.rootAgentId(turn)));
      }
      if (turn.placement() != null) {
        environments.add(turn.placement().environmentId());
        keys.add(
            new GrantKey(GrantKind.ENVIRONMENT, turn.spaceId(), turn.placement().environmentId()));
      }
      for (var environment : check.remote()) {
        environments.add(environment);
        keys.add(new GrantKey(GrantKind.ENVIRONMENT, turn.spaceId(), environment));
      }
    }
    agentOwners = agents.activeOwners(agentIds);
    edges = agents.delegationEpochs(requested);
    environmentOwners = environmentQuery.activeOwners(environments);
    usersNeeded.addAll(environmentOwners.values());
    accounts = users.availabilityByUser(usersNeeded);
    grants = relations.grantEpochs(keys);
  }

  private static List<Edge> chain(TurnIdentity turn) {
    return HarnessTurnAuthorization.delegationEdges(turn).stream()
        .map(edge -> new Edge(edge.parentAgentId(), edge.subagentId()))
        .toList();
  }

  public boolean revoked(Check check) {
    var turn = check.turn();
    long epoch = turn.authorizationEpoch();
    UUID owner = turn.agent().ownerId();
    if (accountRevoked(turn.actorId(), epoch)
        || accountRevoked(owner, epoch)
        || missing(new GrantKey(GrantKind.MEMBER, turn.spaceId(), turn.actorId()), epoch)
        || !owner.equals(agentOwners.get(turn.agent().agentId()))
        || (!turn.actorId().equals(owner)
            && missing(
                new GrantKey(
                    GrantKind.AGENT, turn.spaceId(), HarnessTurnAuthorization.rootAgentId(turn)),
                epoch))) {
      return true;
    }
    var chain = chains.get(turn);
    if (chain == null) {
      return true;
    }
    for (var edge : chain) {
      Long since = edges.get(edge);
      if (!owner.equals(agentOwners.get(edge.parent())) || since == null || since > epoch) {
        return true;
      }
    }
    var placement = turn.placement();
    return (placement != null
            && (!placement
                    .environmentOwnerId()
                    .equals(environmentOwners.get(placement.environmentId()))
                || environmentRevoked(turn, placement.environmentId(), epoch)))
        || check.remote().stream()
            .anyMatch(id -> environmentRevoked(turn, id, check.operationEpoch()));
  }

  private boolean environmentRevoked(TurnIdentity turn, UUID id, long epoch) {
    var owner = environmentOwners.get(id);
    return owner == null
        || accountRevoked(owner, epoch)
        || (!owner.equals(turn.actorId())
            && missing(new GrantKey(GrantKind.ENVIRONMENT, turn.spaceId(), id), epoch));
  }

  private boolean missing(GrantKey key, long epoch) {
    Long since = grants.get(key);
    return since == null || since > epoch;
  }

  private boolean accountRevoked(UUID id, long epoch) {
    var account = accounts.get(id);
    return account == null || account.revokes(epoch);
  }
}
