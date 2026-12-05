package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.ActiveToolExecution;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;

import java.util.Optional;
import java.util.UUID;

/** Joins the frozen Harness identity with current ChatSpace authorization in one read snapshot. */
@Component
class HarnessExecutionLookup implements ExecutionLookup {
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final ChatSpaceAccess access;
  private final AgentAccessQuery agents;

  HarnessExecutionLookup(
      ObjectProvider<HarnessRuntime> runtimes, ChatSpaceAccess access, AgentAccessQuery agents) {
    this.runtimes = runtimes;
    this.access = access;
    this.agents = agents;
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Execution> find(UUID executionId) {
    var runtime = runtimes.getIfAvailable();
    return runtime == null
        ? Optional.empty()
        : runtime.findActiveToolExecution(executionId).flatMap(this::authorize);
  }

  private Optional<Execution> authorize(ActiveToolExecution shell) {
    var turn = shell.turn();
    var actor = turn.actorId();
    var current = access.visiblePlacement(actor, ItemKind.SESSION, shell.sessionId()).orElse(null);
    var frozen = turn.placement();
    UUID environment = shell.environmentId().value();
    if (current == null
        || frozen == null
        || !environment.equals(current.environmentId())
        || !environment.equals(frozen.environmentId())
        || !frozen.cwd().equals(current.cwd())
        || !access.canUseEnv(actor, environment, current.spaceId())) {
      return Optional.empty();
    }
    var agent = turn.agent();
    if (agents
            .find(agent.agentId())
            .filter(asset -> agent.ownerId().equals(asset.ownerUserId()))
            .isEmpty()
        || !access.canUseAgent(actor, agent.agentId(), current.spaceId())) {
      return Optional.empty();
    }
    return Optional.of(
        new Execution(
            turn.turnId(),
            actor,
            shell.sessionId(),
            shell.rootThreadId(),
            current.spaceId(),
            environment,
            current.cwd()));
  }
}
