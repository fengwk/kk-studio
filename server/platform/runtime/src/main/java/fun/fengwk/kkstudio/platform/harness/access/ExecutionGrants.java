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

/** Lock-free observations for one page or a locked execution. Archive is not revocation. */
public final class ExecutionGrants {
  public record Check(TurnIdentity turn, List<Long> remote) {
    public Check(TurnIdentity turn, Long target, Long source) {
      this(turn, source == null ? List.of(target) : List.of(target, source));
    }

    public Check(TurnIdentity turn) {
      this(turn, List.of());
    }
  }

  private final Map<Long, Long> agentOwners;
  private final Map<Long, Long> environmentOwners;
  private final Map<Long, StudioUserLock.Availability> accounts;
  private final Map<TurnIdentity, List<Edge>> chains = new HashMap<>();
  private final Set<Edge> edges;
  private final Set<GrantKey> grants;

  ExecutionGrants(
      Collection<Check> checks,
      SpaceRelations relations,
      StudioUserLock users,
      EnvironmentAccessQuery environmentQuery,
      AgentAccessQuery agents) {
    Set<Edge> requested = new HashSet<>();
    Set<Long> agentIds = new HashSet<>();
    Set<Long> environments = new HashSet<>();
    Set<Long> usersNeeded = new HashSet<>();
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
    edges = agents.delegations(requested);
    environmentOwners = environmentQuery.activeOwners(environments);
    usersNeeded.addAll(environmentOwners.values());
    accounts = users.availabilityByUser(usersNeeded);
    grants = relations.grants(keys);
  }

  private static List<Edge> chain(TurnIdentity turn) {
    return HarnessTurnAuthorization.delegationEdges(turn).stream()
        .map(edge -> new Edge(edge.parentAgentId(), edge.subagentId()))
        .toList();
  }

  public boolean revoked(Check check) {
    var turn = check.turn();
    Long owner = turn.agent().ownerId();
    if (accountRevoked(turn.actorId())
        || accountRevoked(owner)
        || !grants.contains(new GrantKey(GrantKind.MEMBER, turn.spaceId(), turn.actorId()))
        || !owner.equals(agentOwners.get(turn.agent().agentId()))
        || (!turn.actorId().equals(owner)
            && !grants.contains(
                new GrantKey(
                    GrantKind.AGENT,
                    turn.spaceId(),
                    HarnessTurnAuthorization.rootAgentId(turn))))) {
      return true;
    }
    var chain = chains.get(turn);
    if (chain == null) {
      return true;
    }
    for (var edge : chain) {
      if (!owner.equals(agentOwners.get(edge.parent())) || !edges.contains(edge)) {
        return true;
      }
    }
    var placement = turn.placement();
    return (placement != null
            && (!placement
                    .environmentOwnerId()
                    .equals(environmentOwners.get(placement.environmentId()))
                || environmentRevoked(turn, placement.environmentId())))
        || check.remote().stream().anyMatch(id -> environmentRevoked(turn, id));
  }

  private boolean environmentRevoked(TurnIdentity turn, Long id) {
    var owner = environmentOwners.get(id);
    return owner == null
        || accountRevoked(owner)
        || (!owner.equals(turn.actorId())
            && !grants.contains(new GrantKey(GrantKind.ENVIRONMENT, turn.spaceId(), id)));
  }

  private boolean accountRevoked(Long id) {
    var account = accounts.get(id);
    return account == null || account.disabled();
  }
}
