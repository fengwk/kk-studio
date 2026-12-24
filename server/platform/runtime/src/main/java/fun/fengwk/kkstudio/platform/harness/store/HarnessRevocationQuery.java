package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Bulk read of current authorization anchors, without querying product placements. */
@Repository
public class HarnessRevocationQuery {
  // Keep the partial index expression in V1 aligned with this shortlist predicate.
  static final String IDENTITY_MATCH = "(payload -> 'identity') @> any(:patterns)";

  // Both notification and sweep shortlists resolve the same identity as
  // TurnAdmission.currentForRevocation.
  // The caller supplies candidate_threads (id, root_thread_id, head_entry_id, execution_control).
  private static final String ACTIVE_TURNS_SQL =
      """
      head_path as (
          select t.id as thread_id, e.parent_entry_id, e.kind, e.payload,
                 false as passed_non_control
          from candidate_threads t join harness_entry e on e.id = t.head_entry_id
          union all
          select p.thread_id, e.parent_entry_id, e.kind, e.payload,
                 p.passed_non_control or p.kind not in ('NOTIFICATION','SETTINGS','FORK','NATIVE_COMPACTION')
          from head_path p join harness_entry e on e.id = p.parent_entry_id
          where p.kind not in ('TURN_START','TURN_END','ROOT')
      ), active as (
          select t.root_thread_id,
                 case when p.kind = 'TURN_START' then p.payload -> 'identity'
                      when continuation.id is not null then continuation.payload -> 'identity'
                      when q.identity is not null then q.identity
                      else waiting.payload -> 'identity' end as identity
          from head_path p join candidate_threads t on t.id = p.thread_id
          left join harness_entry continuation on p.kind = 'TURN_END'
              and not p.passed_non_control and p.payload ->> 'continueModel' = 'true'
              and continuation.id = (p.payload ->> 'turnStartEntryId')::uuid
              and continuation.payload ->> 'ownerThreadId' = t.id::text
          left join harness_entry waiting on p.kind = 'TURN_END'
              and waiting.id = (p.payload ->> 'turnStartEntryId')::uuid
              and waiting.payload ->> 'ownerThreadId' = t.id::text
              and (exists (select 1 from (%s) live_jobs where live_jobs.thread_id = t.id)
                  or exists (select 1 from harness_execution_exit x
                      where x.thread_id = t.id and x.status = 'UNCONFIRMED'))
          left join lateral (
              select c.payload -> 'identity' as identity from harness_thread_command c
              where c.thread_id = t.id and c.applied_entry_id is null and c.cancelled_at is null
                  and c.kind = 'USER_MESSAGE' and c.payload ->> 'identity' is not null
              order by c.sequence limit 1
          ) q on t.execution_control = 'RUNNABLE' and p.kind <> 'TURN_START'
              and continuation.id is null
          where p.kind in ('ROOT','TURN_START','TURN_END')
            and (t.execution_control = 'RUNNABLE'
                 or (p.kind = 'TURN_START' and p.payload ->> 'reason' = 'COMPACTION'))
            and (p.kind <> 'TURN_START' or p.payload ->> 'ownerThreadId' = t.id::text)
      )
      """;

  static String activeTurns(LiveJobThreads liveJobs) {
    return ACTIVE_TURNS_SQL.formatted(liveJobs.sql());
  }

  private static final String SELECT_SQL =
      """
      with recursive matched_entries as materialized (
          select id, (payload ->> 'ownerThreadId')::uuid as thread_id, payload -> 'identity' as identity
          from harness_entry
          where kind = 'TURN_START' and payload -> 'identity' is not null and (%1$s)
      ), candidates as (
          select thread_id from matched_entries m
          where not exists (
              select 1 from harness_entry e where e.kind = 'TURN_END'
                and e.payload #>> '{turnStartEntryId}' = m.id::text
                and e.payload ->> 'continueModel' = 'false'
          ) or exists (select 1 from (%3$s) live_jobs where live_jobs.thread_id = m.thread_id)
          union
          select thread_id from harness_thread_command
          where applied_entry_id is null and cancelled_at is null and payload -> 'identity' is not null
            and (%1$s)
      ), candidate_threads as materialized (
          select t.id, t.root_thread_id, t.head_entry_id, t.execution_control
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
          select x.thread_id, m.identity, null::uuid as dependency_environment, null::uuid as remote_execution
          from matched_entries m join harness_execution_exit x
              on x.thread_id = m.thread_id and x.turn_start_entry_id = m.id
          where x.status in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
          union all
          select x.thread_id, e.payload -> 'identity', d.environment_id, d.execution_id
          from remote_dependencies d join harness_execution_exit x on x.execution_id = d.execution_id
          join harness_entry e on e.id = x.turn_start_entry_id
              and e.kind = 'TURN_START' and e.payload ->> 'ownerThreadId' = x.thread_id::text
      )
      select root_thread_id, identity, null::uuid as dependency_environment,
             null::uuid as remote_execution, true as active from active where identity <> 'null'::jsonb
      union all
      select t.root_thread_id, s.identity, s.dependency_environment, s.remote_execution, false
      from surviving s join harness_thread t on t.id = s.thread_id where s.identity is not null
      """;

