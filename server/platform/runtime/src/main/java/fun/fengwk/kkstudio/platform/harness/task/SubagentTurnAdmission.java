package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;

import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Revalidates delegated authority before the kernel's parent head and Join CAS. */
@Component
public class SubagentTurnAdmission {
  private final HarnessTurnAuthorization authorization;
  // Agent 快照读取依赖工具目录，目录中的 task 工具通过准入服务读取 Agent。
  private final ObjectProvider<AgentRuntimeReader> agents;
  private final TurnPreparation turnPreparation;
  private final TransactionTemplate transactions;

  public SubagentTurnAdmission(
      HarnessTurnAuthorization authorization,
      ObjectProvider<AgentRuntimeReader> agents,
      TurnPreparation turnPreparation,
      PlatformTransactionManager transactions) {
    this.authorization = authorization;
    this.agents = agents;
    this.turnPreparation = turnPreparation;
    this.transactions = new TransactionTemplate(transactions);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Runs the action while the delegation is still locked, so an append commits under it. */
  public <T> T withSelection(
      UUID root,
      TurnIdentity parent,
      UUID agent,
      TurnPreparation.Target target,
      Function<TurnPreparation.Selection, T> action) {
    return transactions.execute(status -> action.apply(select(root, parent, agent, target)));
  }

  public <T> T commit(
      UUID root,
      TurnIdentity parent,
      TurnPreparation.Prepared prepared,
      BiFunction<AgentRuntime, String, T> accept) {
    var expected = prepared.selection();
    return transactions.execute(
        status -> {
          var actual = select(root, parent, expected.agent().agentId(), expected.target());
          if (!expected.equals(actual)) {
            throw new SubagentTaskRejectedException(
                "Subagent selection or authorization changed while preparing the task");
          }
          String preparation = turnPreparation.freeze(prepared, actual);
          return accept.apply(actual.agent(), preparation);
        });
  }

  private TurnPreparation.Selection select(
      UUID root, TurnIdentity parent, UUID id, TurnPreparation.Target target) {
    authorization.lockDelegation(root, parent, id);
    AgentRuntime agent = agents.getObject().resolve(id, null);
    if (!agent.ownerId().equals(parent.agent().ownerId())) {
      throw new SubagentTaskRejectedException("Subagent owner changed");
    }
    return turnPreparation.select(
        TurnPreparation.Purpose.MESSAGE,
        parent.actorId(),
        target,
        parent.spaceId(),
        parent.placement(),
        agent);
  }

  AgentRuntime currentAgent(UUID agentId, UUID ownerId) {
    return transactions.execute(status -> agents.getObject().readCurrentAgent(agentId, ownerId));
  }
}
