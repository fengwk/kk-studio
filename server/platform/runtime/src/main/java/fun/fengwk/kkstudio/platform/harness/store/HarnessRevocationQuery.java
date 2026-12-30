package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Bulk read of current authorization anchors, without querying product placements. */
@Repository
public class HarnessRevocationQuery {
  // Both notification and sweep shortlists resolve the same identity as
  // TurnAdmission.currentForRevocation.
  // The caller supplies candidate_threads (id, session_id, root_thread_id, head_entry_id,
  // execution_control).
  private static final String ACTIVE_TURNS_SQL =
      """
      head_path as (
          select t.id as thread_id, t.session_id, e.id as entry_id, e.parent_entry_id, e.kind, e.payload,
                 false as passed_non_control
          from candidate_threads t join harness_entry e
              on e.id = t.head_entry_id and e.session_id = t.session_id
          union all
          select p.thread_id, p.session_id, e.id, e.parent_entry_id, e.kind, e.payload,
                 p.passed_non_control or p.kind not in ('NOTIFICATION','SETTINGS','NATIVE_COMPACTION')
          from head_path p join harness_entry e
              on e.id = p.parent_entry_id and e.session_id = p.session_id
          where p.kind not in ('TURN_START','TURN_END','COMPACTION_START','COMPACTION_END',
                               'NATIVE_LAUNCH','NATIVE_TERMINAL','ROOT')
      ), active as (
          select t.root_thread_id, t.id as source_thread_id,
                 cast(case when p.kind in ('TURN_START','COMPACTION_START')
                               or (p.kind = 'NATIVE_LAUNCH' and p.payload ->> 'ownerThreadId' = t.id::text)
                           then p.payload ->> 'identity'
                      when continuation.id is not null then continuation.payload ->> 'identity'
                      when q.turn_ref is not null then q.turn_ref
                      else waiting.payload ->> 'identity' end as bigint) as turn_ref
          from head_path p join candidate_threads t on t.id = p.thread_id
          left join harness_entry continuation on p.kind in ('TURN_END','COMPACTION_END')
              and not p.passed_non_control and p.payload ->> 'continueModel' = 'true'
              and continuation.id = coalesce(p.payload ->> 'turnStartEntryId', p.payload ->> 'compactionStartEntryId')::bigint
              and continuation.session_id = t.session_id
              and continuation.payload ->> 'ownerThreadId' = t.id::text
          left join harness_entry waiting on p.kind in ('TURN_END','COMPACTION_END','NATIVE_TERMINAL')
              and waiting.id = case when p.kind = 'NATIVE_TERMINAL' then p.entry_id
                  else coalesce(p.payload ->> 'turnStartEntryId', p.payload ->> 'compactionStartEntryId')::bigint end
              and waiting.session_id = t.session_id
              and waiting.payload ->> 'ownerThreadId' = t.id::text
              and (exists (select 1 from (%s) live_jobs where live_jobs.thread_id = t.id)
                  or exists (select 1 from harness_execution_exit x
                      where x.thread_id = t.id and x.status = 'UNCONFIRMED'))
          left join lateral (
              select c.payload ->> 'identity' as turn_ref from harness_thread_command c
              where c.thread_id = t.id and c.applied_entry_id is null and c.cancelled_at is null
                  and c.kind = 'USER_MESSAGE' and c.payload ->> 'identity' is not null
              order by c.sequence limit 1
          ) q on t.execution_control = 'RUNNABLE' and p.kind not in ('TURN_START','COMPACTION_START')
              and not (p.kind = 'NATIVE_LAUNCH' and p.payload ->> 'ownerThreadId' = t.id::text)
              and continuation.id is null
          where p.kind in ('ROOT','TURN_START','TURN_END','COMPACTION_START','COMPACTION_END',
                           'NATIVE_LAUNCH','NATIVE_TERMINAL')
            and (t.execution_control = 'RUNNABLE'
                 or (p.kind = 'COMPACTION_START' and p.payload #>> '{compaction,joinInvocationId}' is not null))
            and (p.kind not in ('TURN_START','COMPACTION_START') or p.payload ->> 'ownerThreadId' = t.id::text)
      )
      """;

  static String activeTurns(LiveJobThreads liveJobs) {
    return ACTIVE_TURNS_SQL.formatted(liveJobs.sql());
  }

