package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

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

  public record Page(List<UUID> roots, Set<UUID> suspects) {}

  /** The shortlist and account observations share a snapshot; no application locks are taken. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Page pageAfter(UUID after, int limit) {
    var roots = activeRootsAfter(after, limit);
    if (roots.isEmpty()) {
      return new Page(roots, Set.of());
    }
    var dependencies =
        jdbc.sql(PAGE_DEPENDENCIES)
            .param("roots", new SqlArrayValue("uuid", roots.toArray(UUID[]::new)))
            .query(
                (rs, row) ->
                    new Dependency(
                        rs.getObject("root_thread_id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        rs.getLong("epoch")))
            .list();
    if (dependencies.isEmpty()) {
      return new Page(roots, Set.of());
    }
    Set<UUID> ids = new HashSet<>();
    dependencies.forEach(dependency -> ids.add(dependency.account()));
    var availability = users.availabilityByUser(ids);
    Set<UUID> suspects = new HashSet<>();
    for (var dependency : dependencies) {
      var account = availability.get(dependency.account());
      if (account == null || account.revokes(dependency.epoch())) {
        suspects.add(dependency.root());
      }
    }
    return new Page(roots, Set.copyOf(suspects));
  }

  private record Dependency(UUID root, UUID account, long epoch) {}

  // Follow only the page's head suffixes, stopping at the nearest turn boundary. Surviving
  // executions have their own immutable anchors, which can differ from the current head.
  private static final String PAGE_DEPENDENCIES =
      """
      with recursive candidate_threads as materialized (
          select id, root_thread_id, head_entry_id, execution_control
          from harness_thread where root_thread_id = any(:roots)
      ), %s, identities as (
          select root_thread_id, identity, null::uuid as destination_id, null::uuid as source_id
          from active
          union all
          select t.root_thread_id, e.payload -> 'identity',
                 case when x.kind = 'REMOTE' then x.environment_id end, o.copy_from_environment_id
          from candidate_threads t join harness_execution_exit x on x.thread_id = t.id
          join harness_entry e on e.id = x.turn_start_entry_id and e.kind = 'TURN_START'
              and e.payload ->> 'ownerThreadId' = t.id::text
          left join harness_env_operation_exit o on x.kind = 'REMOTE' and o.execution_id = x.execution_id
          where x.status in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
      )
      select i.root_thread_id, accounts.account_id,
             min((i.identity ->> 'authorizationEpoch')::bigint) as epoch
      from identities i
      cross join lateral (
          select (i.identity ->> 'actorId')::uuid as account_id
          union all select (i.identity #>> '{agent,ownerId}')::uuid
          union all select owner_user_id from environment
              where id in ((i.identity #>> '{placement,environmentId}')::uuid, i.destination_id, i.source_id)
      ) accounts
      where i.identity is not null and accounts.account_id is not null
      group by i.root_thread_id, accounts.account_id
      """
          .formatted(HarnessRevocationQuery.ACTIVE_TURNS);

  /** Selects a page of roots from live scheduler, waiting, and exit evidence, not turn history. */
  private List<UUID> activeRootsAfter(UUID after, int limit) {
    List<UUID> sharedRoots =
        jdbc.sql(
                """
        select distinct t.root_thread_id
        from (
            select target_id as thread_id from durable_work where target_kind = 'THREAD'
            union all
            select thread_id from harness_thread_command
              where applied_entry_id is null and cancelled_at is null
                and payload ->> 'identity' is not null
            union all
            select thread_id from harness_tool_invocation
              where status in ('WAITING_APPROVAL','WAITING_INPUT','WAITING_CHILD','READY','RUNNING')
            union all
            select child_thread_id from harness_thread_join
              where terminal_entry_id is null and superseded_by_invocation_id is null
            union all
            %s
            union all
            select thread_id from harness_execution_exit where status = 'UNCONFIRMED'
              and access_revoked_at is null
            union all
            select thread_id from harness_execution_exit where kind = 'REMOTE'
              and status = 'ABANDONED' and access_revoked_at is null
        ) live join harness_thread t on t.id = live.thread_id
        where t.root_thread_id > :after
        order by t.root_thread_id limit :limit
        """
                    .formatted(LiveJobThreads.SQL))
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
            where execution_id = :execution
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
    return users.availability(accounts, false).revokes(turn.authorizationEpoch());
  }
}
