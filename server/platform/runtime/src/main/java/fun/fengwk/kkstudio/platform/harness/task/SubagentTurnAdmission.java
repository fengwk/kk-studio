package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Revalidates delegated authority before the kernel's parent head and Join CAS. */
@Component
public class SubagentTurnAdmission {
  private final HarnessTurnAuthorization authorization;
  private final SessionInitialSettings agents;
  private final TurnPreparation turnPreparation;
  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;

  public SubagentTurnAdmission(
      HarnessTurnAuthorization authorization,
      @Lazy SessionInitialSettings agents,
      @Lazy TurnPreparation turnPreparation,
      JdbcClient jdbc,
      PlatformTransactionManager transactions) {
    this.authorization = authorization;
    this.agents = agents;
    this.turnPreparation = turnPreparation;
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactions);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public record Selection(
      TurnPreparation.Selection candidate,
      AgentSnapshot snapshot,
      String authorizationSource,
      TurnPreparation.Target target) {}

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
      UUID root, TurnIdentity parent, Prepared prepared, Function<AgentSnapshot, T> accept) {
    var expected = prepared.selection();
    return Objects.requireNonNull(
        transactions.execute(
            status -> {
              var actual =
                  select(
                      root,
                      parent,
                      expected.snapshot().agentId(),
                      expected.snapshot().settings().agentName(),
                      expected.target());
              if (!expected.equals(actual)) {
                throw new SubagentTaskRejectedException(
                    "Subagent selection or authorization changed while preparing the task");
              }
              AgentSnapshot frozen =
                  turnPreparation.freeze(prepared.preparation(), actual.candidate());
              return accept.apply(frozen);
            }));
  }

  private Selection select(
      UUID root, TurnIdentity parent, UUID id, String name, TurnPreparation.Target target) {
    String source = authorization.lockDelegation(root, parent, id);
    AgentSnapshot agent = agents.resolve(id, parent.agent().ownerId(), null);
    TurnPreparation.requireBoundEnvironment(agent, parent.placement());
    var candidate =
        turnPreparation.select(
            TurnPreparation.Purpose.MESSAGE,
            parent.actorId(),
            target,
            source,
            parent.placement(),
            agent);
    return new Selection(candidate, agent, source, target);
  }

  UUID newThreadHead(UUID thread) {
    return jdbc.sql("select head_entry_id from harness_thread where id=:id")
        .param("id", thread)
        .query(UUID.class)
        .single();
  }
}