  private static final String SELECT_SQL =
      """
      with recursive matched_refs as materialized (
          select control_id from harness_control_authorization where (%1$s)
      ), matched_entries as materialized (
          select e.id, e.kind as entry_kind, e.session_id, e.sequence, (e.payload ->> 'ownerThreadId')::bigint as thread_id,
                 mr.control_id as turn_ref
          from harness_entry e
          join matched_refs mr on mr.control_id = cast(e.payload ->> 'identity' as bigint)
          where e.kind in ('TURN_START','COMPACTION_START','NATIVE_LAUNCH') and e.payload ->> 'identity' is not null
      ), candidates as (
          select thread_id from matched_entries m
          where (m.entry_kind = 'TURN_START' and not exists (
              select 1 from harness_entry e where e.kind = 'TURN_END'
                and e.session_id = m.session_id
                and e.payload #>> '{turnStartEntryId}' = m.id::text
                and e.payload ->> 'continueModel' = 'false'
          )) or (m.entry_kind = 'COMPACTION_START' and not exists (
              select 1 from harness_entry e where e.kind = 'COMPACTION_END'
                and e.session_id = m.session_id
                and e.payload #>> '{compactionStartEntryId}' = m.id::text
                and e.payload ->> 'continueModel' = 'false'
          )) or (m.entry_kind = 'NATIVE_LAUNCH' and not exists (
              select 1 from harness_entry e where e.kind in ('TURN_START','NATIVE_TERMINAL')
                and e.payload ->> 'identity' is not null
                and cast(e.payload ->> 'identity' as bigint) = m.turn_ref
                and e.session_id = m.session_id
                and e.sequence > m.sequence
          )) or exists (select 1 from (%3$s) live_jobs where live_jobs.thread_id = m.thread_id)
          union
          select c.thread_id from harness_thread_command c
          join matched_refs mr on mr.control_id = cast(c.payload ->> 'identity' as bigint)
          where c.applied_entry_id is null and c.cancelled_at is null
            and c.payload ->> 'identity' is not null
      ), candidate_threads as materialized (
          select t.id, t.session_id, t.root_thread_id, t.head_entry_id, t.execution_control
          from candidates c join harness_thread t on t.id = c.thread_id
      ), %2$s, remote_dependencies as (
          select x.execution_id, x.environment_id as environment_id from harness_execution_exit x
          where x.kind = 'REMOTE' and x.status in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
              and x.environment_id = any(:remoteIds)
          union all
          select x.execution_id, o.copy_from_environment_id from harness_env_operation_exit o
          join harness_execution_exit x on x.execution_id = o.execution_id
          where x.kind = 'REMOTE' and x.status in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
              and o.copy_from_environment_id is not null and o.copy_from_environment_id = any(:remoteIds)
      ), surviving as (
          select x.thread_id, m.turn_ref, null::bigint as dependency_environment,
                 null::bigint as remote_execution
          from matched_entries m join harness_execution_exit x
              on x.thread_id = m.thread_id and x.turn_start_entry_id = m.id
          where x.status in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
          union all
          select x.thread_id, cast(e.payload ->> 'identity' as bigint), d.environment_id, d.execution_id
          from remote_dependencies d join harness_execution_exit x on x.execution_id = d.execution_id
          join harness_thread t on t.id = x.thread_id
          join harness_entry e on e.id = x.turn_start_entry_id
              and e.kind in ('TURN_START','COMPACTION_START','NATIVE_LAUNCH') and e.session_id = t.session_id
              and e.payload ->> 'ownerThreadId' = x.thread_id::text
      ), selected as (
          select root_thread_id, source_thread_id, turn_ref, null::bigint as dependency_environment,
                 null::bigint as remote_execution
          from active where turn_ref is not null
          union all
          select t.root_thread_id, t.id as source_thread_id, s.turn_ref, s.dependency_environment, s.remote_execution
          from surviving s join harness_thread t on t.id = s.thread_id
      )
      select s.root_thread_id, s.dependency_environment, s.remote_execution, %4$s,
             case when anchor.id is not null and source_t.id is not null
                    and anchor.root_thread_id = s.root_thread_id
                    and (anchor.id = s.source_thread_id
                         or (source_t.kind = 'COMPACTION' and anchor.id = source_t.parent_thread_id))
                  then true else false end as source_valid
      from selected s
      left join harness_control_authorization a on a.control_id = s.turn_ref
      left join harness_thread anchor on anchor.session_id = a.session_id and anchor.id = a.thread_id
      left join harness_thread source_t on source_t.id = s.source_thread_id and source_t.root_thread_id = s.root_thread_id
      """;

  final String activeTurns;
  final String select;
  private final JdbcClient jdbc;

  public HarnessRevocationQuery(JdbcClient jdbc, LiveJobThreads liveJobs) {
    this.jdbc = jdbc;
    this.activeTurns = activeTurns(liveJobs);
    this.select =
        SELECT_SQL.formatted(
            ":shortlist",
            this.activeTurns,
            liveJobs.sql(),
            TurnAuthorizationStore.selectColumns("a", "auth_"));
  }

