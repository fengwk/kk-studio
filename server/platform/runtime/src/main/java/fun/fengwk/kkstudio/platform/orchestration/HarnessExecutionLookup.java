package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization.AuthorizationSource;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Joins the frozen Harness identity with current space authorization in one read snapshot. */
@Component
public class HarnessExecutionLookup implements ExecutionLookup {
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final SpaceAccess access;
  private final AgentAccessQuery agents;
  private final HarnessPlacementQuery placements;

  HarnessExecutionLookup(
      ObjectProvider<HarnessRuntime> runtimes,
      SpaceAccess access,
      AgentAccessQuery agents,
      HarnessPlacementQuery placements) {
    this.runtimes = runtimes;
    this.access = access;
    this.agents = agents;
    this.placements = placements;
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Execution> find(UUID executionId) {
    var runtime = runtimes.getIfAvailable();
    return runtime == null
        ? Optional.empty()
        : runtime.findActiveExecution(executionId).flatMap(this::authorize);
  }

  public Optional<Execution> authorize(ActiveExecution active) {
    var turn = active.turn();
    var actor = turn.actorId();
    var delegated = HarnessTurnAuthorization.delegatedSource(turn);
    UUID authorizationSession = active.sessionId();
    if (delegated != null) {
      var roots = placements.threadRoots(List.of(active.rootThreadId()));
      if (roots.isEmpty()) {
        return Optional.empty();
      }
      authorizationSession = roots.getFirst().sessionId();
    }
    var current =
        access.visiblePlacement(actor, ItemKind.SESSION, authorizationSession).orElse(null);
    var frozen = turn.placement();
    UUID environment = active.environmentId().value();
    if (current == null
        || frozen == null
        || !environment.equals(current.environmentId())
        || !environment.equals(frozen.environmentId())
        || !frozen.cwd().equals(current.cwd())
        || !access.canUseEnv(actor, environment, current.spaceId())) {
      return Optional.empty();
    }
    var agentId = turn.agent().agentId();
    var ownerId = turn.agent().ownerId();
    if (delegated != null) {
      var root =
          HarnessJson.STRICT.readValue(delegated.rootAuthorization(), AuthorizationSource.class);
      if (!current.spaceId().equals(root.spaceId())
          || !access.canUseDelegations(delegated.delegations())) {
        return Optional.empty();
      }
      agentId = root.agent().asset().id();
      ownerId = root.agent().ownerId();
    }
    UUID expectedOwner = ownerId;
    if (agents.find(agentId).filter(asset -> expectedOwner.equals(asset.ownerUserId())).isEmpty()
        || !access.canUseAgent(actor, agentId, current.spaceId())) {
      return Optional.empty();
    }
    return Optional.of(
        new Execution(
            turn.turnId(),
            actor,
            active.sessionId(),
            active.rootThreadId(),
            current.spaceId(),
            environment,
            current.cwd()));
  }
}
