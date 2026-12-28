package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.ExecutionExitStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** ExecutionExit 聚合的 PostgreSQL 实现。 */
final class PostgresqlExecutionExitStore implements ExecutionExitStore {

  private final PostgresqlHarnessTransaction tx;

  PostgresqlExecutionExitStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public ExecutionExitFact register(ExecutionExitFact fact) {
    tx.checkOpen();
    Objects.requireNonNull(fact, "fact");
    tx.requireLocked(LockKey.thread(fact.threadId()));
    if (tx.threads().find(fact.threadId()).isEmpty()) {
      throw new IllegalArgumentException("thread " + fact.threadId() + " does not exist");
    }
    Optional<ExecutionExitFact> stored = tx.exits().find(fact.executionId());
    if (stored.isPresent()) {
      requireSameExecutionIdentity(stored.get(), fact);
      return stored.get();
    }
    if (fact.parentExecutionId() != null) {
      ExecutionExitFact parent = tx.exits().find(fact.parentExecutionId()).orElse(null);
      if (parent == null) {
        throw new IllegalArgumentException(
            "parent execution " + fact.parentExecutionId() + " does not exist");
      }
      fact.requireRemoteParent(parent);
    }
    tx.updateJdbc(
        """
        insert into harness_execution_exit (
            execution_id, thread_id, turn_start_entry_id, invocation_id, attempt,
            owner_lease_token, kind, parent_execution_id, environment_id, capability, status,
            created_at, confirmed_at, abandoned_at, access_revoked_at
        ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        fact.executionId(),
        fact.threadId(),
        fact.turnStartEntryId(),
        fact.invocationId(),
        fact.attempt(),
        fact.ownerLeaseToken(),
        fact.kind().name(),
        fact.parentExecutionId(),
        fact.environmentId() == null ? null : fact.environmentId().value(),
        fact.capability(),
        fact.state().name(),
        PostgresqlHarnessRows.timestamp(fact.registeredAt()),
        PostgresqlHarnessRows.timestamp(fact.confirmedAt()),
        PostgresqlHarnessRows.timestamp(fact.abandonedAt()),
        PostgresqlHarnessRows.timestamp(fact.accessRevokedAt()));
    if (fact.state() == ExecutionExitState.UNCONFIRMED) {
      notifyUnconfirmedChange(fact.threadId());
    }
    return fact;
  }

  @Override
  public Optional<ExecutionExitFact> confirm(
      ExecutionExitFact expected, ExecutionExitState state, Instant confirmedAt) {
    tx.checkOpen();
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(confirmedAt, "confirmedAt");
    if (!state.confirmed()) {
      throw new IllegalArgumentException("confirmation requires real exit evidence");
    }
    ExecutionExitFact stored = tx.exits().find(expected.executionId()).orElse(null);
    if (stored == null) {
      return Optional.empty();
    }
    tx.requireLocked(LockKey.thread(stored.threadId()));
    requireSameExecutionIdentity(stored, expected);
    if (stored.state() == state) {
      return Optional.of(stored);
    }
    if (stored.state().confirmed()) {
      throw new IllegalArgumentException(
          "execution " + stored.executionId() + " is already confirmed as " + stored.state());
    }
    ExecutionExitFact confirmed = stored.confirm(state, confirmedAt);
    tx.updateJdbc(
        """
        update harness_execution_exit
           set updated_at = current_timestamp, status = ?, confirmed_at = ?
         where execution_id = ? and status in ('UNCONFIRMED', 'ABANDONED')
        """,
        confirmed.state().name(),
        PostgresqlHarnessRows.timestamp(confirmed.confirmedAt()),
        expected.executionId());
    if (stored.state() == ExecutionExitState.UNCONFIRMED) {
      notifyUnconfirmedChange(stored.threadId());
    }
    return tx.exits().find(expected.executionId());
  }

  @Override
  public Optional<ExecutionExitFact> abandon(ExecutionExitFact expected, Instant abandonedAt) {
    tx.checkOpen();
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(abandonedAt, "abandonedAt");
    ExecutionExitFact stored = tx.exits().find(expected.executionId()).orElse(null);
    if (stored == null) {
      return Optional.empty();
    }
    tx.requireLocked(LockKey.thread(stored.threadId()));
    requireSameExecutionIdentity(stored, expected);
    ExecutionExitFact abandoned = stored.abandon(abandonedAt);
    if (abandoned == stored) {
      return Optional.of(stored);
    }
    tx.updateJdbc(
        """
        update harness_execution_exit
           set updated_at = current_timestamp, status = 'ABANDONED', abandoned_at = ?
         where execution_id = ? and status = 'UNCONFIRMED'
        """,
        PostgresqlHarnessRows.timestamp(abandoned.abandonedAt()),
        expected.executionId());
    notifyUnconfirmedChange(stored.threadId());
    return tx.exits().find(expected.executionId());
  }

  @Override
  public void markAccessRevoked(ExecutionExitFact expected, Instant at) {
    tx.checkOpen();
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(at, "at");
    ExecutionExitFact stored = tx.exits().find(expected.executionId()).orElse(null);
    if (stored == null) {
      throw new IllegalArgumentException("execution " + expected.executionId() + " does not exist");
    }
    tx.requireLocked(LockKey.thread(stored.threadId()));
    requireSameExecutionIdentity(stored, expected);
    ExecutionExitFact marked = stored.markAccessRevoked(at);
    if (marked == stored) {
      return;
    }
    tx.updateJdbc(
        """
        update harness_execution_exit
           set updated_at = current_timestamp, access_revoked_at = ?
         where execution_id = ? and confirmed_at is null and access_revoked_at is null
        """,
        PostgresqlHarnessRows.timestamp(marked.accessRevokedAt()),
        expected.executionId());
    if (stored.state() == ExecutionExitState.UNCONFIRMED) {
      notifyUnconfirmedChange(stored.threadId());
    }
  }

  @Override
  public List<ExecutionExitFact> loadUnconfirmedByThreads(Collection<UUID> threadIds) {
    tx.checkOpen();
    List<UUID> ids = threadIds.stream().distinct().toList();
    if (ids.isEmpty()) {
      return List.of();
    }
    return tx.queryList(
        "select * from harness_execution_exit where thread_id in ("
            + PostgresqlHarnessTransaction.placeholders(ids.size())
            + ") and status = 'UNCONFIRMED' order by thread_id, created_at, execution_id",
        PostgresqlHarnessRows.EXECUTION_EXIT,
        ids.toArray());
  }

  @Override
  public List<ExecutionExitFact> loadUnconfirmed(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        """
        select * from harness_execution_exit
         where thread_id = ? and status = 'UNCONFIRMED'
         order by created_at, execution_id
        """,
        PostgresqlHarnessRows.EXECUTION_EXIT,
        threadId);
  }

  @Override
  public List<ExecutionExitFact> loadAbandoned(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        """
        select * from harness_execution_exit
         where thread_id = ? and status = 'ABANDONED'
         order by created_at, execution_id
        """,
        PostgresqlHarnessRows.EXECUTION_EXIT,
        threadId);
  }

  @Override
  public List<ExecutionExitFact> loadUnconfirmedRemote(EnvironmentId environmentId) {
    tx.checkOpen();
    Objects.requireNonNull(environmentId, "environmentId");
    return tx.queryList(
        """
        select * from harness_execution_exit
         where environment_id = ? and kind in ('REMOTE', 'JOB') and status = 'UNCONFIRMED'
         order by created_at, execution_id
        """,
        PostgresqlHarnessRows.EXECUTION_EXIT,
        environmentId.value());
  }

  @Override
  public List<ExecutionExitFact> loadRemote(UUID invocationId, int attempt) {
    tx.checkOpen();
    Objects.requireNonNull(invocationId, "invocationId");
    if (attempt < 1) {
      throw new IllegalArgumentException("attempt must be positive");
    }
    return tx.queryList(
        """
        select * from harness_execution_exit
         where invocation_id = ? and attempt = ? and kind = 'REMOTE'
         order by created_at, execution_id
        """,
        PostgresqlHarnessRows.EXECUTION_EXIT,
        invocationId,
        attempt);
  }

  @Override
  public Optional<ExecutionExitFact> find(UUID executionId) {
    tx.checkOpen();
    Objects.requireNonNull(executionId, "executionId");
    return tx.queryOne(
        "select * from harness_execution_exit where execution_id = ?",
        PostgresqlHarnessRows.EXECUTION_EXIT,
        executionId);
  }

  private void notifyUnconfirmedChange(UUID threadId) {
    tx.notifyThreadSnapshotChanged(threadId);
    tx.notifyExecutionTree(tx.executionRootOfThread(threadId));
  }

  private static void requireSameExecutionIdentity(
      ExecutionExitFact stored, ExecutionExitFact requested) {
    if (!stored.identity().equals(requested.identity())) {
      throw new IllegalArgumentException(
          "execution " + stored.executionId() + " identity cannot be replaced");
    }
  }
}
