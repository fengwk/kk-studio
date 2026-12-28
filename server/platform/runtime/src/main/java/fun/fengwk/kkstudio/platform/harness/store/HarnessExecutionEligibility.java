package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionGrants.Check;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Execution checks against the current committed state. These reads take no product locks. */
@Repository
public class HarnessExecutionEligibility {
  private final JdbcClient jdbc;
  private final SpaceAccess access;
  private final List<DriverActivity> drivers;
  private final String pageDependenciesSql;
  private final String activeRootsSql;

  public HarnessExecutionEligibility(
      JdbcClient jdbc, SpaceAccess access, List<DriverActivity> drivers, LiveJobThreads liveJobs) {
    this.jdbc = jdbc;
    this.access = access;
    this.drivers = List.copyOf(drivers);
    this.pageDependenciesSql =
        PAGE_DEPENDENCIES_SQL.formatted(
            HarnessRevocationQuery.activeTurns(liveJobs),
            TurnAuthorizationStore.selectColumns("a", "auth_"));
    this.activeRootsSql = ACTIVE_ROOTS_SQL.formatted(liveJobs.sql());
  }

  public record Page(List<UUID> roots, Set<UUID> suspects) {}

  /** The shortlist and grant observations share a snapshot; no application locks are taken. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Page pageAfter(UUID after, int limit) {
    var roots = activeRootsAfter(after, limit);
    if (roots.isEmpty()) {
      return new Page(roots, Set.of());
    }
    var dependencies =
        jdbc.sql(pageDependenciesSql)
            .param("roots", new SqlArrayValue("uuid", roots.toArray(UUID[]::new)))
            .query(
                (rs, row) -> {
                  if (rs.getObject("auth_control_id", UUID.class) == null) {
                    throw new IllegalStateException(
                        "eligibility turn authorization snapshot is missing");
                  }
                  if (!rs.getBoolean("source_valid")) {
                    throw new IllegalStateException(
                        "eligibility control authorization source is invalid or cross-root");
                  }
                  return new Dependency(
                      rs.getObject("root_thread_id", UUID.class),
                      check(
                          TurnAuthorizationStore.mapRow(rs, "auth_"),
                          rs.getObject("destination_id", UUID.class),
                          rs.getObject("source_id", UUID.class),
                          rs.getObject("epoch", Long.class)));
                })
            .list();
    if (dependencies.isEmpty()) {
      return new Page(roots, Set.of());
    }
    var grants = access.executionGrants(dependencies.stream().map(Dependency::check).toList());
    Set<UUID> suspects = new HashSet<>();
    for (var dependency : dependencies) {
      if (grants.revoked(dependency.check())) {
        suspects.add(dependency.root());
      }
    }
    return new Page(roots, Set.copyOf(suspects));
  }

  private record Dependency(UUID root, Check check) {}

  private static Check check(TurnIdentity turn, UUID destination, UUID source, Long epoch) {
    return destination == null
        ? new Check(turn)
        : new Check(turn, destination, source, epoch == null ? turn.authorizationEpoch() : epoch);
  }

  // Follow only the page's head suffixes, stopping at the nearest turn boundary. Surviving
  // executions have their own immutable anchors, which can differ from the current head.
  private static final String PAGE_DEPENDENCIES_SQL =
      """
      with recursive candidate_threads as materialized (
          select id, session_id, root_thread_id, head_entry_id, execution_control
          from harness_thread where root_thread_id = any(:roots)
      ), %s, identities as (
          select root_thread_id, source_thread_id, turn_ref, null::uuid as destination_id, null::uuid as source_id, null::bigint as epoch
          from active
          union all
          select t.root_thread_id, t.id, cast(e.payload ->> 'identity' as uuid),
                 case when x.kind = 'REMOTE' then x.environment_id end, o.copy_from_environment_id, o.authorization_epoch
          from candidate_threads t join harness_execution_exit x on x.thread_id = t.id
          join harness_entry e on e.id = x.turn_start_entry_id and e.kind in ('TURN_START','COMPACTION_START','NATIVE_LAUNCH')
              and e.session_id = t.session_id and e.payload ->> 'ownerThreadId' = t.id::text
          left join harness_env_operation_exit o on x.kind = 'REMOTE' and o.execution_id = x.execution_id
          where x.status in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
      )
      select i.root_thread_id, i.destination_id, i.source_id, i.epoch, %s,
             case when anchor.id is not null and source_t.id is not null
                    and anchor.root_thread_id = i.root_thread_id
                    and (anchor.id = i.source_thread_id
                         or (source_t.kind = 'COMPACTION' and anchor.id = source_t.parent_thread_id))
                  then true else false end as source_valid
      from (select distinct * from identities where turn_ref is not null) i
      left join harness_control_authorization a on a.control_id = i.turn_ref
      left join harness_thread anchor on anchor.session_id = a.session_id and anchor.id = a.thread_id
      left join harness_thread source_t on source_t.id = i.source_thread_id and source_t.root_thread_id = i.root_thread_id
      """;

  private static final String ACTIVE_ROOTS_SQL =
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
              where status in ('WAITING_APPROVAL','WAITING_INPUT','READY','RUNNING')
            union all
            select child_thread_id from harness_thread_join
              where terminal_entry_id is null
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
        """;

  /** Selects a page of roots from live scheduler, waiting, and exit evidence, not turn history. */
  private List<UUID> activeRootsAfter(UUID after, int limit) {
    List<UUID> sharedRoots =
        jdbc.sql(activeRootsSql)
            .param("after", after)
            .param("limit", limit)
            .query(UUID.class)
            .list();
    return Stream.concat(
            Stream.of(sharedRoots),
            drivers.stream().map(driver -> driver.activeRootsAfter(after, limit)))
        .flatMap(List::stream)
        .distinct()
        .sorted(UuidOrder.COMPARATOR)
        .limit(limit)
        .toList();
  }

  public boolean revoked(TurnIdentity turn) {
    return access.revoked(turn);
  }

  public boolean revoked(TurnIdentity turn, ExecutionExitFact fact) {
    if (fact.kind() != ExecutionExitKind.REMOTE) {
      return false;
    }
    var destination = fact.environmentId().value();
    var check =
        jdbc.sql(
                "select copy_from_environment_id, authorization_epoch from harness_env_operation_exit where execution_id=:id")
            .param("id", fact.executionId())
            .query(
                (rs, row) -> check(turn, destination, rs.getObject(1, UUID.class), rs.getLong(2)))
            .optional()
            .orElseGet(() -> check(turn, destination, null, null));
    return access.revoked(check);
  }
}
