package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.orchestration.RevokedDependencies;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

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
  // Keep the two partial index expressions in V1 aligned with these shortlist predicates.
  private static final String KEYS =
      """
      array['actor:' || (payload #>> '{identity,actorId}'),
            'owner:' || (payload #>> '{identity,agent,ownerId}'),
            'agent:' || (payload #>> '{identity,agent,agentId}'),
            'env:' || (payload #>> '{identity,placement,environmentId}')]
      """;
  private static final String EDGES =
      """
      (case when (payload #>> '{identity,authorizationSource}') is json object
            then (payload #>> '{identity,authorizationSource}')::jsonb -> 'delegations' end)
      """;

  private static final String SELECT =
      """
      with recursive matched_entries as materialized (
          select id, (payload ->> 'ownerThreadId')::uuid as thread_id, payload -> 'identity' as identity
          from harness_entry
          where entry_type = 'TURN_START' and payload -> 'identity' is not null and (%1$s)
      ), candidate_threads as (
          select thread_id from matched_entries m
          where not exists (
              select 1 from harness_entry e where e.entry_type = 'TURN_END'
                and e.payload ->> 'turnStartEntryId' = m.id::text
                and e.payload ->> 'continueModel' = 'false'
          )
          union
          select thread_id from harness_thread_command
          where applied_entry_id is null and cancelled_at is null and payload -> 'identity' is not null
            and (%1$s)
      ), head_path as (
          select t.id as thread_id, e.id, e.parent_entry_id, e.entry_type, e.payload,
                 false as passed_non_control
          from candidate_threads c join harness_thread t on t.id = c.thread_id
          join harness_entry e on e.id = t.head_entry_id
          union all
          select p.thread_id, e.id, e.parent_entry_id, e.entry_type, e.payload,
                 p.passed_non_control or p.entry_type not in ('NOTIFICATION','SETTINGS','FORK','NATIVE_COMPACTION')
          from head_path p join harness_entry e on e.id = p.parent_entry_id
          where p.entry_type not in ('TURN_START','TURN_END')
      ), anchors as (
          select p.thread_id, p.entry_type, case
              when p.entry_type = 'TURN_START' then p.id
              when not p.passed_non_control and p.payload ->> 'continueModel' = 'true'
                  then (p.payload ->> 'turnStartEntryId')::uuid
              end as start_id
          from head_path p where p.entry_type in ('TURN_START','TURN_END','ROOT')
      ), active as (
          select t.root_thread_id, case
                  when a.entry_type = 'TURN_START' then m.identity
                  when a.start_id is not null and own.id is not null then m.identity
                  else q.identity end as identity
          from anchors a join harness_thread t on t.id = a.thread_id
          left join matched_entries m on m.id = a.start_id and m.thread_id = a.thread_id
          left join harness_entry own on a.entry_type = 'TURN_END' and own.id = a.start_id
              and own.payload ->> 'ownerThreadId' = a.thread_id::text
          left join lateral (
              select c.payload -> 'identity' as identity
              from harness_thread_command c where c.thread_id = t.id
                and c.applied_entry_id is null and c.cancelled_at is null
                and c.command_type = 'USER_MESSAGE' and c.payload -> 'identity' is not null
              order by c.sequence limit 1
          ) q on t.execution_control = 'RUNNABLE' and a.entry_type <> 'TURN_START' and own.id is null
          where t.execution_control = 'RUNNABLE' or a.entry_type = 'TURN_START'
      ), remote_dependencies as (
          select x.execution_id, x.environment_id as environment_id from harness_execution_exit x
          where x.kind = 'REMOTE' and x.state in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
              and x.environment_id = any(:remoteIds)
          union all
          select x.execution_id, o.copy_from_environment_id from harness_env_operation_exit o
          join harness_execution_exit x on x.execution_id = o.operation_id
          where x.kind = 'REMOTE' and x.state in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
              and o.copy_from_environment_id is not null and o.copy_from_environment_id = any(:remoteIds)
      ), surviving as (
          select x.thread_id, m.identity, null::uuid as dependency_environment, null::uuid as remote_execution
          from matched_entries m join harness_execution_exit x
              on x.thread_id = m.thread_id and x.turn_start_entry_id = m.id
          where x.state in ('UNCONFIRMED','ABANDONED') and x.access_revoked_at is null
          union all
          select x.thread_id, e.payload -> 'identity', d.environment_id, d.execution_id
          from remote_dependencies d join harness_execution_exit x on x.execution_id = d.execution_id
          join harness_entry e on e.id = x.turn_start_entry_id
              and e.entry_type = 'TURN_START' and e.payload ->> 'ownerThreadId' = x.thread_id::text
      )
      select root_thread_id, identity, null::uuid as dependency_environment,
             null::uuid as remote_execution, true as active from active where identity is not null
      union all
      select t.root_thread_id, s.identity, s.dependency_environment, s.remote_execution, false
      from surviving s join harness_thread t on t.id = s.thread_id where s.identity is not null
      """;

  private final JdbcClient jdbc;

  public HarnessRevocationQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record Selection(
      Set<UUID> roots,
      Set<UUID> spaces,
      Map<PluginPromptTaskOrigin, UUID> prompts,
      Set<UUID> remoteExecutions) {}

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
    List<String> keys = new ArrayList<>();
    if (dependencies.actor() != null) {
      keys.add("actor:" + dependencies.actor());
    }
    if (dependencies.account() != null) {
      keys.add("owner:" + dependencies.account());
    }
    List<UUID> agents = both(dependencies.agentAssets(), dependencies.agentShares());
    List<UUID> environments =
        both(dependencies.environmentAssets(), dependencies.environmentShares());
    agents.forEach(id -> keys.add("agent:" + id));
    environments.forEach(id -> keys.add("env:" + id));

    Map<String, Object> parameters = new HashMap<>();
    parameters.put("remoteIds", new SqlArrayValue("uuid", environments.toArray(UUID[]::new)));
    List<String> shortlist = new ArrayList<>();
    if (!keys.isEmpty()) {
      shortlist.add(KEYS + " && :keys");
      parameters.put("keys", new SqlArrayValue("text", keys.toArray(String[]::new)));
    }
    List<String> edgePatterns = new ArrayList<>();
    for (UUID agent : agents) {
      edgePatterns.add(edgePattern(Map.of("parentAgentId", agent)));
      edgePatterns.add(edgePattern(Map.of("subagentId", agent)));
    }
    for (var edge : dependencies.edges()) {
      edgePatterns.add(
          edgePattern(
              Map.of(
                  "ownerId",
                  edge.ownerId(),
                  "parentAgentId",
                  edge.parentAgentId(),
                  "subagentId",
                  edge.subagentId())));
    }
    if (!edgePatterns.isEmpty()) {
      shortlist.add(EDGES + " @> any(:edgePatterns)");
      parameters.put("edgePatterns", new SqlArrayValue("jsonb", edgePatterns.toArray()));
    }
    if (shortlist.isEmpty()) {
      return new Selection(Set.of(), Set.of(), Map.of(), Set.of());
    }
    return jdbc.sql(SELECT.formatted(String.join(" or ", shortlist)))
        .params(parameters)
        .query(
            rs -> {
              Set<UUID> roots = new HashSet<>();
              Set<UUID> spaces = new HashSet<>();
              Map<PluginPromptTaskOrigin, UUID> prompts = new HashMap<>();
              Set<UUID> remoteExecutions = new HashSet<>();
              while (rs.next()) {
                TurnIdentity identity =
                    HarnessJson.STRICT.readValue(rs.getString("identity"), TurnIdentity.class);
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
                var source = RevokedDependencies.source(identity);
                if (source.hasNonNull("spaceId")) {
                  spaces.add(UUID.fromString(source.path("spaceId").asText()));
                }
                if (rs.getBoolean("active") && source.hasNonNull("canvasNodeId")) {
                  prompts.put(
                      new PluginPromptTaskOrigin(
                          UUID.fromString(source.path("canvasNodeId").asText()),
                          UUID.fromString(source.path("canvasRequestId").asText())),
                      root);
                }
              }
              return new Selection(
                  Set.copyOf(roots),
                  Set.copyOf(spaces),
                  Map.copyOf(prompts),
                  Set.copyOf(remoteExecutions));
            });
  }

  private static List<UUID> both(List<UUID> first, List<UUID> second) {
    return Stream.concat(first.stream(), second.stream()).distinct().toList();
  }

  private static String edgePattern(Map<String, UUID> edge) {
    return HarnessJson.STRICT.writeValueAsString(List.of(edge));
  }
}