  final String activeTurns;
  final String select;
  private final JdbcClient jdbc;

  public HarnessRevocationQuery(JdbcClient jdbc, LiveJobThreads liveJobs) {
    this.jdbc = jdbc;
    String liveJobSql = liveJobs.sql();
    this.activeTurns = activeTurns(liveJobs);
    this.select = SELECT_SQL.formatted(IDENTITY_MATCH, activeTurns, liveJobSql);
  }

  public record Selection(
      Set<UUID> roots, Set<UUID> spaces, Set<UUID> activeRoots, Set<UUID> remoteExecutions) {}

  /** Resolves the revocation matcher for a post-commit domain event. */
  public RevokedDependencies dependenciesFor(PlatformAccessRevokedEvent event) {
    return switch (event) {
      case PlatformAccessRevokedEvent.UserDisabled disabled -> {
        List<UUID> ownedEnvironments =
            jdbc.sql("select id from environment where owner_user_id = :owner order by id")
                .param("owner", disabled.userId())
                .query(UUID.class)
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
    List<String> patterns = new ArrayList<>();
    if (dependencies.actor() != null) {
      patterns.add(pattern(Map.of("actorId", dependencies.actor())));
    }
    if (dependencies.account() != null) {
      patterns.add(pattern(Map.of("agent", Map.of("ownerId", dependencies.account()))));
    }
    List<UUID> agents = both(dependencies.agentAssets(), dependencies.agentShares());
    List<UUID> environments =
        both(dependencies.environmentAssets(), dependencies.environmentShares());
    for (UUID agent : agents) {
      patterns.add(pattern(Map.of("agent", Map.of("agentId", agent))));
      patterns.add(pattern(Map.of("delegationPath", List.of(agent))));
    }
    for (UUID environment : environments) {
      patterns.add(pattern(Map.of("placement", Map.of("environmentId", environment))));
    }
    for (var edge : dependencies.edges()) {
      patterns.add(pattern(Map.of("agent", Map.of("agentId", edge.subagentId()))));
      patterns.add(pattern(Map.of("delegationPath", List.of(edge.subagentId()))));
    }

    if (patterns.isEmpty()) {
      return new Selection(Set.of(), Set.of(), Set.of(), Set.of());
    }
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("remoteIds", new SqlArrayValue("uuid", environments.toArray(UUID[]::new)));
    parameters.put("patterns", new SqlArrayValue("jsonb", patterns.toArray()));
    return jdbc.sql(select)
        .params(parameters)
        .query(
            rs -> {
              Set<UUID> roots = new HashSet<>();
              Set<UUID> spaces = new HashSet<>();
              Set<UUID> activeRoots = new HashSet<>();
              Set<UUID> remoteExecutions = new HashSet<>();
              while (rs.next()) {
                TurnIdentity identity =
                    StrictJson.standard()
                        .read(rs.getString("identity"), TurnIdentity.class, "turn identity");
                UUID environment = rs.getObject("dependency_environment", UUID.class);
                boolean remoteMatch =
                    environment != null
                        && dependencies.matchesRemoteEnvironment(identity, environment);
                if (!remoteMatch && !dependencies.matches(identity)) {
                  continue;
                }
                if (remoteMatch) {
                  remoteExecutions.add(rs.getObject("remote_execution", UUID.class));
                }
                UUID root = rs.getObject("root_thread_id", UUID.class);
                roots.add(root);
                spaces.add(identity.spaceId());
                if (rs.getBoolean("active")) {
                  activeRoots.add(root);
                }
              }
              return new Selection(
                  Set.copyOf(roots),
                  Set.copyOf(spaces),
                  Set.copyOf(activeRoots),
                  Set.copyOf(remoteExecutions));
            });
  }

  private static List<UUID> both(List<UUID> first, List<UUID> second) {
    return Stream.concat(first.stream(), second.stream()).distinct().toList();
  }

  private static String pattern(Map<String, ?> fields) {
    return HarnessJson.STRICT.writeValueAsString(fields);
  }
}
