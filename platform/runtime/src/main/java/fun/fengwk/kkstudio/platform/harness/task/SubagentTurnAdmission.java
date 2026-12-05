package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Revalidates delegated authority before the kernel's parent head and Join CAS. */
@Component
public class SubagentTurnAdmission {
  private final HarnessTurnAuthorization authorization;
  private final SessionInitialSettings agents;
  private final BuiltinHostPreparation host;
  private final LocalTurnPreparation localTurns;
  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;

  public SubagentTurnAdmission(
      HarnessTurnAuthorization authorization,
      @Lazy SessionInitialSettings agents,
      @Lazy BuiltinHostPreparation host,
      LocalTurnPreparation localTurns,
      JdbcClient jdbc,
      PlatformTransactionManager transactions) {
    this.authorization = authorization;
    this.agents = agents;
    this.host = host;
    this.localTurns = localTurns;
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactions);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public record Selection(AgentSnapshot snapshot, String authorizationSource) {}

  public record Prepared(Selection selection, AgentSnapshot snapshot) {}

  public Prepared prepare(UUID root, TurnIdentity parent, UUID agent, String name) {
    var selection =
        Objects.requireNonNull(transactions.execute(status -> select(root, parent, agent, name)));
    var snapshot = host.prepare(selection.snapshot(), parent.placement());
    return new Prepared(selection, localTurns.prepare(snapshot, parent.placement()));
  }

  public <T> T commit(UUID root, TurnIdentity parent, Prepared prepared, Supplier<T> accept) {
    var expected = prepared.selection();
    return Objects.requireNonNull(
        transactions.execute(
            status -> {
              var actual =
                  select(
                      root,
                      parent,
                      expected.snapshot().agentId(),
                      expected.snapshot().settings().agentName());
              if (!expected.equals(actual)) {
                throw new SubagentTaskRejectedException(
                    "Subagent selection or authorization changed while preparing the task");
              }
              return accept.get();
            }));
  }

  private Selection select(UUID root, TurnIdentity parent, UUID id, String name) {
    String source = authorization.lockDelegation(root, parent, id);
    AgentSnapshot agent = agents.resolve(id, parent.agent().ownerId(), null);
    if (!Objects.equals(agent.settings().agentName(), name)) {
      throw new SubagentTaskRejectedException(
          "The frozen Subagent selection is no longer available");
    }
    return new Selection(agent, source);
  }

  UUID newThreadHead(UUID thread) {
    return jdbc.sql("select head_entry_id from harness_thread where id=:id")
        .param("id", thread)
        .query(UUID.class)
        .single();
  }
}
