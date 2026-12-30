package fun.fengwk.kkstudio.platform.harness.access;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.account.DirectShareRepository.Grant;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.Edge;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Member;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lock-free observations for one page or a locked execution. */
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
  private final Set<Member> members;
  private final Set<Grant> agentGrants;
  private final Set<Grant> environmentGrants;

  ExecutionGrants(
      Collection<Check> checks,
      SpaceRelations relations,
      StudioUserLock users,
      EnvironmentAccessQuery environmentQuery,
      AgentAccessQuery agents,
      EnvironmentShareService environmentShares,
      AgentShareService agentShares) {
    Set<Edge> requested = new HashSet<>();
    Set<Long> agentIds = new HashSet<>();
    Set<Long> environments = new HashSet<>();
    Set<Long> usersNeeded = new HashSet<>();
    Set<Member> membershipKeys = new HashSet<>();
    Set<Grant> agentKeys = new HashSet<>();
    Set<Grant> environmentKeys = new HashSet<>();
    for (var check : checks) {
      var turn = check.turn();
      agentIds.addAll(turn.delegationPath());
      requested.addAll(chains.computeIfAbsent(turn, ExecutionGrants::chain));
      agentIds.add(turn.agent().agentId());
      usersNeeded.add(turn.actorId());
      usersNeeded.add(turn.agent().ownerId());
      membershipKeys.add(new Member(turn.spaceId(), turn.actorId()));
      if (!turn.actorId().equals(turn.agent().ownerId())) {
        agentKeys.add(new Grant(turn.actorId(), HarnessTurnAuthorization.rootAgentId(turn)));
      }
      if (turn.placement() != null) {
        environments.add(turn.placement().environmentId());
        environmentKeys.add(new Grant(turn.actorId(), turn.placement().environmentId()));
      }
      for (var environment : check.remote()) {
        environments.add(environment);
        environmentKeys.add(new Grant(turn.actorId(), environment));
      }
    }
    agentOwners = agents.activeOwners(agentIds);
    edges = agents.delegations(requested);
    environmentOwners = environmentQuery.activeOwners(environments);
    usersNeeded.addAll(environmentOwners.values());
    accounts = users.availabilityByUser(usersNeeded);
    members = relations.memberships(membershipKeys);
    environmentKeys.removeIf(key -> key.userId().equals(environmentOwners.get(key.assetId())));
    agentGrants = agentShares.currentGrants(agentKeys);
    environmentGrants = environmentShares.currentGrants(environmentKeys);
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
        || !members.contains(new Member(turn.spaceId(), turn.actorId()))
        || !owner.equals(agentOwners.get(turn.agent().agentId()))
        || (!turn.actorId().equals(owner)
            && !agentGrants.contains(
                new Grant(turn.actorId(), HarnessTurnAuthorization.rootAgentId(turn))))) {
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
            && !environmentGrants.contains(new Grant(turn.actorId(), id)));
  }

  private boolean accountRevoked(Long id) {
    var account = accounts.get(id);
    return account == null || account.disabled();
  }
}
