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

import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;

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

  public record Selection(
      TurnPreparation.Selection candidate, AgentRuntime snapshot, TurnPreparation.Target target) {}

  public record Prepared(Selection selection, TurnPreparation.Prepared preparation) {}

  public void validate(
      UUID root, TurnIdentity parent, UUID agent, String name, TurnPreparation.Target target) {
    transactions.executeWithoutResult(status -> select(root, parent, agent, name, target));
  }

  public Prepared prepare(
      UUID root, TurnIdentity parent, UUID agent, String name, TurnPreparation.Target target) {
    var selection =
        Objects.requireNonNull(
            transactions.execute(status -> select(root, parent, agent, name, target)));
    return new Prepared(selection, turnPreparation.prepare(selection.candidate()));
  }

  public <T> T commit(
      UUID root,
      TurnIdentity parent,
      Prepared prepared,
      BiFunction<AgentRuntime, String, T> accept) {
    var expected = prepared.selection();
    return transactions.execute(
        status -> {
          var actual =
              select(
                  root,
                  parent,
                  expected.snapshot().agentId(),
                  expected.snapshot().name(),
                  expected.target());
          if (!expected.equals(actual)) {
            throw new SubagentTaskRejectedException(
                "Subagent selection or authorization changed while preparing the task");
          }
          String preparation = turnPreparation.freeze(prepared.preparation(), actual.candidate());
          return accept.apply(actual.snapshot(), preparation);
        });
  }

  private Selection select(
      UUID root, TurnIdentity parent, UUID id, String name, TurnPreparation.Target target) {
    authorization.lockDelegation(root, parent, id);
    AgentRuntime agent = agents.getObject().resolve(id, null);
    if (!agent.ownerId().equals(parent.agent().ownerId())) {
      throw new SubagentTaskRejectedException("Subagent owner changed");
    }
    TurnPreparation.requireBoundEnvironment(agent, parent.placement());
    var candidate =
        turnPreparation.select(
            TurnPreparation.Purpose.MESSAGE,
            parent.actorId(),
            target,
            parent.spaceId(),
            parent.placement(),
            agent);
    return new Selection(candidate, agent, target);
  }

  AgentRuntime currentAgent(UUID agentId, UUID ownerId) {
    return transactions.execute(status -> agents.getObject().readCurrentAgent(agentId, ownerId));
  }
}