  public record Selection(Set<Long> roots, Set<Long> remoteExecutions) {}

  private record MatchRow(Long root, Long remoteExecution, boolean matched) {}

  /** Resolves the revocation matcher for a post-commit domain event. */
  public RevokedDependencies dependenciesFor(PlatformAccessRevokedEvent event) {
    return switch (event) {
      case PlatformAccessRevokedEvent.UserDisabled disabled -> {
        List<Long> ownedEnvironments =
            jdbc.sql("select id from environment where owner_user_id = :owner order by id")
                .param("owner", disabled.userId())
                .query(Long.class)
                .list();
        yield RevokedDependencies.account(disabled.userId(), ownedEnvironments);
      }
      case PlatformAccessRevokedEvent.AssetUnavailable unavailable -> RevokedDependencies.asset(
          unavailable.type() == PlatformAccessRevokedEvent.AssetType.ENVIRONMENT,
          unavailable.assetId());
      case PlatformAccessRevokedEvent.AgentDelegationRemoved delegation -> RevokedDependencies
          .delegation(
              delegation.ownerId(), delegation.parentAgentId(), delegation.removedSubagentIds());
      case PlatformAccessRevokedEvent.ScopeAccessChanged scope -> RevokedDependencies.space(
          scope.scopeId(),
          scope.removedMemberId(),
          scope.assetOwnerId(),
          scope.revokedAgentIds(),
          scope.revokedEnvironmentIds());
    };
  }

  public Selection select(RevokedDependencies dependencies) {
    List<Long> environments =
        both(dependencies.environmentAssets(), dependencies.environmentShares());
    List<String> filters = new ArrayList<>();
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("remoteIds", new SqlArrayValue("bigint", environments.toArray()));
    if (dependencies.account() != null) {
      filters.add("(actor_id = :account or agent_owner_id = :account)");
      parameters.put("account", dependencies.account());
    }
    if (dependencies.space() != null) {
      filters.add("space_id = :space");
      parameters.put("space", dependencies.space());
    }
    List<Long> agentIds =
        new ArrayList<>(both(dependencies.agentAssets(), dependencies.agentShares()));
    for (var edge : dependencies.edges()) {
      if (!agentIds.contains(edge.subagentId())) {
        agentIds.add(edge.subagentId());
      }
    }
    if (!agentIds.isEmpty()) {
      filters.add("(agent_id = any(:agentIds) or delegation_path && :agentIds)");
      parameters.put("agentIds", new SqlArrayValue("bigint", agentIds.toArray()));
    }
    if (!environments.isEmpty()) {
      filters.add("environment_id = any(:envIds)");
      parameters.put("envIds", new SqlArrayValue("bigint", environments.toArray()));
    }
    if (filters.isEmpty()) {
      return new Selection(Set.of(), Set.of());
    }
    String sql = select.replace(":shortlist", String.join(" or ", filters));
    List<MatchRow> matches =
        jdbc.sql(sql)
            .params(parameters)
            .query(
                (rs, row) -> {
                  if (rs.getObject("auth_control_id", Long.class) == null) {
                    throw new IllegalStateException(
                        "revocation turn authorization snapshot is missing");
                  }
                  if (!rs.getBoolean("source_valid")) {
                    throw new IllegalStateException(
                        "revocation control authorization source is invalid or cross-root");
                  }
                  TurnIdentity identity = TurnAuthorizationStore.mapRow(rs, "auth_");
                  Long environment = rs.getObject("dependency_environment", Long.class);
                  boolean remoteMatch =
                      environment != null
                          && dependencies.matchesRemoteEnvironment(identity, environment);
                  boolean matched = remoteMatch || dependencies.matches(identity);
                  Long root = rs.getObject("root_thread_id", Long.class);
                  Long remote = remoteMatch ? rs.getObject("remote_execution", Long.class) : null;
                  return new MatchRow(root, remote, matched);
                })
            .list();
    Set<Long> roots = new HashSet<>();
    Set<Long> remoteExecutions = new HashSet<>();
    for (MatchRow match : matches) {
      if (match.matched()) {
        roots.add(match.root());
        if (match.remoteExecution() != null) {
          remoteExecutions.add(match.remoteExecution());
        }
      }
    }
    return new Selection(Set.copyOf(roots), Set.copyOf(remoteExecutions));
  }

  private static List<Long> both(List<Long> first, List<Long> second) {
    return Stream.concat(first.stream(), second.stream()).distinct().toList();
  }
}
