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
      if (account != null && revoked(account, dependency.epoch())) {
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
      with recursive page_threads as materialized (
          select id, root_thread_id, head_entry_id, execution_control
          from harness_thread where root_thread_id = any(:roots)
      ), head_path as (
          select t.id as thread_id, e.id, e.parent_entry_id, e.entry_type, e.payload,
                 false as passed_non_control
          from page_threads t join harness_entry e on e.id = t.head_entry_id
          union all
          select p.thread_id, e.id, e.parent_entry_id, e.entry_type, e.payload,
                 p.passed_non_control or p.entry_type not in ('NOTIFICATION','SETTINGS','FORK','NATIVE_COMPACTION')
          from head_path p join harness_entry e on e.id = p.parent_entry_id
          where p.entry_type not in ('TURN_START','TURN_END','ROOT')
      ), identities as (
          select t.root_thread_id,
                 case when p.entry_type = 'TURN_START' then p.payload -> 'identity'
                      when continuation.id is not null then continuation.payload -> 'identity'
                      else q.identity end as identity,
                 null::uuid as destination_id, null::uuid as source_id
          from head_path p join page_threads t on t.id = p.thread_id
          left join harness_entry continuation on p.entry_type = 'TURN_END'
              and not p.passed_non_control and p.payload ->> 'continueModel' = 'true'
              and continuation.id = (p.payload ->> 'turnStartEntryId')::uuid
              and continuation.payload ->> 'ownerThreadId' = t.id::text
          left join lateral (
              select c.payload -> 'identity' as identity from harness_thread_command c
              where c.thread_id = t.id and c.applied_entry_id is null and c.cancelled_at is null
                  and c.command_type = 'USER_MESSAGE' and c.payload ->> 'identity' is not null
              order by c.sequence limit 1
          ) q on t.execution_control = 'RUNNABLE' and p.entry_type <> 'TURN_START'
              and continuation.id is null
          where p.entry_type in ('ROOT','TURN_START','TURN_END')
            and (t.execution_control = 'RUNNABLE'
                 or (p.entry_type = 'TURN_START' and p.payload ->> 'reason' = 'COMPACTION'))
            and (p.entry_type <> 'TURN_START' or p.payload ->> 'ownerThreadId' = t.id::text)
          union all
          select t.root_thread_id, e.payload -> 'identity',
                 case when x.kind = 'REMOTE' then x.environment_id end, o.copy_from_environment_id
          from page_threads t join harness_execution_exit x on x.thread_id = t.id
          join harness_entry e on e.id = x.turn_start_entry_id and e.entry_type = 'TURN_START'
              and e.payload ->> 'ownerThreadId' = t.id::text
          left join harness_env_operation_exit o on x.kind = 'REMOTE' and o.operation_id = x.execution_id
          where x.state in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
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
      """;

  /** Selects a page of roots from live scheduler, waiting, and exit evidence, not turn history. */
  private List<UUID> activeRootsAfter(UUID after, int limit) {
    List<UUID> sharedRoots =
        jdbc.sql(
                """
        select distinct t.root_thread_id
        from (
            select target_id as thread_id from durable_work where target_type = 'THREAD'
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
    return revoked(users.availability(accounts, false), turn.authorizationEpoch());
  }

  private static boolean revoked(StudioUserLock.Availability availability, long epoch) {
    return availability.disabled() || availability.authorizationEpoch() > epoch;
  }
}
