package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Account-only checks against the current committed state. These reads take no product locks. */
@Repository
public class HarnessAccountEligibility {
  private final JdbcClient jdbc;
  private final StudioUserLock users;
  private final BuiltinActiveRoots builtinRoots;
  private final LocalActiveRoots localRoots;

  public HarnessAccountEligibility(
      JdbcClient jdbc,
      StudioUserLock users,
      BuiltinActiveRoots builtinRoots,
      LocalActiveRoots localRoots) {
    this.jdbc = jdbc;
    this.users = users;
    this.builtinRoots = builtinRoots;
    this.localRoots = localRoots;
  }

  /** Selects a page of roots from live scheduler, waiting, and exit evidence, not turn history. */
  public List<UUID> activeRootsAfter(UUID after, int limit) {
    List<UUID> sharedRoots =
        jdbc.sql(
                """
        select distinct t.root_thread_id
        from (
            select target_id as thread_id from durable_work where target_type = 'THREAD'
            union all
            select thread_id from harness_thread_command
              where applied_entry_id is null and cancelled_at is null
                and payload -> 'identity' is not null
            union all
            select thread_id from harness_tool_invocation
              where status in ('WAITING_APPROVAL','WAITING_INPUT','WAITING_CHILD','READY','RUNNING')
            union all
            select child_thread_id from harness_thread_join
              where terminal_entry_id is null and superseded_by_invocation_id is null
            union all
            select thread_id from harness_execution_exit where state = 'UNCONFIRMED'
              and access_revoked_at is null
            union all
            select thread_id from harness_execution_exit where kind = 'REMOTE'
              and state = 'ABANDONED' and access_revoked_at is null
        ) live join harness_thread t on t.id = live.thread_id
        where t.root_thread_id > :after
        order by t.root_thread_id limit :limit
        """)
            .param("after", after)
            .param("limit", limit)
            .query(UUID.class)
            .list();
    return Stream.of(sharedRoots, builtinRoots.after(after, limit), localRoots.after(after, limit))
        .flatMap(List::stream)
        .distinct()
        .sorted(UuidOrder.COMPARATOR)
        .limit(limit)
        .toList();
  }

  public boolean revoked(TurnIdentity turn) {
    Set<UUID> ids = new HashSet<>();
    ids.add(turn.actorId());
    ids.add(turn.agent().ownerId());
    if (turn.placement() != null) {
      jdbc.sql("select owner_user_id from environment where id = :id")
          .param("id", turn.placement().environmentId())
          .query(UUID.class)
          .optional()
          .ifPresent(ids::add);
    }
    return revoked(ids, turn);
  }

  public boolean revoked(TurnIdentity turn, ExecutionExitFact fact) {
    if (fact.kind() != ExecutionExitKind.REMOTE) {
      return false;
    }
    Set<UUID> ids =
        jdbc.sql(
                """
        select distinct owner_user_id from environment
        where id in (:destination, (
            select copy_from_environment_id from harness_env_operation_exit
            where operation_id = :execution
        ))
        """)
            .param("destination", fact.environmentId().value())
            .param("execution", fact.executionId())
            .query(UUID.class)
            .set();
    return !ids.isEmpty() && revoked(ids, turn);
  }

  /** The event is only a hint: it may be delivered after the account was restored. */
  public boolean revoked(UUID account, TurnIdentity turn) {
    return revoked(Set.of(account), turn);
  }

  private boolean revoked(Set<UUID> accounts, TurnIdentity turn) {
    var availability = users.availability(accounts, false);
    // Both timestamps use database milliseconds. Equality cannot prove a prior admission.
    return availability.disabled()
        || (availability.reenabledAt() != null
            && turn.acceptedAtEpochMillis() != null
            && availability.reenabledAt().toEpochMilli() > turn.acceptedAtEpochMillis());
  }
}
